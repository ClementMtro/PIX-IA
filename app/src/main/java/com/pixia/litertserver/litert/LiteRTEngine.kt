package com.pixia.litertserver.litert

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.*
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.pixia.litertserver.LogBuffer
import com.pixia.litertserver.SettingsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel.Factory.UNLIMITED
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File

fun ToolCall.jsonArguments(): JsonObject = Gson().toJsonTree(arguments).asJsonObject

class LiteRTEngine(private val context: Context) {

    private val TAG = "LiteRTEngine"
    private val settings = SettingsManager(context)

    // Guards the native engine: closing or replacing it during an inference crashes the process.
    private val engineMutex = Mutex()
    private var engine: Engine? = null
    private var activeLoraFile: File? = null

    @Volatile
    var currentModelName: String = ""
        private set

    @Volatile
    var isBusy: Boolean = false
        private set

    @Volatile
    var supportsTools: Boolean = false
        private set

    @Volatile
    var supportsImages: Boolean = false
        private set

    // Last finished conversation, kept open so its next turn does not re-read the whole history.
    private class Session(val conversation: Conversation, val prompt: ChatPrompt, val answer: ChatTurn)
    private var session: Session? = null

    @Volatile
    private var activeConversation: Conversation? = null

    init {
        try {
            System.loadLibrary("OpenCL")
            Log.i(TAG, "OpenCL library manually loaded successfully.")
            LogBuffer.info(TAG, "OpenCL loaded")
        } catch (e: Throwable) {
            Log.w(TAG, "Unable to pre-load OpenCL (normal on some devices): ${e.message}")
            LogBuffer.warn(TAG, "OpenCL unavailable: ${e.message}")
        }
    }

    /**
     * Loads the .litertlm model, replacing the current one once any running inference is done.
     * No-op if this exact model is already loaded.
     */
    suspend fun loadModel(modelFile: File, loraFile: File? = null): Boolean = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            if (engine != null && currentModelName == modelFile.name && activeLoraFile == loraFile) return@withLock true
            closeEngine()
            try {
                LogBuffer.info(TAG, "Loading model: ${modelFile.name}")

                val backend = when {
                    settings.isNpuEnabled -> Backend.NPU(context.applicationInfo.nativeLibraryDir)
                    settings.isGpuEnabled -> Backend.GPU()
                    else -> Backend.CPU()
                }
                LogBuffer.info(TAG, "Backend: ${backend.name}")

                val capabilities = readCapabilities(modelFile)
                val useVision = capabilities.vision && settings.isVisionEnabled
                protectFromLMKD()

                val newEngine = Engine(
                    EngineConfig(
                        modelPath = modelFile.absolutePath,
                        backend = backend,
                        maxNumTokens = settings.maxKvTokens,
                        visionBackend = when {
                            !useVision -> null
                            settings.isGpuEnabled || settings.isNpuEnabled -> Backend.GPU()
                            else -> Backend.CPU()
                        },
                        speculativeDecodingConfig =
                            if (capabilities.drafter) SpeculativeDecodingConfig(SpeculativeDecodingMode.ADAPTIVE) else null
                    )
                )
                newEngine.initialize()
                engine = newEngine
                activeLoraFile = loraFile
                supportsTools = capabilities.tools
                supportsImages = useVision
                currentModelName = modelFile.name
                settings.lastLoadedModel = modelFile.name

                LogBuffer.info(TAG, "Model loaded successfully: ${modelFile.name}")
                true
            } catch (e: Exception) {
                Log.e(TAG, "Error loading LiteRT-LM model", e)
                LogBuffer.error(TAG, "Failed to load model: ${e.message}")
                false
            }
        }
    }

    /**
     * Streams the answer to the last turn of [prompt], as text chunks and tool calls ending with a
     * message that has a finish reason. Requests are served one at a time,
     * each limited to 5 minutes.
     */
    fun generateResponseStream(prompt: ChatPrompt): Flow<Message> = flow {
        engineMutex.withLock {
            val currentEngine = engine ?: throw IllegalStateException("Model not loaded")
            LogBuffer.info(TAG, "Inference started")
            isBusy = true
            var conversation: Conversation? = null
            try {
                val previous = session
                session = null
                val reused = previous?.conversation?.takeIf { prompt.continues(previous.prompt, previous.answer) }
                if (reused == null) previous?.conversation?.close() else LogBuffer.info(TAG, "Continuing the conversation")
                conversation = reused ?: currentEngine.createConversation(
                    ConversationConfig(
                        systemInstruction = prompt.system?.let { Contents.of(it) },
                        initialMessages = prompt.turns.dropLast(1).map { it.toMessage() },
                        tools = prompt.toolProviders(),
                        automaticToolCalling = false,
                        // The NPU backend does not support custom sampling.
                        samplerConfig = prompt.sampler.takeUnless { settings.isNpuEnabled },
                        loraConfig = activeLoraFile?.let { LoraConfig(loraPath = it.absolutePath) },
                        maxOutputToken = prompt.maxTokens
                    )
                )
                activeConversation = conversation
                val answer = StringBuilder()
                val calls = mutableListOf<ToolCall>()
                var finishReason: String? = null
                withTimeout(300_000L) {
                    // Unlimited: the library silently drops chunks when its buffer is full.
                    conversation.sendMessageStream(prompt.turns.last().toMessage()).buffer(UNLIMITED).collect { message ->
                        finishReason = message.finishReason
                        answer.append(message.toString())
                        calls += message.toolCalls
                        emit(message)
                    }
                }
                // Any other reason means it was cut short, e.g. by a full context window.
                if (finishReason == "stop") {
                    val turn = ChatTurn(Role.MODEL, answer.toString(), calls = calls.map { it.name to it.jsonArguments() })
                    session = Session(conversation, prompt, turn)
                }
            } catch (e: TimeoutCancellationException) {
                throw IllegalStateException("Inference timed out after 5 minutes", e)
            } catch (e: CancellationException) {
                // Client gone: rethrow. Otherwise unload() stopped the native inference: report it.
                currentCoroutineContext().ensureActive()
                throw IllegalStateException("Inference cancelled: model unloaded", e)
            } finally {
                activeConversation = null
                try {
                    if (session == null) {
                        conversation?.cancelProcess()
                        conversation?.close()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error closing conversation", e)
                }
                isBusy = false
                LogBuffer.info(TAG, "Inference finished")
            }
        }
    }.flowOn(Dispatchers.IO)

    /** Cancels the running inference, if any, then frees the model. */
    suspend fun unload() = withContext(Dispatchers.IO) {
        try {
            activeConversation?.cancelProcess()
        } catch (e: IllegalStateException) {
            // The conversation finished in the meantime.
        }
        engineMutex.withLock { closeEngine() }
    }

    /** [drafter]: enables speculative decoding, faster with identical output. */
    private class Capabilities(val drafter: Boolean, val tools: Boolean, val vision: Boolean)

    private fun readCapabilities(modelFile: File): Capabilities = try {
        ModelInfo.from(modelFile.absolutePath).use { info ->
            val llm = info as? ModelInfo.Llm
            Capabilities(
                drafter = llm?.hasSpeculativeDecodingSupport() == true,
                tools = llm?.supportsFunctionCalling() == true,
                vision = info.inputModalities().vision
            )
        }
    } catch (e: Exception) {
        Log.w(TAG, "Unable to read the model info", e)
        Capabilities(drafter = false, tools = false, vision = false)
    }.also {
        LogBuffer.info(TAG, "Model supports: speculative decoding=${it.drafter}, tools=${it.tools}, images=${it.vision}")
    }

    private fun closeEngine() {
        val oldEngine = engine ?: return
        session?.conversation?.close()
        session = null
        engine = null
        activeLoraFile = null
        currentModelName = ""
        supportsTools = false
        supportsImages = false
        oldEngine.close()
        LogBuffer.info(TAG, "Model unloaded from memory")
    }

    /**
     * Applies oom_score_adj hack via Root to protect from LMKD.
     */
    private fun protectFromLMKD() {
        try {
            val pid = android.os.Process.myPid()
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", "echo -1000 > /proc/$pid/oom_score_adj"))
            process.waitFor()
            Log.i(TAG, "LMKD shield active (oom_score_adj = -1000 PID $pid)")
            LogBuffer.info(TAG, "LMKD protection active (PID $pid)")
        } catch (e: Exception) {
            Log.e(TAG, "Unable to activate LMKD shield (Root missing or denied)", e)
            LogBuffer.warn(TAG, "LMKD protection failed: ${e.message}")
        }
    }
}

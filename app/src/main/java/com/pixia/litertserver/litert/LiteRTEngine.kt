package com.pixia.litertserver.litert

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.*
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

    // Last finished conversation, kept open so its next turn does not re-read the whole history.
    private class Session(val conversation: Conversation, val prompt: ChatPrompt, val answer: String)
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

                protectFromLMKD()

                val newEngine = Engine(
                    EngineConfig(
                        modelPath = modelFile.absolutePath,
                        backend = backend,
                        maxNumTokens = settings.maxKvTokens,
                        speculativeDecodingConfig = speculativeDecoding(modelFile)
                    )
                )
                newEngine.initialize()
                engine = newEngine
                activeLoraFile = loraFile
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
     * Streams the answer to the last message of [prompt]. Requests are served one at a time,
     * each limited to 5 minutes.
     */
    fun generateResponseStream(prompt: ChatPrompt): Flow<String> = flow {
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
                        initialMessages = prompt.history,
                        // The NPU backend does not support custom sampling.
                        samplerConfig = prompt.sampler.takeUnless { settings.isNpuEnabled },
                        loraConfig = activeLoraFile?.let { LoraConfig(loraPath = it.absolutePath) },
                        maxOutputToken = prompt.maxTokens
                    )
                )
                activeConversation = conversation
                val answer = StringBuilder()
                var finishReason: String? = null
                withTimeout(300_000L) {
                    // Unlimited: the library silently drops chunks when its buffer is full.
                    conversation.sendMessageStream(prompt.last).buffer(UNLIMITED).collect { message ->
                        finishReason = message.finishReason
                        val text = message.toString()
                        if (text.isNotEmpty()) {
                            answer.append(text)
                            emit(text)
                        }
                    }
                }
                // Any other reason means it was cut short, e.g. by a full context window.
                if (finishReason == "stop") session = Session(conversation, prompt, answer.toString())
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

    suspend fun generateResponse(prompt: ChatPrompt): String {
        val stringBuilder = StringBuilder()
        generateResponseStream(prompt).collect { stringBuilder.append(it) }
        return stringBuilder.toString()
    }

    /** Cancels the running inference, if any, then frees the model. */
    suspend fun unload() = withContext(Dispatchers.IO) {
        try {
            activeConversation?.cancelProcess()
        } catch (e: IllegalStateException) {
            // The conversation finished in the meantime.
        }
        engineMutex.withLock { closeEngine() }
    }

    /** Faster generation with identical output, for models that ship a drafter. */
    private fun speculativeDecoding(modelFile: File): SpeculativeDecodingConfig? = try {
        val supported = ModelInfo.from(modelFile.absolutePath).use {
            it is ModelInfo.Llm && it.hasSpeculativeDecodingSupport()
        }
        LogBuffer.info(TAG, "Speculative decoding supported: $supported")
        if (supported) SpeculativeDecodingConfig(SpeculativeDecodingMode.ADAPTIVE) else null
    } catch (e: Exception) {
        Log.w(TAG, "Unable to read the model info", e)
        null
    }

    private fun closeEngine() {
        val oldEngine = engine ?: return
        session?.conversation?.close()
        session = null
        engine = null
        activeLoraFile = null
        currentModelName = ""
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

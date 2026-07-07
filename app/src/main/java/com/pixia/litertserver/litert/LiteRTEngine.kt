package com.pixia.litertserver.litert

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.*
import com.pixia.litertserver.LogBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

class LiteRTEngine(private val context: Context) {

    private var engine: Engine? = null
    var currentModelName: String = ""
    private var activeLoraFile: File? = null
    private val TAG = "LiteRTEngine"
    private val inferenceMutex = Mutex()

    @Volatile
    var isBusy: Boolean = false
        private set

    @Volatile
    private var cancelActiveInference: (() -> Unit)? = null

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
     * Loads the .litertlm model via the new official LiteRT-LM API (Edge Gallery)
     */
    suspend fun loadModel(modelFile: File, loraFile: File? = null, useGpu: Boolean = true, useNpu: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        try {
            Log.i(TAG, "Loading LLM model via LiteRT-LM: ${modelFile.absolutePath}")
            LogBuffer.info(TAG, "Loading model: ${modelFile.name}")
            
            val backend = when {
                useNpu -> Backend.NPU()
                useGpu -> Backend.GPU()
                else -> Backend.CPU()
            }
            Log.i(TAG, "Selected backend: $backend")
            LogBuffer.info(TAG, "Backend: $backend")

            val options = EngineConfig(
                modelPath = modelFile.absolutePath,
                backend = backend,
                maxNumTokens = 8192
            )
            
            activeLoraFile = loraFile
                
            protectFromLMKD()
                
            val newEngine = Engine(options)
            newEngine.initialize()
            engine = newEngine
            
            Log.i(TAG, "Model loaded successfully via LiteRT-LM.")
            LogBuffer.info(TAG, "Model loaded successfully: ${modelFile.name}")
            return@withContext true
        } catch (e: Exception) {
            Log.e(TAG, "Error loading LiteRT-LM model: ${e.message}")
            LogBuffer.error(TAG, "Failed to load model: ${e.message}")
            e.printStackTrace()
            return@withContext false
        }
    }

    /**
     * ASYNCHRONOUS Inference with Streaming (Flow)
     * Protections: mutex timeout (30s anti-deadlock), inference timeout (5min), forced cancellation
     */
    fun generateResponseStream(prompt: String): Flow<String> = callbackFlow {
        val currentEngine = engine ?: throw IllegalStateException("Model not loaded")
        Log.i(TAG, "Streaming generation requested (${prompt.length} characters)")
        LogBuffer.info(TAG, "Inference requested: ${prompt.length} chars")

        val job = launch {
            // Anti-deadlock protection: timeout on mutex acquisition
            val lockAcquired = withTimeoutOrNull(30_000L) {
                inferenceMutex.lock()
                true
            }
            if (lockAcquired == null) {
                Log.e(TAG, "DEADLOCK DETECTED: 30s timeout waiting for inference mutex!")
                LogBuffer.error(TAG, "DEADLOCK DETECTED: mutex timeout 30s")
                close(IllegalStateException("Inference engine is stuck (mutex timeout). Restart the service."))
                return@launch
            }

            isBusy = true
            try {
                var conversation: Conversation? = null
                try {
                    val convConfig = if (activeLoraFile != null && activeLoraFile!!.exists()) {
                        ConversationConfig(loraConfig = LoraConfig(loraPath = activeLoraFile!!.absolutePath))
                    } else {
                        ConversationConfig()
                    }
                    conversation = currentEngine.createConversation(convConfig)
                    cancelActiveInference = {
                        try { conversation.close() } catch (_: Exception) {}
                    }

                    // Timeout global de 5 minutes par inference
                    withTimeout(300_000L) {
                        conversation.sendMessageAsync(prompt).collect { chunk ->
                            val textChunk = chunk.toString()

                            // Clean extraction of the "Message(content=...)" wrapper from SDK
                            val unwrapped = if (textChunk.startsWith("Message(") && textChunk.endsWith(")")) {
                                textChunk.removePrefix("Message(content=").removeSuffix(")")
                            } else {
                                textChunk.substringAfter("content=", textChunk)
                            }
                            
                            val cleanedText = unwrapped
                                .replace("<end_of_turn>", "")
                                .replace("<eos>", "")

                            // isNotEmpty (NOT isNotBlank) to preserve spaces and line breaks!
                            if (cleanedText.isNotEmpty() && textChunk != "<end_of_turn>") {
                                trySend(cleanedText)
                            }
                        }
                    }

                    kotlinx.coroutines.delay(100)
                    close()
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException || (e.cause is java.io.IOException && e.cause?.message?.contains("Broken pipe") == true)) {
                        Log.i(TAG, "Inference cancelled by client (Broken pipe or Cancellation).")
                    } else {
                        Log.e(TAG, "Error during LiteRT-LM inference", e)
                        LogBuffer.error(TAG, "Inference error: ${e.message}")
                    }
                    close(e)
                } finally {
                    cancelActiveInference = null
                    try {
                        conversation?.close()
                    } catch (e: IllegalStateException) {
                        // Ignore "Conversation is closed already."
                    } catch (e: Exception) {
                        Log.w(TAG, "Error closing conversation", e)
                    }
                }
            } finally {
                isBusy = false
                inferenceMutex.unlock()
                Log.i(TAG, "Inference mutex released.")
                LogBuffer.info(TAG, "Inference finished, mutex released")
            }
        }

        awaitClose {
            try {
                cancelActiveInference?.invoke()
            } catch (e: Exception) {
                Log.w(TAG, "Error during forced inference cancellation", e)
            }
            job.cancel()
            Log.i(TAG, "Generation flow closed (forced cancellation).")
            LogBuffer.warn(TAG, "Inference cancelled (client disconnected)")
        }
    }

    /**
     * SYNCHRONOUS Inference (simulated by full flow collection)
     */
    suspend fun generateResponse(prompt: String): String {
        val stringBuilder = StringBuilder()
        generateResponseStream(prompt).collect { chunk ->
            stringBuilder.append(chunk)
        }
        return stringBuilder.toString()
    }

    fun unload() {
        engine?.close()
        engine = null
        currentModelName = ""
        Log.i(TAG, "Model unloaded from memory (LiteRT-LM).")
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

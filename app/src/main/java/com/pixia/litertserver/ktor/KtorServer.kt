package com.pixia.litertserver.ktor

import android.content.Intent
import android.util.Log
import com.pixia.litertserver.LogBuffer
import com.pixia.litertserver.LiteRTService
import com.pixia.litertserver.SettingsManager
import com.pixia.litertserver.isModelFileName
import com.pixia.litertserver.modelFile
import com.pixia.litertserver.SystemMetricsHelper
import com.pixia.litertserver.litert.LiteRTEngine
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.cio.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.request.*
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.http.HttpMethod
import io.ktor.http.HttpHeaders
import io.ktor.http.ContentType
import io.ktor.utils.io.jvm.javaio.copyTo
import io.ktor.http.withCharset
import com.pixia.litertserver.litert.ChatPrompt
import com.pixia.litertserver.litert.jsonArguments
import com.pixia.litertserver.litert.toChatPrompt
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*

class KtorServer(
    private val context: android.content.Context,
    private val liteRTEngine: LiteRTEngine,
    private val settings: SettingsManager
) {

    // Defaults included: OpenAI clients rely on constant fields such as "object" and "type".
    private val json = Json {
        encodeDefaults = true
        explicitNulls = false
        isLenient = true
        ignoreUnknownKeys = true
    }

    private var server: EmbeddedServer<*, *>? = null
    private val TAG = "KtorServer"
    private val metricsHelper = SystemMetricsHelper(context)

    private fun checkApiKey(call: ApplicationCall): Boolean {
        val configuredKey = settings.serverApiKey
        if (configuredKey.isEmpty()) return true // No key = no auth

        val authHeader = call.request.header(HttpHeaders.Authorization)
        if (authHeader == null || !authHeader.startsWith("Bearer ")) return false
        val providedKey = authHeader.removePrefix("Bearer ").trim()
        return providedKey == configuredKey
    }

    fun start() {
        if (server != null) {
            Log.i(TAG, "Ktor server is already running.")
            return
        }
        Log.i(TAG, "Starting Ktor server on port 3000...")
        LogBuffer.info(TAG, "Starting server on port 3000")
        server = embeddedServer(CIO, port = 3000, host = "0.0.0.0") {
            install(ContentNegotiation) {
                json(json)
            }
            install(CORS) {
                anyHost()
                allowHeader(HttpHeaders.ContentType)
                allowHeader(HttpHeaders.Authorization)
                allowMethod(HttpMethod.Options)
                allowMethod(HttpMethod.Get)
                allowMethod(HttpMethod.Post)
            }
            routing {
                val modelsDir = File(context.filesDir, "models")
                if (!modelsDir.exists()) modelsDir.mkdirs()

                // ============================================================
                // ADMIN WEB UI
                // ============================================================
                val adminAuth = adminAuth { settings.adminPassword }
                route("/admin") {
                    install(adminAuth)

                    get {
                        call.respondText(buildAdminHtml(modelsDir), ContentType.Text.Html)
                    }

                    get("/logs") {
                        call.respondText(buildLogsHtml(), ContentType.Text.Html)
                    }

                    post("/settings") {
                        val params = call.receiveParameters()
                        settings.isGpuEnabled = params["is_gpu_enabled"] == "on"
                        settings.isNpuEnabled = params["is_npu_enabled"] == "on"
                        settings.autoStartOnBoot = params["auto_start_on_boot"] == "on"
                        settings.isVisionEnabled = params["is_vision_enabled"] == "on"
                        // The current values are never shown, so an empty field means "unchanged".
                        if (params["clear_server_api_key"] == "on") settings.serverApiKey = ""
                        else params["server_api_key"]?.takeIf { it.isNotEmpty() }?.let { settings.serverApiKey = it }
                        if (params["clear_admin_password"] == "on") settings.adminPassword = ""
                        else params["admin_password"]?.takeIf { it.isNotEmpty() }?.let { settings.adminPassword = it }
                    
                        val maxKv = params["max_kv_tokens"]?.toIntOrNull()
                        if (maxKv != null && maxKv > 0) {
                            settings.maxKvTokens = maxKv
                        }

                        LogBuffer.info(TAG, "Settings saved (GPU=${settings.isGpuEnabled}, KV=${settings.maxKvTokens})")
                        call.respondText("<script>window.location.href='/admin';</script>", ContentType.Text.Html)
                    }

                    post("/upload_raw") {
                        val fileName = call.request.queryParameters["filename"]
                        val file = modelFile(modelsDir, fileName)
                        if (file == null) {
                            call.respondError(HttpStatusCode.BadRequest, "Invalid model file name")
                            return@post
                        }
                        // Written aside first, so an interrupted upload never passes for a valid model.
                        val partFile = File(modelsDir, "$fileName.part")
                        try {
                            val received = withContext(Dispatchers.IO) {
                                partFile.outputStream().use { call.receiveChannel().copyTo(it) }
                            }
                            val expected = call.request.contentLength()
                            if ((expected != null && received != expected) || !partFile.renameTo(file)) {
                                call.respondError(HttpStatusCode.InternalServerError, "Upload incomplete")
                                return@post
                            }
                        } finally {
                            partFile.delete()
                        }
                        LogBuffer.info(TAG, "Model uploaded: $fileName (${file.length() / (1024*1024)} MB)")
                        call.respondText("Upload OK", ContentType.Text.Plain)
                    }

                    post("/load_model") {
                        val params = call.receiveParameters()
                        val modelName = params["model_name"]
                        if (modelName != null) {
                            val file = modelFile(modelsDir, modelName)
                            if (file?.exists() == true) {
                                LogBuffer.info(TAG, "Loading model: $modelName")
                                liteRTEngine.loadModel(file)
                            }
                        }
                        call.respondText("<script>window.location.href='/admin';</script>", ContentType.Text.Html)
                    }

                    post("/unload_model") {
                        LogBuffer.info(TAG, "Manual model unloading")
                        liteRTEngine.unload()
                        call.respondText("<script>window.location.href='/admin';</script>", ContentType.Text.Html)
                    }

                    post("/delete") {
                        val params = call.receiveParameters()
                        val modelName = params["model_name"]
                        if (modelName != null) {
                            val file = modelFile(modelsDir, modelName)
                            if (file?.exists() == true) {
                                file.delete()
                                LogBuffer.info(TAG, "Model deleted: $modelName")
                                if (liteRTEngine.currentModelName == modelName) {
                                    liteRTEngine.unload()
                                }
                            }
                        }
                        call.respondText("<script>window.location.href='/admin';</script>", ContentType.Text.Html)
                    }

                    post("/restart") {
                        LogBuffer.info(TAG, "Service restart requested via web")
                        val intent = Intent(this@KtorServer.context, LiteRTService::class.java).apply {
                            action = LiteRTService.ACTION_RESTART
                        }
                        this@KtorServer.context.startService(intent)
                        call.respondText("<html><body style='background:#1a1a2e;color:#e0e0e0;font-family:sans-serif;text-align:center;padding:50px'><h2>Restarting...</h2><p>Reloading in 5 seconds</p><script>setTimeout(function(){window.location.href='/admin';},5000);</script></body></html>", ContentType.Text.Html)
                    }
                    get("/metrics") {
                        val metrics = metricsHelper.getMetrics()
                        val json = Json.encodeToString(metrics)
                        call.respondText(json, ContentType.Application.Json)
                    }

                    get("/chat") {
                        val html = this@KtorServer.context.assets.open("chat.html").use { it.readBytes() }
                        call.respondBytes(html, ContentType.Text.Html.withCharset(Charsets.UTF_8))
                    }

                    get("/status") {
                        call.respond(
                            StatusResponse(liteRTEngine.currentModelName, images = liteRTEngine.supportsImages)
                        )
                    }

                    post("/chat/completions") { chatCompletions(call, modelsDir) }
                }

                route("/api/logs") {
                    install(adminAuth)
                    get { call.respond(LogBuffer.getAll()) }
                }

                // ============================================================
                // API ENDPOINTS (protected by the API key)
                // ============================================================

                get("/v1/models") {
                    if (!checkApiKey(call)) {
                        call.respondError(HttpStatusCode.Unauthorized, "Invalid API key")
                        return@get
                    }
                    val files = modelsDir.listFiles { _, name -> isModelFileName(name) }
                    val modelsList = files?.map {
                        ModelData(id = it.name, created = it.lastModified() / 1000)
                    } ?: emptyList()

                    call.respond(ModelListResponse(data = modelsList))
                }

                get("/slots") {
                    if (!checkApiKey(call)) {
                        call.respondError(HttpStatusCode.Unauthorized, "Invalid API key")
                        return@get
                    }
                    val isProcessing = liteRTEngine.isBusy
                    val modelName = liteRTEngine.currentModelName.ifEmpty { "none" }
                    val json = """[{"id":0,"state":${if (isProcessing) 1 else 0},"model":"$modelName","is_processing":$isProcessing}]"""
                    call.respondText(json, ContentType.Application.Json)
                }

                post("/v1/chat/completions") {
                    if (checkApiKey(call)) chatCompletions(call, modelsDir)
                    else call.respondError(HttpStatusCode.Unauthorized, "Invalid API key")
                }
            }
        }.start(wait = false)
    }



    fun stop() {
        server?.stop(1000, 2000)
        server = null
        Log.i(TAG, "Ktor server stopped.")
        LogBuffer.info(TAG, "Server stopped")
    }



    private suspend fun chatCompletions(call: ApplicationCall, modelsDir: File) {
        try {
            val request = call.receive<ChatCompletionRequest>()
            // Converted before anything is sent, so that an invalid request gets a 400.
            val prompt = request.toChatPrompt()
            LogBuffer.info(TAG, "Inference request: model=${request.model}, messages=${request.messages.size}, stream=${request.stream}")
            if (request.stream == true) streamAnswer(call, request, prompt, modelsDir)
            else sendAnswer(call, request, prompt, modelsDir)
        } catch (e: Exception) {
            if (e is BadRequestException || e is IllegalArgumentException) {
                LogBuffer.warn(TAG, "Bad request: ${e.message}")
                call.respondError(HttpStatusCode.BadRequest, e.message ?: "Bad request")
            } else if (e is CancellationException || e is java.io.IOException) {
                Log.i(TAG, "Inference cancelled by client.")
            } else {
                Log.e(TAG, "Error in chat completions", e)
                LogBuffer.error(TAG, "Inference error: ${e.message}")
                try {
                    call.respondError(HttpStatusCode.InternalServerError, e.localizedMessage ?: "Unknown error")
                } catch (ignore: Exception) {}
            }
        }
    }

    /** Loads the requested model if needed. Returns an error message, or null when ready. */
    private suspend fun prepareModel(model: String, prompt: ChatPrompt, modelsDir: File): String? {
        if (model.isNotEmpty() && model != liteRTEngine.currentModelName) {
            val file = modelFile(modelsDir, model)
            if (file?.exists() != true) return "Model '$model' not found on server"
            LogBuffer.info(TAG, "API auto-loading model: $model")
            if (!liteRTEngine.loadModel(file)) return "Failed to load model $model"
        }
        return when {
            liteRTEngine.currentModelName.isEmpty() -> "No model loaded"
            prompt.hasImages && !liteRTEngine.supportsImages ->
                "Images are not available: enable image support in the settings and use a model that accepts images"
            else -> null
        }
    }

    private fun generate(request: ChatCompletionRequest, prompt: ChatPrompt) = liteRTEngine.generateResponseStream(
        if (liteRTEngine.supportsTools) prompt else request.toChatPrompt(nativeTools = false)
    )

    private suspend fun sendAnswer(call: ApplicationCall, request: ChatCompletionRequest, prompt: ChatPrompt, modelsDir: File) {
        val error = prepareModel(request.model, prompt, modelsDir)
        if (error != null) {
            call.respondError(HttpStatusCode.BadRequest, error)
            return
        }
        val model = request.model.ifEmpty { liteRTEngine.currentModelName }
        val startTime = System.currentTimeMillis()
        val text = StringBuilder()
        val toolCalls = mutableListOf<ToolCall>()
        var finishReason: String? = null
        generate(request, prompt).collect { message ->
            text.append(message.toString())
            message.toolCalls.mapTo(toolCalls) {
                ToolCall(id = newCallId(), function = ToolCallFunction(it.name, it.jsonArguments().toString()))
            }
            finishReason = message.finishReason
        }
        val tokens = text.length / 4
        logSpeed(tokens, startTime)
        call.respond(
            ChatCompletionResponse(
                id = "chatcmpl-" + UUID.randomUUID(),
                created = System.currentTimeMillis() / 1000,
                model = model,
                choices = listOf(
                    Choice(
                        index = 0,
                        message = Message("assistant", text.toString(), toolCalls.ifEmpty { null }),
                        finish_reason = openAiFinishReason(finishReason, toolCalls.isNotEmpty())
                    )
                ),
                usage = Usage(prompt_tokens = 0, completion_tokens = tokens, total_tokens = tokens)
            )
        )
    }

    private suspend fun streamAnswer(call: ApplicationCall, request: ChatCompletionRequest, prompt: ChatPrompt, modelsDir: File) {
        val responseId = "chatcmpl-" + UUID.randomUUID()
        val createdTime = System.currentTimeMillis() / 1000
        val model = request.model.ifEmpty { liteRTEngine.currentModelName }

        call.respondTextWriter(contentType = ContentType.Text.EventStream) {
            // The keep-alive ping writes from another thread: keep events whole.
            val lock = Any()
            fun send(event: String) = synchronized(lock) {
                write(event)
                flush()
            }
            fun sendChunk(delta: Delta, finishReason: String? = null) {
                val chunk = ChatCompletionChunk(
                    id = responseId, created = createdTime, model = model,
                    choices = listOf(ChunkChoice(index = 0, delta = delta, finish_reason = finishReason))
                )
                send("data: ${json.encodeToString(chunk)}\n\n")
            }

            sendChunk(Delta(role = "assistant", content = ""))
            // Prevents client timeouts during a long prefill or model load.
            val pingJob = CoroutineScope(Dispatchers.IO).launch {
                while (isActive) {
                    delay(5000)
                    try {
                        send(":\n\n") // SSE comment
                    } catch (e: Exception) {
                        break
                    }
                }
            }
            try {
                var error = prepareModel(request.model, prompt, modelsDir)
                if (error == null) {
                    var tokenCount = 0
                    var callCount = 0
                    var finishReason: String? = null
                    val startTime = System.currentTimeMillis()
                    try {
                        generate(request, prompt).collect { message ->
                            finishReason = message.finishReason
                            val text = message.toString()
                            if (text.isNotEmpty()) {
                                tokenCount++
                                sendChunk(Delta(content = text))
                            }
                            for (toolCall in message.toolCalls) {
                                val function = ToolCallFunctionChunk(toolCall.name, toolCall.jsonArguments().toString())
                                sendChunk(Delta(tool_calls = listOf(ToolCallChunk(callCount++, newCallId(), function = function))))
                            }
                        }
                        logSpeed(tokenCount, startTime)
                        sendChunk(Delta(), openAiFinishReason(finishReason, callCount > 0))
                    } catch (e: Exception) {
                        if (e is CancellationException || e is java.io.IOException) throw e
                        Log.e(TAG, "Error while streaming", e)
                        error = e.message ?: "Unknown error"
                    }
                }
                if (error != null) {
                    LogBuffer.error(TAG, "Inference error: $error")
                    sendChunk(Delta(content = "\n[Error: $error]"), "error")
                }
                send("data: [DONE]\n\n")
            } finally {
                pingJob.cancel()
            }
        }
    }

    private fun newCallId() = "call_" + UUID.randomUUID()

    private fun openAiFinishReason(reason: String?, hasToolCalls: Boolean) = when {
        hasToolCalls -> "tool_calls"
        reason == "max_tokens" -> "length"
        else -> "stop"
    }

    private fun logSpeed(tokens: Int, startTime: Long) {
        val durationMs = (System.currentTimeMillis() - startTime).coerceAtLeast(1)
        val tps = String.format(java.util.Locale.US, "%.1f", tokens * 1000.0 / durationMs)
        LogBuffer.info(TAG, "Benchmark: ~$tokens tokens in ${durationMs}ms (~$tps tokens/sec)")
    }

    private suspend fun ApplicationCall.respondError(status: HttpStatusCode, message: String) =
        respondText(Json.encodeToString(mapOf("error" to message)), ContentType.Application.Json, status)

    // ============================================================
    // HTML Builders
    // ============================================================

    private fun buildAdminHtml(modelsDir: File): String {
        val currentModel = liteRTEngine.currentModelName
        val isBusy = liteRTEngine.isBusy

        val localModels = modelsDir.listFiles { _, name -> isModelFileName(name) }
            ?.sortedBy { it.name }
            ?.joinToString("") { file ->
                val sizeMb = file.length() / (1024 * 1024)
                val isLoaded = (file.name == currentModel)
                val statusBadge = if (isLoaded) "<span class='badge active'>ACTIVE</span>" else ""
                val actionBtn = if (isLoaded) {
                    "<form method='POST' action='/admin/unload_model'><button type='submit' class='btn btn-warning btn-sm'>Unload</button></form>"
                } else {
                    "<form method='POST' action='/admin/load_model'><input type='hidden' name='model_name' value='${file.name}'><button type='submit' class='btn btn-primary btn-sm'>Load</button></form>"
                }
                """
                <div class='model-item'>
                    <div><b>${file.name}</b> <span class='text-muted'>(${sizeMb} MB)</span> $statusBadge</div>
                    <div class='model-actions'>
                        $actionBtn
                        <form method='POST' action='/admin/delete' onsubmit='return confirm("Delete this model?");'>
                            <input type='hidden' name='model_name' value='${file.name}'>
                            <button type='submit' class='btn btn-danger btn-sm'>Delete</button>
                        </form>
                    </div>
                </div>
                """
            } ?: "<p class='text-muted'>No models found.</p>"

        val statusText = if (currentModel.isNotEmpty()) {
            if (isBusy) "<span class='badge busy'>INFERENCE</span> $currentModel"
            else "<span class='badge active'>READY</span> $currentModel"
        } else {
            "<span class='badge idle'>NO MODEL</span>"
        }

        return """
<!DOCTYPE html>
<html>
<head>
<title>Pix-IA</title>
<meta name="viewport" content="width=device-width, initial-scale=1">
<style>
*{box-sizing:border-box;margin:0;padding:0}
body{font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;background:#111827;color:#d1d5db;padding:16px;max-width:900px;margin:auto;font-size:14px}
h1{color:#f3f4f6;margin-bottom:16px;font-size:22px}
h2{color:#9ca3af;margin:20px 0 8px;font-size:16px;border-bottom:1px solid #374151;padding-bottom:4px}
.card{background:#1f2937;padding:14px;border-radius:8px;margin-bottom:12px;border:1px solid #374151}
.badge{display:inline-block;padding:2px 8px;border-radius:10px;font-size:11px;font-weight:600;margin-left:6px}
.active{background:#065f46;color:#6ee7b7}
.busy{background:#92400e;color:#fcd34d}
.idle{background:#374151;color:#9ca3af}
label{display:block;margin:6px 0 3px;color:#9ca3af;font-size:13px}
input[type="text"],input[type="password"],input[type="url"]{width:100%;padding:7px;background:#374151;border:1px solid #4b5563;border-radius:4px;color:#f3f4f6;font-size:13px}
input[type="checkbox"]{margin-right:6px}
.btn{padding:6px 14px;border:none;border-radius:4px;cursor:pointer;font-size:13px;font-weight:500;display:inline-block}
.btn-sm{padding:4px 10px;font-size:12px}
.btn-primary{background:#2563eb;color:#fff}
.btn-success{background:#059669;color:#fff}
.btn-danger{background:#dc2626;color:#fff}
.btn-warning{background:#d97706;color:#fff}
.btn-secondary{background:#4b5563;color:#fff}
.btn:hover{opacity:0.85}
.model-item{display:flex;align-items:center;justify-content:space-between;padding:8px 0;border-bottom:1px solid #374151}
.model-item:last-child{border-bottom:none}
.model-actions{display:flex;gap:4px}
.model-actions form{display:inline}
.text-muted{color:#6b7280;font-size:12px}
.progress-bar{width:100%;background:#374151;border-radius:4px;height:18px;margin:8px 0;overflow:hidden}
.progress-fill{height:100%;background:#2563eb;transition:width 0.3s;text-align:center;color:#fff;font-size:11px;line-height:18px}
.nav{display:flex;gap:8px;margin-bottom:16px}
.nav a{color:#60a5fa;text-decoration:none;padding:5px 10px;border:1px solid #374151;border-radius:4px;font-size:13px}
.nav a:hover{background:#1f2937}
.row{display:flex;gap:8px;flex-wrap:wrap}
.row>*{flex:1;min-width:200px}
</style>
</head>
<body>
<h1>Pix-IA</h1>
<div class="nav">
    <a href="/admin">Admin</a>
    <a href="/admin/chat">Chat</a>
    <a href="/admin/logs">Logs</a>
</div>

<div class="card">
    <h2>Status</h2>
    <p>$statusText</p>
</div>

<div class="card">
    <h2>Hardware Metrics</h2>
    <p class="text-muted">RAM: <span id="ramText">Loading...</span></p>
    <div class="progress-bar"><div id="ramBar" class="progress-fill" style="width:0%">0%</div></div>
    <p class="text-muted">Temperature: <span id="tempText" style="font-weight:bold;color:#fca5a5;">-- &deg;C</span></p>
</div>

<div class="card">
    <h2>Settings</h2>
    <form method="POST" action="/admin/settings">
        <div class="row">
            <div>
                <label><input type="checkbox" name="is_gpu_enabled" ${if(settings.isGpuEnabled) "checked" else ""}> GPU (GpuDelegate)</label>
                <label><input type="checkbox" name="is_npu_enabled" ${if(settings.isNpuEnabled) "checked" else ""}> NPU (NnApiDelegate)</label>
                <label><input type="checkbox" name="auto_start_on_boot" ${if(settings.autoStartOnBoot) "checked" else ""}> Auto-start on boot</label>
                <label><input type="checkbox" name="is_vision_enabled" ${if(settings.isVisionEnabled) "checked" else ""}> Image support (uses more RAM)</label>
                <p class="text-muted">Unload and load the model again to apply hardware changes.</p>
            </div>
            <div>
                <label>Server API Key (Bearer token)</label>
                <input type="password" name="server_api_key" autocomplete="new-password" placeholder="${if (settings.serverApiKey.isEmpty()) "Not set = no auth" else "Set - leave empty to keep it"}">
                <label><input type="checkbox" name="clear_server_api_key"> Remove the API key</label>
                <label>Admin password (to open this page from another device)</label>
                <input type="password" name="admin_password" autocomplete="new-password" placeholder="${if (settings.adminPassword.isEmpty()) "Not set = this phone only" else "Set - leave empty to keep it"}">
                <label><input type="checkbox" name="clear_admin_password"> Remove the password (this phone only)</label>
                <label>Max KV Cache Tokens (Reduce if OOM/Crashes)</label>
                <input type="number" name="max_kv_tokens" value="${settings.maxKvTokens}" placeholder="4096" style="width:100%;padding:7px;background:#374151;border:1px solid #4b5563;border-radius:4px;color:#f3f4f6;font-size:13px">
            </div>
        </div>
        <br>
        <button type="submit" class="btn btn-success">Save</button>
    </form>
</div>

<div class="card">
    <h2>Models</h2>
    $localModels
</div>

<div class="card">
    <h2>Import a model</h2>
    <p class="text-muted">Upload from browser (.tflite / .litertlm)</p>
    <input type="file" id="model_file" accept=".tflite,.litertlm" style="margin:8px 0"><br>
    <button id="uploadBtn" onclick="uploadModel()" class="btn btn-primary">Upload</button>
    <div id="uploadProgress" style="display:none">
        <div class="progress-bar"><div id="uploadBar" class="progress-fill">0%</div></div>
        <p id="uploadStatus" class="text-muted"></p>
    </div>
</div>
<div class="card">
    <h2>Service</h2>
    <form method="POST" action="/admin/restart" onsubmit="return confirm('Restart the service?');">
        <button type="submit" class="btn btn-warning">Restart service</button>
    </form>
</div>

<script>
function uploadModel(){
    var fi=document.getElementById('model_file');
    if(fi.files.length===0){alert('Select a file.');return;}
    var file=fi.files[0];
    var xhr=new XMLHttpRequest();
    xhr.open('POST','/admin/upload_raw?filename='+encodeURIComponent(file.name),true);
    xhr.setRequestHeader('Content-Type','application/octet-stream');
    document.getElementById('uploadProgress').style.display='block';
    document.getElementById('uploadBtn').disabled=true;
    xhr.upload.addEventListener('progress',function(e){
        if(e.lengthComputable){
            var p=Math.round((e.loaded/e.total)*100);
            document.getElementById('uploadBar').style.width=p+'%';
            document.getElementById('uploadBar').innerHTML=p+'%';
            document.getElementById('uploadStatus').innerHTML=(e.loaded/(1024*1024)).toFixed(1)+' MB / '+(e.total/(1024*1024)).toFixed(1)+' MB';
        }
    });
    xhr.addEventListener('load',function(){
        if(xhr.status==200){document.getElementById('uploadStatus').innerHTML='Upload complete.';setTimeout(function(){location.reload();},1500);}
        else{document.getElementById('uploadStatus').innerHTML='Upload error.';document.getElementById('uploadBtn').disabled=false;}
    });
    xhr.addEventListener('error',function(){document.getElementById('uploadStatus').innerHTML='Network error.';document.getElementById('uploadBtn').disabled=false;});
    xhr.send(file);
}
function pollMetrics() {
    fetch('/admin/metrics').then(r=>r.json()).then(d=>{
        var ramPct = 0;
        if(d.ramTotalMb > 0) ramPct = Math.round((d.ramAppMb / d.ramTotalMb) * 100);
        document.getElementById('ramText').innerHTML = 'App: ' + d.ramAppMb + ' MB / Total: ' + d.ramTotalMb + ' MB';
        document.getElementById('ramBar').style.width = ramPct + '%';
        document.getElementById('ramBar').innerHTML = ramPct + '%';
        document.getElementById('tempText').innerHTML = d.tempC.toFixed(1) + ' &deg;C';
        setTimeout(pollMetrics, 3000);
    }).catch(e=>{ setTimeout(pollMetrics, 3000); });
}
setTimeout(pollMetrics, 1000);

</script>
</body>
</html>
        """.trimIndent()
    }

    private fun buildLogsHtml(): String {
        val logs = LogBuffer.getAll()
        val logsHtml = if (logs.isEmpty()) {
            "<p class='text-muted'>No logs.</p>"
        } else {
            logs.reversed().joinToString("\n") { line ->
                val escaped = line.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                val colorClass = when {
                    line.contains("] E/") -> "log-error"
                    line.contains("] W/") -> "log-warn"
                    else -> "log-info"
                }
                "<div class='log-line $colorClass'>$escaped</div>"
            }
        }

        return """
<!DOCTYPE html>
<html>
<head>
<title>LiteRT Logs</title>
<meta name="viewport" content="width=device-width, initial-scale=1">
<style>
*{box-sizing:border-box;margin:0;padding:0}
body{font-family:'Courier New',monospace;background:#111827;color:#d1d5db;padding:16px;font-size:12px}
h1{font-family:-apple-system,sans-serif;color:#f3f4f6;margin-bottom:8px;font-size:20px}
.nav{display:flex;gap:8px;margin-bottom:12px}
.nav a{color:#60a5fa;text-decoration:none;padding:5px 10px;border:1px solid #374151;border-radius:4px;font-size:13px;font-family:-apple-system,sans-serif}
.nav a:hover{background:#1f2937}
.controls{margin-bottom:8px;font-family:-apple-system,sans-serif}
.controls button{margin-right:8px}
.btn{padding:4px 10px;border:none;border-radius:4px;cursor:pointer;font-size:12px;font-weight:500}
.btn-secondary{background:#4b5563;color:#fff}
.log-container{background:#0d1117;border:1px solid #374151;border-radius:4px;padding:8px;max-height:80vh;overflow-y:auto}
.log-line{padding:1px 4px;white-space:pre-wrap;word-break:break-all}
.log-error{color:#f87171}
.log-warn{color:#fbbf24}
.log-info{color:#9ca3af}
.text-muted{color:#6b7280}
</style>
</head>
<body>
<h1>Logs (${logs.size})</h1>
<div class="nav">
    <a href="/admin">Admin</a>
    <a href="/admin/chat">Chat</a>
    <a href="/admin/logs">Logs</a>
</div>
<div class="controls">
    <button class="btn btn-secondary" onclick="location.reload()">Refresh</button>
    <label style="font-size:12px;color:#9ca3af"><input type="checkbox" id="autoRefresh"> Auto-refresh (5s)</label>
</div>
<div class="log-container" id="logContainer">
$logsHtml
</div>
<script>
var cb=document.getElementById('autoRefresh');
var timer;
function startTimer(){timer=setInterval(function(){location.reload();},5000);}
if(sessionStorage.getItem('autoRefresh')==='true'){
    cb.checked=true;
    startTimer();
}
cb.addEventListener('change',function(){
    sessionStorage.setItem('autoRefresh',this.checked);
    if(this.checked){startTimer();}
    else{clearInterval(timer);}
});
</script>
</body>
</html>
        """.trimIndent()
    }
}


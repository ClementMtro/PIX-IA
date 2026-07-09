package com.pixia.litertserver.ktor

import android.content.Intent
import android.util.Log
import com.pixia.litertserver.LogBuffer
import com.pixia.litertserver.LiteRTService
import com.pixia.litertserver.SettingsManager
import com.pixia.litertserver.SystemMetricsHelper
import com.pixia.litertserver.litert.LiteRTEngine
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.cio.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.request.*
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.http.HttpMethod
import io.ktor.http.HttpHeaders
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation as ClientContentNegotiation
import io.ktor.client.request.get as clientGet
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.http.content.streamProvider
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.encodeToString
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*

class KtorServer(
    private val context: android.content.Context,
    private val liteRTEngine: LiteRTEngine,
    private val settings: SettingsManager
) {

    private var server: ApplicationEngine? = null
    private val TAG = "KtorServer"
    private val metricsHelper = SystemMetricsHelper(context)

    private val httpClient = HttpClient(ClientCIO) {
        install(ClientContentNegotiation) {
            json(Json {
                ignoreUnknownKeys = true
                isLenient = true
            })
        }
        install(io.ktor.client.plugins.HttpRedirect) {
            checkHttpMethod = false
            allowHttpsDowngrade = false
        }
        install(io.ktor.client.plugins.UserAgent) {
            agent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"
        }
        engine {
            requestTimeout = 600_000 // 10 minutes for large downloads
        }
    }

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
            Log.i(TAG, "Le serveur Ktor est deja in progress d'execution.")
            return
        }
        Log.i(TAG, "Starting Ktor server on port 3000...")
        LogBuffer.info(TAG, "Starting server on port 3000")
        server = embeddedServer(CIO, port = 3000, host = "0.0.0.0") {
            install(ContentNegotiation) {
                json(Json {
                    prettyPrint = true
                    isLenient = true
                    ignoreUnknownKeys = true
                })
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
                get("/admin") {
                    call.respondText(buildAdminHtml(modelsDir), ContentType.Text.Html)
                }

                get("/admin/logs") {
                    call.respondText(buildLogsHtml(), ContentType.Text.Html)
                }

                get("/api/logs") {
                    val logs = LogBuffer.getAll()
                    val json = Json.encodeToString(logs)
                    call.respondText(json, ContentType.Application.Json)
                }

                post("/admin/settings") {
                    val params = call.receiveParameters()
                    settings.isGpuEnabled = params["is_gpu_enabled"] == "on"
                    settings.isNpuEnabled = params["is_npu_enabled"] == "on"
                    settings.autoStartOnBoot = params["auto_start_on_boot"] == "on"
                    settings.serverApiKey = params["server_api_key"] ?: ""
                    
                    val maxKv = params["max_kv_tokens"]?.toIntOrNull()
                    if (maxKv != null && maxKv > 0) {
                        settings.maxKvTokens = maxKv
                    }

                    LogBuffer.info(TAG, "Settings saved (GPU=${settings.isGpuEnabled}, KV=${settings.maxKvTokens})")
                    call.respondText("<script>window.location.href='/admin';</script>", ContentType.Text.Html)
                }

                post("/admin/upload_raw") {
                    val fileName = call.request.queryParameters["filename"] ?: "model.litertlm"
                    val file = File(modelsDir, fileName)
                    withContext(Dispatchers.IO) {
                        val channel = call.receiveChannel()
                        file.outputStream().buffered().use { output ->
                            val buffer = ByteArray(8192)
                            while (!channel.isClosedForRead) {
                                val read = channel.readAvailable(buffer, 0, buffer.size)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                    LogBuffer.info(TAG, "Model uploaded: $fileName (${file.length() / (1024*1024)} MB)")
                    call.respondText("Upload OK", ContentType.Text.Plain)
                }

                post("/admin/load_model") {
                    val params = call.receiveParameters()
                    val modelName = params["model_name"]
                    if (modelName != null) {
                        val file = File(modelsDir, modelName)
                        if (file.exists()) {
                            LogBuffer.info(TAG, "Loading model: $modelName")
                            liteRTEngine.unload()
                            liteRTEngine.loadModel(file, null, settings.isGpuEnabled, settings.isNpuEnabled)
                            liteRTEngine.currentModelName = modelName
                            settings.lastLoadedModel = modelName
                        }
                    }
                    call.respondText("<script>window.location.href='/admin';</script>", ContentType.Text.Html)
                }

                post("/admin/unload_model") {
                    LogBuffer.info(TAG, "Manual model unloading")
                    liteRTEngine.unload()
                    liteRTEngine.currentModelName = ""
                    call.respondText("<script>window.location.href='/admin';</script>", ContentType.Text.Html)
                }

                post("/admin/delete") {
                    val params = call.receiveParameters()
                    val modelName = params["model_name"]
                    if (modelName != null) {
                        val file = File(modelsDir, modelName)
                        if (file.exists()) {
                            file.delete()
                            LogBuffer.info(TAG, "Model deleted: $modelName")
                            if (liteRTEngine.currentModelName == modelName) {
                                liteRTEngine.unload()
                            }
                        }
                    }
                    call.respondText("<script>window.location.href='/admin';</script>", ContentType.Text.Html)
                }

                post("/admin/restart") {
                    LogBuffer.info(TAG, "Service restart requested via web")
                    val intent = Intent(this@KtorServer.context, LiteRTService::class.java).apply {
                        action = LiteRTService.ACTION_RESTART
                    }
                    this@KtorServer.context.startService(intent)
                    call.respondText("<html><body style='background:#1a1a2e;color:#e0e0e0;font-family:sans-serif;text-align:center;padding:50px'><h2>Redemarrage in progress...</h2><p>Rechargement dans 5 secondes</p><script>setTimeout(function(){window.location.href='/admin';},5000);</script></body></html>", ContentType.Text.Html)
                }
                get("/admin/metrics") {
                    val metrics = metricsHelper.getMetrics()
                    val json = Json.encodeToString(metrics)
                    call.respondText(json, ContentType.Application.Json)
                }

                // ============================================================
                // API ENDPOINTS (protegees par API Key)
                // ============================================================

                get("/v1/models") {
                    if (!checkApiKey(call)) {
                        call.respond(HttpStatusCode.Unauthorized, """{"error":"Invalid API key"}""")
                        return@get
                    }
                    val files = modelsDir.listFiles { _, name -> name.endsWith(".tflite") || name.endsWith(".litertlm") }
                    val modelsList = files?.map {
                        ModelData(id = it.name, created = it.lastModified() / 1000)
                    } ?: emptyList()

                    call.respond(ModelListResponse(data = modelsList))
                }

                get("/slots") {
                    if (!checkApiKey(call)) {
                        call.respond(HttpStatusCode.Unauthorized, """{"error":"Invalid API key"}""")
                        return@get
                    }
                    val isProcessing = liteRTEngine.isBusy
                    val modelName = liteRTEngine.currentModelName.ifEmpty { "none" }
                    val json = """[{"id":0,"state":${if (isProcessing) 1 else 0},"model":"$modelName","is_processing":$isProcessing}]"""
                    call.respondText(json, ContentType.Application.Json)
                }

                post("/v1/chat/completions") {
                    if (!checkApiKey(call)) {
                        call.respond(HttpStatusCode.Unauthorized, """{"error":"Invalid API key"}""")
                        return@post
                    }
                    try {
                        val request = call.receive<ChatCompletionRequest>()
                        LogBuffer.info(TAG, "Inference request: model=${request.model}, messages=${request.messages.size}, stream=${request.stream}")

                        // HELPER FOR AUTO-LOADING
                        val loadRequestedModel = suspend {
                            val requestedModel = request.model
                            if (requestedModel != liteRTEngine.currentModelName && requestedModel.isNotEmpty()) {
                                val modelFile = File(modelsDir, requestedModel)
                                if (modelFile.exists()) {
                                    LogBuffer.info(TAG, "API auto-loading model: $requestedModel")
                                    liteRTEngine.unload()
                                    val loaded = liteRTEngine.loadModel(modelFile, null, settings.isGpuEnabled, settings.isNpuEnabled)
                                    if (loaded) {
                                        liteRTEngine.currentModelName = requestedModel
                                        settings.lastLoadedModel = requestedModel
                                        null // Success
                                    } else {
                                        LogBuffer.error(TAG, "API failed to load model: $requestedModel")
                                        "Failed to load model $requestedModel"
                                    }
                                } else {
                                    LogBuffer.error(TAG, "API requested unknown model: $requestedModel")
                                    "Model '$requestedModel' not found on server"
                                }
                            } else null
                        }

                        // NORMAL INFERENCE (Local)
                        val finalMessages = request.messages
                        val prompt = buildPrompt(request.model, finalMessages)
                        LogBuffer.info(TAG, "Prompt built: ${prompt.length} chars, ${finalMessages.size} messages")

                        if (request.stream == true) {
                            val responseId = "chatcmpl-" + UUID.randomUUID().toString()
                            val createdTime = System.currentTimeMillis() / 1000

                            call.respondTextWriter(contentType = ContentType.Text.EventStream) {
                                val initialChunk = ChatCompletionChunk(
                                    id = responseId,
                                    created = createdTime,
                                    model = request.model,
                                    choices = listOf(ChunkChoice(index = 0, delta = Delta(role = "assistant", content = "")))
                                )
                                write("data: ${Json.encodeToString(initialChunk)}\n\n")
                                flush()

                                // KEEP-ALIVE PING (Prevent client timeout during long prefill or load)
                                val pingJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                                    while (isActive) {
                                        kotlinx.coroutines.delay(5000)
                                        try {
                                            write(":\n\n") // SSE comment
                                            flush()
                                        } catch (e: Exception) {
                                            break
                                        }
                                    }
                                }

                                try {

                                val error = loadRequestedModel()
                                if (error != null) {
                                    val errChunk = ChatCompletionChunk(id = responseId, created = createdTime, model = request.model, choices = listOf(ChunkChoice(index = 0, delta = Delta(content = "\n[Error: $error]"))))
                                    write("data: ${Json.encodeToString(errChunk)}\n\n")
                                    write("data: [DONE]\n\n")
                                    flush()
                                    return@respondTextWriter
                                }

                                val flow = liteRTEngine.generateResponseStream(prompt)
                                var tokenCount = 0
                                val startTime = System.currentTimeMillis()

                                flow.collect { token ->
                                    tokenCount++
                                    val chunk = ChatCompletionChunk(id = responseId, created = createdTime, model = request.model, choices = listOf(ChunkChoice(index = 0, delta = Delta(content = token))))
                                    write("data: ${Json.encodeToString(chunk)}\n\n")
                                    flush()
                                }

                                val durationMs = System.currentTimeMillis() - startTime
                                val tps = if (durationMs > 0) String.format(java.util.Locale.US, "%.1f", (tokenCount * 1000.0) / durationMs) else "0.0"
                                LogBuffer.info(TAG, "Benchmark: $tokenCount tokens in ${durationMs}ms ($tps tokens/sec)")

                                    val finalChunk = ChatCompletionChunk(
                                        id = responseId,
                                        created = createdTime,
                                        model = request.model,
                                        choices = listOf(ChunkChoice(index = 0, delta = Delta(), finish_reason = "stop"))
                                    )
                                    write("data: ${Json.encodeToString(finalChunk)}\n\n")
                                    write("data: [DONE]\n\n")
                                    flush()
                                } finally {
                                    pingJob.cancel()
                                }
                            }
                        } else {
                            val error = loadRequestedModel()
                            if (error != null) {
                                call.respond(HttpStatusCode.BadRequest, """{"error":"$error"}""")
                                return@post
                            }
                            
                            val startTime = System.currentTimeMillis()
                            val responseText = liteRTEngine.generateResponse(prompt)
                            val durationMs = System.currentTimeMillis() - startTime
                            val estimatedTokens = responseText.length / 4
                            val tps = if (durationMs > 0) String.format(java.util.Locale.US, "%.1f", (estimatedTokens * 1000.0) / durationMs) else "0.0"
                            LogBuffer.info(TAG, "Benchmark: ~$estimatedTokens tokens in ${durationMs}ms (~$tps tokens/sec)")

                            call.respond(HttpStatusCode.OK, buildChatResponse(request.model, responseText, estimatedTokens))
                        }

                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException || (e is java.io.IOException && e.message?.contains("Broken pipe") == true)) {
                            Log.i(TAG, "Inference cancelled by client (Broken pipe or Cancellation).")
                        } else {
                            Log.e(TAG, "Error /v1/chat/completions", e)
                            LogBuffer.error(TAG, "Inference error: ${e.message}")
                            try {
                                call.respond(HttpStatusCode.InternalServerError, e.localizedMessage ?: "Unknown error")
                            } catch (ignore: Exception) {}
                        }
                    }
                }
            }
        }.start(wait = false)
    }



    fun stop() {
        server?.stop(1000, 2000)
        server = null
        httpClient.close()
        Log.i(TAG, "Ktor server stopped.")
        LogBuffer.info(TAG, "Server stopped")
    }



    private fun buildChatResponse(model: String, content: String, completionTokens: Int = 0): ChatCompletionResponse {
        return ChatCompletionResponse(
            id = "chatcmpl-" + UUID.randomUUID().toString(),
            created = System.currentTimeMillis() / 1000,
            model = model,
            choices = listOf(Choice(index = 0, message = Message(role = "assistant", content = content), finish_reason = "stop")),
            usage = Usage(prompt_tokens = 0, completion_tokens = completionTokens, total_tokens = completionTokens)
        )
    }

    private fun buildPrompt(modelName: String, messages: List<Message>): String {
        val builder = StringBuilder()
        // Format standard (Gemma)
        for (msg in messages) {
            val content = msg.content ?: continue
            when (msg.role) {
                "system" -> builder.append("<start_of_turn>user\n[System Instructions] $content<end_of_turn>\n")
                "user" -> builder.append("<start_of_turn>user\n$content<end_of_turn>\n")
                "tool" -> builder.append("<start_of_turn>user\n[Tool Result] $content<end_of_turn>\n")
                else -> builder.append("<start_of_turn>model\n$content<end_of_turn>\n")
            }
        }
        builder.append("<start_of_turn>model\n")
        return builder.toString()
    }

    // ============================================================
    // HTML Builders
    // ============================================================

    private fun buildAdminHtml(modelsDir: File): String {
        val currentModel = liteRTEngine.currentModelName
        val isBusy = liteRTEngine.isBusy

        val localModels = modelsDir.listFiles { _, name -> name.endsWith(".tflite") || name.endsWith(".litertlm") }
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
            </div>
            <div>
                <label>Server API Key (Bearer token)</label>
                <input type="password" name="server_api_key" value="${settings.serverApiKey}" placeholder="Leave empty = no auth">
                <label>Max KV Cache Tokens (Reduce if OOM/Crashes)</label>
                <input type="number" name="max_kv_tokens" value="${settings.maxKvTokens}" placeholder="8192" style="width:100%;padding:7px;background:#374151;border:1px solid #4b5563;border-radius:4px;color:#f3f4f6;font-size:13px">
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


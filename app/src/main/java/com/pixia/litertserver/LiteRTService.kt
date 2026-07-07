package com.pixia.litertserver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.pixia.litertserver.ktor.KtorServer
import com.pixia.litertserver.litert.LiteRTEngine
import kotlinx.coroutines.*
import java.io.File

class LiteRTService : Service() {

    private val TAG = "LiteRTService"
    private val CHANNEL_ID = "LiteRTServerChannel"
    private val NOTIFICATION_ID = 1

    private lateinit var liteRTEngine: LiteRTEngine
    private lateinit var ktorServer: KtorServer
    private lateinit var settingsManager: SettingsManager
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val ACTION_RESTART = "ACTION_RESTART"
        const val ACTION_CHANGE_MODEL = "ACTION_CHANGE_MODEL"
        const val EXTRA_MODEL_NAME = "extra_model_name"
        const val EXTRA_LORA_NAME = "extra_lora_name"
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Service created.")
        LogBuffer.info(TAG, "Service created")
        createNotificationChannel()
        liteRTEngine = LiteRTEngine(applicationContext)
        settingsManager = SettingsManager(this)
        ktorServer = KtorServer(this, liteRTEngine, settingsManager)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        Log.i(TAG, "Received action: $action")
        LogBuffer.info(TAG, "Received action: $action")

        when (action) {
            ACTION_START -> {
                startForegroundService()
                startServer()
            }
            ACTION_RESTART -> {
                LogBuffer.info(TAG, "Restarting service...")
                stopServer()
                // Recreate the engine and server
                liteRTEngine = LiteRTEngine(applicationContext)
                ktorServer = KtorServer(this, liteRTEngine, settingsManager)
                startServer()
                LogBuffer.info(TAG, "Service restarted successfully")
            }
            ACTION_CHANGE_MODEL -> {
                val modelName = intent?.getStringExtra(EXTRA_MODEL_NAME)
                val loraName = intent?.getStringExtra(EXTRA_LORA_NAME)
                if (modelName != null) {
                    changeModel(modelName, loraName)
                } else {
                    Log.w(TAG, "No model name provided for change.")
                }
            }
            ACTION_STOP -> {
                stopServer()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundService() {
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LiteRT API Server")
            .setContentText("AI Inference Server Active (Port 3000)")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        try {
            startForeground(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start Foreground Service: ${e.message}")
            LogBuffer.error(TAG, "Foreground Service failed: ${e.message}")
        }
    }

    private fun startServer() {
        ktorServer.start()
        // Auto-load the last used model
        val lastModel = settingsManager.lastLoadedModel
        if (lastModel.isNotEmpty()) {
            serviceScope.launch {
                val modelsDir = File(applicationContext.filesDir, "models")
                val modelFile = File(modelsDir, lastModel)
                if (modelFile.exists()) {
                    LogBuffer.info(TAG, "Auto-loading last model: $lastModel")
                    val success = liteRTEngine.loadModel(modelFile, null, settingsManager.isGpuEnabled, settingsManager.isNpuEnabled)
                    if (success) {
                        liteRTEngine.currentModelName = lastModel
                        LogBuffer.info(TAG, "Model $lastModel loaded successfully")
                    } else {
                        LogBuffer.error(TAG, "Failed to load $lastModel")
                    }
                } else {
                    LogBuffer.warn(TAG, "Last model not found: ${modelFile.absolutePath}")
                }
            }
        }
    }

    private fun changeModel(modelName: String, loraName: String?) {
        serviceScope.launch {
            Log.i(TAG, "Model change requested: $modelName (LoRA: $loraName)")
            LogBuffer.info(TAG, "Changing model: $modelName" + if (!loraName.isNullOrEmpty()) " with LoRA $loraName" else "")
            liteRTEngine.unload()

            val internalDir = applicationContext.filesDir
            val modelFile = File(internalDir, "models/$modelName")
            val loraFile = if (!loraName.isNullOrEmpty() && loraName != "none") File(internalDir, "loras/$loraName") else null

            if (modelFile.exists()) {
                liteRTEngine.loadModel(modelFile, if (loraFile?.exists() == true) loraFile else null, settingsManager.isGpuEnabled, settingsManager.isNpuEnabled)
                liteRTEngine.currentModelName = modelName
                settingsManager.lastLoadedModel = modelName
                Log.i(TAG, "New model loaded successfully.")
                LogBuffer.info(TAG, "Model $modelName loaded")
            } else {
                Log.e(TAG, "Model file does not exist: ${modelFile.absolutePath}")
                LogBuffer.error(TAG, "Model not found: ${modelFile.absolutePath}")
            }
        }
    }

    private fun stopServer() {
        ktorServer.stop()
        liteRTEngine.unload()
        serviceScope.cancel()
        LogBuffer.info(TAG, "Service stopped")
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    override fun onDestroy() {
        stopServer()
        super.onDestroy()
        Log.i(TAG, "Service destroyed.")
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(
                CHANNEL_ID,
                "LiteRT Server Channel",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(serviceChannel)
        }
    }
}

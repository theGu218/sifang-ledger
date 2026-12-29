package io.github.thegu218.sifang_ledger

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import io.github.thegu218.sifang_ledger.bridge.BridgeCallException
import io.github.thegu218.sifang_ledger.bridge.LedgerV2Bridge
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : FlutterActivity() {
    companion object {
        private const val CHANNEL_NAME = "io.github.thegu218.sifang_ledger/auto_capture"
        const val ACTION_QUICK_PICK_IMAGE = "io.github.thegu218.sifang_ledger.ACTION_QUICK_PICK_IMAGE"
        const val EXTRA_QUICK_PICK_IMAGE = "quick_pick_image"
    }

    private var methodChannel: MethodChannel? = null
    private var ledgerV2Channel: MethodChannel? = null
    private var ledgerV2Bridge: LedgerV2Bridge? = null
    private var ledgerV2Executor: ExecutorService? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingSharedImagePath: String? = null
    private var pendingQuickPickImage: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        ledgerV2Channel?.setMethodCallHandler(null)
        ledgerV2Channel = null
        val bridge = ledgerV2Bridge
        ledgerV2Bridge = null
        val executor = ledgerV2Executor
        ledgerV2Executor = null
        if (executor != null) {
            executor.execute { bridge?.close() }
            executor.shutdown()
        } else {
            bridge?.close()
        }
        super.onDestroy()
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        // 启动新版桥接即激活 v2 门禁，封口旧直写路径。
        AutoCapturePrefs.setV2GateActive(this, true)

        val bridge = ledgerV2Bridge ?: LedgerV2Bridge.forContext(this).also { ledgerV2Bridge = it }
        val executor = ledgerV2Executor ?: Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "sifang-ledger-v2").apply { isDaemon = true }
        }.also { ledgerV2Executor = it }

        val v2Channel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, LedgerV2Bridge.CHANNEL_NAME)
        ledgerV2Channel = v2Channel
        v2Channel.setMethodCallHandler { call, result ->
            val rawArgs = call.arguments as? Map<*, *>
            val method = call.method
            executor.execute {
                try {
                    val response = bridge.dispatch(method, rawArgs)
                    mainHandler.post { result.success(response) }
                } catch (e: BridgeCallException) {
                    mainHandler.post { result.error(e.code, e.message, null) }
                } catch (_: Throwable) {
                    mainHandler.post { result.error(LedgerV2Bridge.ERROR_INTERNAL, "账本服务处理失败", null) }
                }
            }
        }

        val channel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL_NAME)
        methodChannel = channel

        channel.setMethodCallHandler { call, result ->
            when (call.method) {
                "syncDatabasePath" -> {
                    val path = call.argument<String>("dbPath")
                    if (!path.isNullOrBlank()) {
                        AutoCapturePrefs.setDbPath(this, path)
                    }
                    result.success(null)
                }

                "consumePendingSharedImage" -> {
                    val path = pendingSharedImagePath
                    pendingSharedImagePath = null
                    result.success(path)
                }

                "consumePendingQuickPickImage" -> {
                    val pending = pendingQuickPickImage
                    pendingQuickPickImage = false
                    result.success(pending)
                }

                "getStatus" -> {
                    result.success(buildStatusMap())
                }

                "updateSettings" -> {
                    call.argument<Boolean>("enabled")?.let {
                        AutoCapturePrefs.setEnabled(this, it)
                    }
                    call.argument<Boolean>("windowCapture")?.let {
                        AutoCapturePrefs.setWindowCapture(this, it)
                    }
                    call.argument<String>("popupMode")?.let {
                        AutoCapturePrefs.setPopupMode(this, it)
                    }
                    call.argument<Int>("countdownSeconds")?.let {
                        AutoCapturePrefs.setCountdownSeconds(this, it)
                    }
                    result.success(null)
                }

                "openAccessibilitySettings" -> {
                    startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        },
                    )
                    result.success(null)
                }

                "openOverlaySettings" -> {
                    val uri = Uri.parse("package:$packageName")
                    val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, uri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    result.success(null)
                }

                "requestIgnoreBatteryOptimizations" -> {
                    try {
                        val intent = Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName"),
                        ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                        startActivity(intent)
                    } catch (_: Exception) {
                        startActivity(
                            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            },
                        )
                    }
                    result.success(null)
                }

                "showTestOverlay" -> {
                    val platform = call.argument<String>("platform") ?: "alipay"
                    val amountCents = (call.argument<Number>("amountCents")?.toLong()) ?: 1550L
                    val payee = call.argument<String>("payee") ?: "二食堂麻辣烫"
                    val payment = NativeParsedPayment(
                        platformCode = platform,
                        platformLabel = if (platform == "wechat") "微信" else "支付宝",
                        preferredAccountName = if (platform == "wechat") "微信" else "支付宝",
                        typeCode = "expense",
                        amountCents = amountCents,
                        payee = payee,
                    )
                    result.success(PaymentOverlayController.showTestOverlay(this, payment))
                }

                "recognizeImageFile" -> {
                    val path = call.argument<String>("path")
                    if (path.isNullOrBlank()) {
                        result.error("INVALID_ARG", "图片路径不能为空", null)
                        return@setMethodCallHandler
                    }
                    OfflineOcrHelper.recognizeImageFile(
                        filePath = path,
                        onComplete = { text, elapsedMs ->
                            result.success(
                                mapOf(
                                    "text" to text,
                                    "elapsedMs" to elapsedMs.toInt(),
                                ),
                            )
                        },
                        onError = { err ->
                            result.error("OCR_ERROR", err, null)
                        },
                    )
                }

                "getDiagnosticLogs" -> {
                    result.success(AutoCapturePrefs.getLogs())
                }

                "clearDiagnosticLogs" -> {
                    AutoCapturePrefs.clearLogs()
                    result.success(null)
                }

                else -> result.notImplemented()
            }
        }
    }

    private fun buildStatusMap(): Map<String, Any> {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val ignoringBattery = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pm.isIgnoringBatteryOptimizations(packageName)
        } else {
            true
        }
        return mapOf(
            "supported" to true,
            "enabled" to AutoCapturePrefs.isEnabled(this),
            "windowCapture" to AutoCapturePrefs.canCaptureWindow(this),
            "accessibilityEnabled" to PaymentAccessibilityService.isRunning(),
            "overlayPermissionGranted" to PaymentOverlayController.canDrawOverlays(this),
            "ignoringBatteryOptimizations" to ignoringBattery,
            "popupMode" to AutoCapturePrefs.getPopupMode(this),
            "countdownSeconds" to AutoCapturePrefs.getCountdownSeconds(this),
            "androidSdkInt" to Build.VERSION.SDK_INT,
        )
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == ACTION_QUICK_PICK_IMAGE || intent.getBooleanExtra(EXTRA_QUICK_PICK_IMAGE, false)) {
            val channel = methodChannel
            if (channel != null) {
                channel.invokeMethod("onQuickPickImage", null)
            } else {
                pendingQuickPickImage = true
            }
            return
        }
        if (intent.action != Intent.ACTION_SEND) return
        val mime = intent.type ?: return
        if (!mime.startsWith("image/")) return

        val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        if (uri == null) return

        val copiedPath = copyUriToTempCache(uri) ?: return
        val channel = methodChannel
        if (channel != null) {
            channel.invokeMethod("onSharedImage", copiedPath)
        } else {
            val previous = pendingSharedImagePath
            if (previous != null && previous != copiedPath) {
                runCatching { File(previous).delete() }
            }
            pendingSharedImagePath = copiedPath
        }
    }

    private fun copyUriToTempCache(uri: Uri): String? {
        val outFile = File(cacheDir, "shared_capture_${System.currentTimeMillis()}.img")
        return try {
            val stream = contentResolver.openInputStream(uri)
            if (stream == null) {
                outFile.delete()
                return null
            }
            stream.use { input ->
                outFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (outFile.exists() && outFile.length() > 0) {
                outFile.absolutePath
            } else {
                outFile.delete()
                null
            }
        } catch (e: Exception) {
            runCatching { outFile.delete() }
            AutoCapturePrefs.addLog("读取分享截图失败")
            null
        }
    }
}

package app.fileroute.service

import android.app.DownloadManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.FileObserver
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import app.fileroute.data.ChannelMode
import app.fileroute.data.DefaultRuleRepository
import app.fileroute.data.RouteAction
import app.fileroute.data.RuntimeStateStore
import app.fileroute.shizuku.ShizukuPrivateDirBridge
import app.fileroute.util.DownloadDiscoveryEngine
import app.fileroute.util.NotificationHelper
import app.fileroute.worker.DownloadTriggerWorker
import java.io.File
import java.util.concurrent.Executors

/**
 * 实时守护前台服务（Android 17 / API 37 适配 · 免 Root · 可选 Shizuku + 应用隔离目录模拟监听）
 * 1. 同时挂载 Download 及所有微信/QQ 公共子目录 FileObserver + MediaStore ContentObserver 变体（Files/Downloads/Images/Video）
 * 2. 若开启「针对应用隔离目录的模拟监听方案」，动态注册应用数据变化广播接收器捕捉微信/QQ 内部下载事件
 * 3. 若已开启并授权 Shizuku，自动以亮屏 1.5s / 灭屏 10s 的低功耗频率巡检微信/QQ Android/data 私有目录
 * 4. 每次 App 启动/更新后若 guardArmed=true 会自动拉起复活本服务，彻底避免“界面显示运行中但服务已停”假象
 */
class DownloadMonitorService : Service() {

    companion object {
        const val ACTION_RELOAD_WATCHERS = "app.fileroute.action.RELOAD_WATCHERS"
        const val EXTRA_SOURCE_PATH = "extra_source_path"
        const val EXTRA_APP_NAME = "extra_app_name"
        const val EXTRA_SUGGESTED_DIR = "extra_suggested_dir"
        const val POWER_MODE = "EVENT_TRIGGERED_WORKMANAGER"
        const val EVENT_DEBOUNCE_MS = 900L

        var isServiceRunning by mutableStateOf(false)
            private set
        var pollCount by mutableIntStateOf(0)
            private set
        var lastPollTimeText by mutableStateOf("尚未巡检")
            private set

        /**
         * 覆盖安装更新 APK 或被系统回收后台后，若用户已开启守护则自动复活前台监听服务。
         */
        fun ensureStartedIfArmed(context: android.content.Context) {
            RuntimeStateStore.ensureInit(context)
            if (!RuntimeStateStore.guardArmed) return
            if (!DownloadDiscoveryEngine.hasAllFilesAccess()) return
            val needsLive = !RuntimeStateStore.useEventTriggeredMode ||
                RuntimeStateStore.isolatedDirSimEnabled ||
                RuntimeStateStore.wechatAssistProbeEnabled ||
                (RuntimeStateStore.shizukuEnabled && (ShizukuPrivateDirBridge.isReady() || (ShizukuPrivateDirBridge.binderAlive && ShizukuPrivateDirBridge.permissionGranted)))
            if (!needsLive) return
            if (isServiceRunning) return
            val intent = Intent(context.applicationContext, DownloadMonitorService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.applicationContext.startForegroundService(intent)
                } else {
                    context.applicationContext.startService(intent)
                }
            }
        }

        fun reloadIfRunning(context: android.content.Context) {
            if (!RuntimeStateStore.guardArmed) return
            val keepLive = (RuntimeStateStore.shizukuEnabled && ShizukuPrivateDirBridge.isReady()) ||
                RuntimeStateStore.isolatedDirSimEnabled ||
                RuntimeStateStore.wechatAssistProbeEnabled
            if (RuntimeStateStore.useEventTriggeredMode && !keepLive) return
            val intent = Intent(context.applicationContext, DownloadMonitorService::class.java).apply {
                action = ACTION_RELOAD_WATCHERS
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.applicationContext.startForegroundService(intent)
                } else {
                    context.applicationContext.startService(intent)
                }
            }
        }
    }

    private val observers = mutableListOf<FileObserver>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val shizukuPollInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private var mediaObserver: ContentObserver? = null
    private var isolatedMediaObserver: ContentObserver? = null
    private var appDataBroadcastReceiver: BroadcastReceiver? = null
    private var mediaScannerFileReceiver: BroadcastReceiver? = null
    private var pollCycleCounter = 0

    private val debouncedScanTask = Runnable {
        ioExecutor.execute {
            DownloadDiscoveryEngine.scanAndProcessRecent(
                context = applicationContext,
                lookbackMinutes = 5,
                notifyUser = true
            )
        }
    }

    // 自适应实时巡检：防重叠执行 + 自动重连 Shizuku + 亮屏 1.5s 捕获微信私有目录 + 每 4 轮补扫公共目录/MediaStore
    private val shizukuPollTask: Runnable = object : Runnable {
        override fun run() {
            pollCycleCounter++
            pollCount = pollCycleCounter
            lastPollTimeText = DefaultRuleRepository.nowTimeText()

            if (RuntimeStateStore.shizukuEnabled) {
                if (!ShizukuPrivateDirBridge.isReady()) {
                    ShizukuPrivateDirBridge.ensureReady(applicationContext)
                }
                if (ShizukuPrivateDirBridge.isReady() && shizukuPollInFlight.compareAndSet(false, true)) {
                    ioExecutor.execute {
                        try {
                            DownloadDiscoveryEngine.scanShizukuPrivateDirs(
                                context = applicationContext,
                                cutoffMillis = 0L,
                                notifyUser = true,
                                includeAlreadyHandledInPending = false,
                                skipStabilityDebounce = false
                            )
                        } finally {
                            shizukuPollInFlight.set(false)
                        }
                    }
                }
            }

            // 微信专属辅助探测模式：每 2 轮（亮屏约 3 秒）按 MediaStore DATA 字段定向扫近 5 分钟微信文件
            if (RuntimeStateStore.wechatAssistProbeEnabled && pollCycleCounter % 2 == 0 && DownloadDiscoveryEngine.hasAllFilesAccess()) {
                ioExecutor.execute {
                    DownloadDiscoveryEngine.probeWeChatAssistMode(
                        context = applicationContext,
                        windowMinutes = 5,
                        notifyUser = true
                    )
                }
            }

            // 每 4 个周期（亮屏约 6 秒）兜底补扫一次 MediaStore(DATE_ADDED) 与公共微信目录，防止个别 ROM 抑制 FileObserver
            if (pollCycleCounter % 4 == 0 && DownloadDiscoveryEngine.hasAllFilesAccess()) {
                ioExecutor.execute {
                    DownloadDiscoveryEngine.scanAndProcessRecent(
                        context = applicationContext,
                        lookbackMinutes = 3,
                        notifyUser = true
                    )
                }
            }

            val pm = getSystemService(POWER_SERVICE) as? PowerManager
            val interactive = pm?.isInteractive ?: true
            val nextDelay = if (interactive) 1500L else 10000L
            mainHandler.postDelayed(this, nextDelay)
        }
    }

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        RuntimeStateStore.ensureInit(applicationContext)
        NotificationHelper.ensureChannels(applicationContext)
        ShizukuPrivateDirBridge.init(applicationContext)

        val keepAliveNotif = NotificationHelper.buildKeepAliveNotification(applicationContext)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1001, keepAliveNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(1001, keepAliveNotif)
        }

        startDirectoryAndMediaWatchers()
        mainHandler.postDelayed(shizukuPollTask, 1500L)
        RuntimeStateStore.appendLog(
            "前台实时守护已启动（已监听 ${observers.size} 个目录 + MediaStore${if (RuntimeStateStore.shizukuEnabled) " + Shizuku 私有目录通道" else ""}）"
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isServiceRunning = true
        ShizukuPrivateDirBridge.init(applicationContext)
        if (intent?.action == ACTION_RELOAD_WATCHERS) {
            startDirectoryAndMediaWatchers()
            RuntimeStateStore.appendLog("规则校准后已热重载监听目录（当前 ${observers.size} 个目录 + MediaStore）")
        }
        scheduleDebouncedScan()
        return START_STICKY
    }

    private fun scheduleDebouncedScan() {
        mainHandler.removeCallbacks(debouncedScanTask)
        mainHandler.postDelayed(debouncedScanTask, EVENT_DEBOUNCE_MS)
    }

    private fun startDirectoryAndMediaWatchers() {
        observers.forEach { it.stopWatching() }
        observers.clear()
        mediaObserver?.let { runCatching { contentResolver.unregisterContentObserver(it) } }
        mediaObserver = null

        val watchDirs = linkedSetOf<File>()
        val extRoot = Environment.getExternalStorageDirectory()
        // 高优微信 / QQ 公共落盘路径必须优先挂载，绝不被 .take(20) 挤掉！
        listOf(
            "Download/WeiXin",
            "Download/微信",
            "Download/WeChat",
            "Download/QQ",
            "Documents/WeiXin",
            "Documents/QQ",
            "Pictures/WeiXin",
            "Pictures/QQ",
            "Movies/WeiXin",
            "Movies/QQ",
            "DCIM/WeiXin",
            "tencent/MicroMsg/Download",
            "tencent/MicroMsg/download",
            "Tencent/MicroMsg/Download",
            "tencent/QQfile_recv",
            "Tencent/QQfile_recv"
        ).forEach { rel ->
            watchDirs.add(File(extRoot, rel))
        }
        listOf("Download", "Downloads", "Documents").forEach { topName ->
            val root = File(extRoot, topName)
            if (root.exists() && root.isDirectory) {
                watchDirs.add(root)
                root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.take(20)?.forEach {
                    watchDirs.add(it)
                }
            }
        }

        RuntimeStateStore.rules
            .filter { it.enabled && it.channel == ChannelMode.PUBLIC_OBSERVER && it.action != RouteAction.IGNORE }
            .forEach { rule ->
                rule.sourcePaths.forEach { watchDirs.add(File(it)) }
            }

        val mask = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.CREATE
        for (dir in watchDirs) {
            if (!dir.exists() || !dir.isDirectory || !dir.canRead()) continue
            val observer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                object : FileObserver(dir, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        if (!path.isNullOrBlank() && !path.startsWith(".")) {
                            scheduleDebouncedScan()
                        }
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                object : FileObserver(dir.absolutePath, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        if (!path.isNullOrBlank() && !path.startsWith(".")) {
                            scheduleDebouncedScan()
                        }
                    }
                }
            }
            observer.startWatching()
            observers.add(observer)
        }

        // 双保险：实时监听系统 MediaStore 变动，彻底解决不同手机路径差异问题
        val co = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                scheduleDebouncedScan()
            }
        }
        mediaObserver = co
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            contentResolver.registerContentObserver(MediaStore.Downloads.EXTERNAL_CONTENT_URI, true, co)
        }
        contentResolver.registerContentObserver(MediaStore.Files.getContentUri("external"), true, co)

        // 针对应用隔离目录的模拟监听方案：MediaStore ContentObserver 变体 + 应用数据变化广播
        unregisterIsolatedSimListeners()
        if (RuntimeStateStore.isolatedDirSimEnabled) {
            registerIsolatedSimListeners()
        }
    }

    private fun registerIsolatedSimListeners() {
        // 1. MediaStore ContentObserver 变体：区分 API 30+ INSERT/UPDATE flags，定向检查单条 URI 的微信/QQ 归属
        val variantObserver = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                dispatchIsolatedSignal(uri, "MediaStore变体")
            }

            override fun onChange(selfChange: Boolean, uri: Uri?, flags: Int) {
                dispatchIsolatedSignal(uri, "MediaStore变体(flags=$flags)")
            }
        }
        isolatedMediaObserver = variantObserver
        runCatching {
            contentResolver.registerContentObserver(MediaStore.Files.getContentUri("external"), true, variantObserver)
            contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, variantObserver)
            contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, variantObserver)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                contentResolver.registerContentObserver(MediaStore.Downloads.EXTERNAL_CONTENT_URI, true, variantObserver)
            }
        }

        // 2. 应用特有数据变化广播接收器（下载完成、新媒体写入、微信/QQ 下载广播）
        val broadcastReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val actionName = intent?.action ?: "unknown"
                dispatchIsolatedSignal(intent?.data, "应用广播:$actionName")
            }
        }
        appDataBroadcastReceiver = broadcastReceiver
        val appFilter = IntentFilter().apply {
            addAction(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
            addAction("android.hardware.action.NEW_PICTURE")
            addAction("android.hardware.action.NEW_VIDEO")
            addAction("com.tencent.mm.plugin.downloader.action.DOWNLOAD_COMPLETE")
            addAction("com.tencent.mm.action.BIZSHORTCUT")
            addAction("com.tencent.mobileqq.action.FILE_DOWNLOAD_COMPLETE")
        }
        runCatching {
            ContextCompat.registerReceiver(
                this,
                broadcastReceiver,
                appFilter,
                ContextCompat.RECEIVER_EXPORTED
            )
        }

        // 3. 单独为 file:// 协议注册 ACTION_MEDIA_SCANNER_SCAN_FILE（微信/QQ 导出或保存文件常发此广播）
        val scannerReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                dispatchIsolatedSignal(intent?.data, "媒体扫描广播")
            }
        }
        mediaScannerFileReceiver = scannerReceiver
        val scannerFilter = IntentFilter(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE).apply {
            addDataScheme("file")
        }
        runCatching {
            ContextCompat.registerReceiver(
                this,
                scannerReceiver,
                scannerFilter,
                ContextCompat.RECEIVER_EXPORTED
            )
        }
        RuntimeStateStore.appendLog("已挂载应用隔离目录模拟监听（MediaStore 变体 + 应用数据变化广播）")
    }

    private fun unregisterIsolatedSimListeners() {
        isolatedMediaObserver?.let { runCatching { contentResolver.unregisterContentObserver(it) } }
        isolatedMediaObserver = null
        appDataBroadcastReceiver?.let { runCatching { unregisterReceiver(it) } }
        appDataBroadcastReceiver = null
        mediaScannerFileReceiver?.let { runCatching { unregisterReceiver(it) } }
        mediaScannerFileReceiver = null
    }

    private fun dispatchIsolatedSignal(uri: Uri?, source: String) {
        if (!RuntimeStateStore.isolatedDirSimEnabled) return
        ioExecutor.execute {
            DownloadDiscoveryEngine.inspectChangedMediaUri(applicationContext, uri, source)
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        RuntimeStateStore.appendLog("达到系统前台服务时长上限，已自动切换为 MediaStore 触发式唤醒")
        DownloadTriggerWorker.scheduleNextTrigger(applicationContext)
        stopSelf(startId)
    }

    override fun onDestroy() {
        isServiceRunning = false
        mainHandler.removeCallbacks(debouncedScanTask)
        mainHandler.removeCallbacks(shizukuPollTask)
        observers.forEach { it.stopWatching() }
        observers.clear()
        mediaObserver?.let { contentResolver.unregisterContentObserver(it) }
        unregisterIsolatedSimListeners()
        ioExecutor.shutdownNow()
        RuntimeStateStore.appendLog("前台实时守护已停止")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

package app.fileroute.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.fileroute.data.RuntimeStateStore
import app.fileroute.service.DownloadMonitorService
import app.fileroute.util.DownloadDiscoveryEngine
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.FilterInputStream
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.Executors

data class ShizukuFileEntry(
    val path: String,
    val name: String,
    val size: Long,
    val lastModified: Long,
    val ctime: Long = lastModified,
    val fromLiveEvent: Boolean = false
)

data class ShizukuDirDiag(
    val dirPath: String,
    val fileCount: Int,
    val latestFileName: String,
    val latestModified: Long,
    val exists: Boolean = true,
    val readable: Boolean = true,
    val probeMethod: String = "java_io"
)

object ShizukuPrivateDirBridge {

    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    private const val REQ_CODE_SHIZUKU = 41007

    private val IGNORED_SHELL_EXTS = setOf(
        "tmp", "crdownload", "part", "download", "pending", "bak", "nomedia",
        "log", "xlog", "db", "db-wal", "db-shm", "dat", "cfg", "bin", "so",
        "dex", "odex", "vdex", "art", "ini", "lock", "crypt", "msg", "thumb",
        "amr", "silk", "slk", "aud", "idx", "index", "pb", "mmkv", "crc", "temp"
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private var appContext: Context? = null
    private var listenersRegistered = false
    private var initialMonitorBootstrapped = false

    @Volatile
    private var remoteService: IPrivateDirService? = null
    private var userServiceArgs: Shizuku.UserServiceArgs? = null

    var isInstalled by mutableStateOf(false)
        private set
    var binderAlive by mutableStateOf(false)
        private set
    var permissionGranted by mutableStateOf(false)
        private set
    var serviceBound by mutableStateOf(false)
        private set
    var shellFallbackReady by mutableStateOf(false)
        private set
    var shizukuUid by mutableIntStateOf(-1)
        private set
    var watcherCount by mutableIntStateOf(0)
        private set
    var statusText by mutableStateOf("未检测 Shizuku")
        private set
    var lastScanDiagnostic by mutableStateOf("尚未执行扫描")
        private set

    /**
     * 双引擎就绪判定：
     * 只要 Shizuku 存活且已授权，无论 UserService 是否绑定成功，Remote Shell 兜底通道均可立即接管微信私有目录扫描与移动！
     */
    fun isReady(): Boolean = binderAlive && permissionGranted && (remoteService != null || shellFallbackReady)

    fun engineSummary(): String = when {
        !binderAlive -> "Shizuku 未运行"
        !permissionGranted -> "等待 Shizuku 授权"
        remoteService != null -> "UserService 主引擎（UID=${if (shizukuUid >= 0) shizukuUid else 2000} · ${watcherCount} 个 inotify 实时监听）"
        shellFallbackReady -> "Remote Shell 兼容引擎（UID=${if (shizukuUid >= 0) shizukuUid else 2000} · 已绕过 HyperOS UserService 限制）"
        else -> "正在初始化 Shizuku 通道..."
    }

    fun defaultPrivateChatDirs(): List<String> {
        val extRoot = Environment.getExternalStorageDirectory().absolutePath
        return listOf(
            "$extRoot/Android/data/com.tencent.mm/MicroMsg",
            "$extRoot/Android/data/com.tencent.mm/MicroMsg/Download",
            "$extRoot/Android/data/com.tencent.mobileqq/Tencent/QQfile_recv",
            "$extRoot/Android/data/com.tencent.tim/Tencent/TIMfile_recv",
            "$extRoot/Android/data/com.alibaba.android.rimet/files/Download",
            "$extRoot/Android/data/com.ss.android.lark/files/Download"
        )
    }

    private fun startShizukuRemoteProcess(command: Array<String>): Process? {
        return runCatching {
            val clazz = Class.forName("rikka.shizuku.Shizuku")
            val method = clazz.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            method.invoke(null, command, null, null) as? Process
        }.getOrNull()
    }

    private fun runShizukuShell(script: String): String {
        if (!binderAlive || !permissionGranted) return ""
        return runCatching {
            val proc = startShizukuRemoteProcess(arrayOf("sh", "-c", script)) ?: return ""
            val output = proc.inputStream.bufferedReader().use { it.readText() }
            runCatching { proc.waitFor() }
            runCatching { proc.destroy() }
            output
        }.getOrDefault("")
    }

    private fun probeShellFallbackAsync(context: Context) {
        bgExecutor.execute {
            if (!binderAlive || !permissionGranted) return@execute
            val uidStr = runShizukuShell("id -u").trim()
            val parsedUid = uidStr.toIntOrNull() ?: runCatching { Shizuku.getUid() }.getOrDefault(-1)
            val shellOk = parsedUid == 0 || parsedUid == 2000
            mainHandler.post {
                if (parsedUid >= 0) shizukuUid = parsedUid
                shellFallbackReady = shellOk
                updateStatusBanner()
            }
            if (shellOk) {
                bootstrapMonitorAndBaseline(context, viaShellFallback = remoteService == null)
            }
        }
    }

    private fun updateStatusBanner() {
        statusText = when {
            !isInstalled -> "未安装 Shizuku（当前自动运行零 Shizuku 公共目录模式）"
            !binderAlive -> "已安装 Shizuku，但服务未启动（请先在 Shizuku 中开启无线调试）"
            !permissionGranted -> "Shizuku 运行中 · 点击「授权 Shizuku」即可开启微信聊天直采"
            remoteService != null -> "Shizuku 已就绪（UserService + inotify 实时监听 · UID ${if (shizukuUid >= 0) shizukuUid else 2000}）"
            shellFallbackReady -> "Shizuku 已就绪（Remote Shell 兼容通道 · UID ${if (shizukuUid >= 0) shizukuUid else 2000}）"
            else -> "Shizuku 已授权 · 正在连接微信私有目录通道..."
        }
    }

    private fun bootstrapMonitorAndBaseline(context: Context, viaShellFallback: Boolean) {
        if (initialMonitorBootstrapped) return
        initialMonitorBootstrapped = true
        val baselineCount = DownloadDiscoveryEngine.seedShizukuBaseline(context)
        RuntimeStateStore.appendLog(
            "Shizuku ${if (viaShellFallback) "Remote Shell 兼容通道" else "UserService 通道"}已就绪（UID=${if (shizukuUid >= 0) shizukuUid else 2000}，已索引 $baselineCount 个既有文件），此后任何新点击下载将秒级触发弹窗"
        )
        // 同步扫描最近下载（包含近 3 分钟内刚下载的文件），列入首页待归位队列
        DownloadDiscoveryEngine.scanShizukuPrivateDirs(
            context = context,
            cutoffMillis = System.currentTimeMillis() - 7L * 24 * 60 * 60_000L,
            notifyUser = false,
            includeAlreadyHandledInPending = true,
            skipStabilityDebounce = true
        )
        if (DownloadDiscoveryEngine.hasAllFilesAccess()) {
            RuntimeStateStore.updateSettings(context, armed = true)
            runCatching {
                val svcIntent = Intent(context, DownloadMonitorService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(svcIntent)
                } else {
                    context.startService(svcIntent)
                }
            }
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        appContext?.let { ctx ->
            refreshState(ctx)
            if (RuntimeStateStore.shizukuEnabled && permissionGranted) {
                bindService(ctx)
                probeShellFallbackAsync(ctx)
            }
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        remoteService = null
        initialMonitorBootstrapped = false
        mainHandler.post {
            binderAlive = false
            serviceBound = false
            shellFallbackReady = false
            watcherCount = 0
            updateStatusBanner()
        }
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQ_CODE_SHIZUKU) {
            val granted = grantResult == PackageManager.PERMISSION_GRANTED
            mainHandler.post {
                permissionGranted = granted
                if (!granted) {
                    statusText = "您拒绝了 Shizuku 授权"
                } else {
                    updateStatusBanner()
                }
            }
            if (granted) {
                appContext?.let { ctx ->
                    RuntimeStateStore.updateSettings(ctx, shizuku = true)
                    bindService(ctx)
                    probeShellFallbackAsync(ctx)
                    RuntimeStateStore.appendLog("Shizuku 授权成功，正在初始化微信 MicroMsg/attachment 双引擎通道")
                }
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service != null && service.pingBinder()) {
                val svc = IPrivateDirService.Stub.asInterface(service)
                remoteService = svc
                bgExecutor.execute {
                    val info = runCatching { JSONObject(svc.runtimeInfoJson) }.getOrNull()
                    val uid = info?.optInt("uid", 2000) ?: 2000
                    val wc = info?.optInt("watcherCount", 0) ?: 0
                    mainHandler.post {
                        serviceBound = true
                        shizukuUid = uid
                        watcherCount = wc
                        updateStatusBanner()
                    }
                    appContext?.let { ctx ->
                        bootstrapMonitorAndBaseline(ctx, viaShellFallback = false)
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            remoteService = null
            mainHandler.post {
                serviceBound = false
                watcherCount = 0
                updateStatusBanner()
            }
        }
    }

    @Synchronized
    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (!listenersRegistered) {
            runCatching {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
                listenersRegistered = true
            }
        }
        refreshState(app)
        if (RuntimeStateStore.shizukuEnabled && binderAlive && permissionGranted) {
            if (remoteService == null) bindService(app)
            if (!shellFallbackReady) probeShellFallbackAsync(app)
        }
    }

    fun ensureReady(context: Context) {
        val app = context.applicationContext
        if (!binderAlive || !permissionGranted) {
            refreshState(app)
        }
        if (RuntimeStateStore.shizukuEnabled && binderAlive && permissionGranted) {
            if (remoteService == null) bindService(app)
            if (!shellFallbackReady) probeShellFallbackAsync(app)
        }
    }

    fun refreshState(context: Context) {
        val app = context.applicationContext
        val installed = runCatching {
            app.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
            true
        }.getOrDefault(false)
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val granted = if (alive && !runCatching { Shizuku.isPreV11() }.getOrDefault(true)) {
            runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }
                .getOrDefault(false)
        } else {
            false
        }
        if (alive && granted && !RuntimeStateStore.shizukuEnabled) {
            RuntimeStateStore.updateSettings(app, shizuku = true)
        }
        val uid = if (alive) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1
        val bound = alive && granted && remoteService != null
        mainHandler.post {
            isInstalled = installed
            binderAlive = alive
            permissionGranted = granted
            serviceBound = bound
            if (uid >= 0) shizukuUid = uid
            if (!alive || !granted) {
                shellFallbackReady = false
            }
            updateStatusBanner()
        }
        if (RuntimeStateStore.shizukuEnabled && alive && granted) {
            if (remoteService == null) bindService(app)
            if (!shellFallbackReady) probeShellFallbackAsync(app)
        }
    }

    fun requestPermission(context: Context): Boolean {
        init(context)
        if (!binderAlive) return false
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(true)) return false
        if (runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)) {
            permissionGranted = true
            RuntimeStateStore.updateSettings(context, shizuku = true)
            bindService(context)
            probeShellFallbackAsync(context)
            return true
        }
        return runCatching {
            Shizuku.requestPermission(REQ_CODE_SHIZUKU)
            true
        }.getOrDefault(false)
    }

    fun bindService(context: Context) {
        val app = context.applicationContext
        if (!binderAlive || !permissionGranted) return
        if (remoteService != null) return
        runCatching {
            val isDebuggable = (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            val verCode = runCatching {
                val pi = app.packageManager.getPackageInfo(app.packageName, 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode.toInt() else @Suppress("DEPRECATION") pi.versionCode
            }.getOrDefault(10)
            val args = userServiceArgs ?: Shizuku.UserServiceArgs(
                ComponentName(app.packageName, PrivateDirUserService::class.java.name)
            )
                .daemon(false)
                .tag("fileroute_private_dir_v2")
                .processNameSuffix("shizuku_fs")
                .debuggable(isDebuggable)
                .version(verCode)
                .also { userServiceArgs = it }
            Shizuku.bindUserService(args, serviceConnection)
        }.onFailure { err ->
            RuntimeStateStore.appendLog("UserService 绑定受限（将自动使用 Remote Shell 通道）：${err.message ?: "请检查 Shizuku"}")
        }
    }

    fun unbindService() {
        val args = userServiceArgs
        if (args != null) {
            runCatching {
                Shizuku.unbindUserService(args, serviceConnection, true)
            }
        }
        remoteService = null
        initialMonitorBootstrapped = false
        mainHandler.post {
            serviceBound = false
            watcherCount = 0
            updateStatusBanner()
        }
    }

    fun openShizukuApp(context: Context) {
        val launch = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PKG)
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(launch) }
        } else {
            val webIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://shizuku.rikka.app/zh-hans/download/")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(webIntent) }
        }
    }

    private fun buildWeChatShellDiscoverScript(): String {
        val s = '$'
        return listOf(
            "for U in /storage/emulated/0 /storage/emulated/999; do",
            "  for MM in \"${s}U/Android/data/com.tencent.mm/MicroMsg\" \"${s}U/Android/data/com.tencent.mm/files/MicroMsg\"; do",
            "    if [ -d \"${s}MM\" ]; then",
            "      for SUB in Download download WeiXin attachment attachment2; do",
            "        [ -d \"${s}MM/${s}SUB\" ] && echo \"${s}MM/${s}SUB\"",
            "      done",
            "      for ACC in \"${s}MM\"/*; do",
            "        [ -d \"${s}ACC\" ] || continue",
            "        BASE=\"${s}{ACC##*/}\"",
            "        case \"${s}BASE\" in",
            "          Download|download|WeiXin|attachment|attachment2|image|image2|avatar|voice|voice2|video|sfs|sns|emoji|xlog|crash|fts|tmp|temp|finder|live|wallet|game|miniprogram) continue ;;",
            "        esac",
            "        for SUB in attachment attachment2 Download download openapi openim record favorite file files c2c chatfile; do",
            "          [ -d \"${s}ACC/${s}SUB\" ] && echo \"${s}ACC/${s}SUB\"",
            "        done",
            "      done",
            "    fi",
            "  done",
            "  for EXTRA in \"${s}U/Android/data/com.tencent.mm/files/Download\" \"${s}U/Android/data/com.tencent.mm/files/download\" \"${s}U/Android/data/com.tencent.mm/files/attachment\" \"${s}U/Android/data/com.tencent.mm/files/WeiXin\" \"${s}U/Android/data/com.tencent.mm/files/xfile\" \"${s}U/Android/data/com.tencent.mm/files/public\" \"${s}U/Download/WeiXin\" \"${s}U/Download/微信\" \"${s}U/Download/WeChat\" \"${s}U/Documents/WeiXin\" \"${s}U/Pictures/WeiXin\" \"${s}U/Movies/WeiXin\" \"${s}U/tencent/MicroMsg/Download\" \"${s}U/tencent/MicroMsg/download\" \"${s}U/Tencent/MicroMsg/Download\" \"${s}U/Android/data/com.tencent.mobileqq/Tencent/QQfile_recv\" \"${s}U/Android/data/com.tencent.mobileqq/files/QQfile_recv\" \"${s}U/tencent/QQfile_recv\" \"${s}U/Android/data/com.tencent.tim/Tencent/TIMfile_recv\" \"${s}U/Android/data/com.alibaba.android.rimet/files/Download\" \"${s}U/Android/data/com.ss.android.lark/files/Download\"; do",
            "    [ -d \"${s}EXTRA\" ] && echo \"${s}EXTRA\"",
            "  done",
            "done"
        ).joinToString("\n")
    }

    private fun scanViaShizukuShell(sinceEpochMs: Long): List<ShizukuFileEntry> {
        if (!binderAlive || !permissionGranted) return emptyList()
        val s = '$'
        val discoverScript = buildWeChatShellDiscoverScript()
        val fullScript = listOf(
            "DIRS=${s}(",
            discoverScript,
            ")",
            "echo \"${s}DIRS\" | while IFS= read -r D; do",
            "  [ -n \"${s}D\" ] && [ -d \"${s}D\" ] || continue",
            "  OUT=${s}(find \"${s}D\" -maxdepth 4 -type f -exec stat -c '%Z|%Y|%s|%n' {} + 2>/dev/null)",
            "  if [ -n \"${s}OUT\" ]; then",
            "    echo \"${s}OUT\"",
            "  else",
            "    find \"${s}D\" -maxdepth 4 -type f -exec stat -c '%Y|%Y|%s|%n' {} ';' 2>/dev/null",
            "  fi",
            "done",
            // 宽域微信真实文档扩展名雷达：覆盖未知新版微信子目录中的常见办公文档/压缩包/APK
            "for R in /storage/emulated/0/Android/data/com.tencent.mm/MicroMsg /storage/emulated/999/Android/data/com.tencent.mm/MicroMsg; do",
            "  [ -d \"${s}R\" ] || continue",
            "  find \"${s}R\" -maxdepth 4 -type f '(' -iname '*.pdf' -o -iname '*.doc' -o -iname '*.docx' -o -iname '*.xls' -o -iname '*.xlsx' -o -iname '*.ppt' -o -iname '*.pptx' -o -iname '*.wps' -o -iname '*.zip' -o -iname '*.rar' -o -iname '*.7z' -o -iname '*.txt' -o -iname '*.csv' -o -iname '*.ofd' -o -iname '*.apk' -o -iname '*.apk.1' -o -iname '*.epub' -o -iname '*.mp3' -o -iname '*.mp4' ')' -exec stat -c '%Z|%Y|%s|%n' {} + 2>/dev/null",
            "done"
        ).joinToString("\n")
        val raw = runShizukuShell(fullScript)
        if (raw.isBlank()) return emptyList()
        val seen = hashSetOf<String>()
        val results = ArrayList<ShizukuFileEntry>()
        for (line in raw.lineSequence()) {
            val parts = line.split('|', limit = 4)
            if (parts.size < 4) continue
            val ctimeSec = parts[0].trim().toLongOrNull() ?: 0L
            val mtimeSec = parts[1].trim().toLongOrNull() ?: 0L
            val size = parts[2].trim().toLongOrNull() ?: 0L
            val absPath = parts[3].trim()
            if (size <= 0L || absPath.isBlank()) continue
            val name = absPath.substringAfterLast('/')
            if (name.startsWith(".")) continue
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (ext.isEmpty() || ext in IGNORED_SHELL_EXTS) continue
            val ctimeMs = ctimeSec * 1000L
            val mtimeMs = mtimeSec * 1000L
            val effectiveMs = maxOf(ctimeMs, mtimeMs)
            if (sinceEpochMs > 0L && effectiveMs < sinceEpochMs) continue
            if (seen.add(absPath)) {
                results.add(
                    ShizukuFileEntry(
                        path = absPath,
                        name = name,
                        size = size,
                        lastModified = effectiveMs,
                        ctime = ctimeMs,
                        fromLiveEvent = false
                    )
                )
            }
        }
        return results.sortedByDescending { it.lastModified }.take(800)
    }

    fun scanPrivateChatDirs(context: Context, sinceEpochMs: Long): List<ShizukuFileEntry> {
        if (!RuntimeStateStore.shizukuEnabled) return emptyList()
        val targetDirs = linkedSetOf<String>()
        targetDirs.addAll(defaultPrivateChatDirs())
        RuntimeStateStore.rules
            .filter { it.enabled }
            .forEach { rule ->
                rule.sourcePaths
                    .filter { it.contains("/Android/data/", ignoreCase = true) || it.contains("MicroMsg", ignoreCase = true) }
                    .forEach { targetDirs.add(it.trimEnd('/')) }
            }

        val svc = remoteService
        if (svc != null) {
            val userSvcRes = runCatching {
                val jsonStr = svc.listRecentFilesJson(targetDirs.toTypedArray(), sinceEpochMs)
                val info = runCatching { JSONObject(svc.runtimeInfoJson) }.getOrNull()
                if (info != null) {
                    val wc = info.optInt("watcherCount", watcherCount)
                    if (wc != watcherCount) mainHandler.post { watcherCount = wc }
                }
                val arr = JSONArray(jsonStr)
                val list = ArrayList<ShizukuFileEntry>(arr.length())
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val lm = obj.optLong("lastModified", 0L)
                    list.add(
                        ShizukuFileEntry(
                            path = obj.optString("path"),
                            name = obj.optString("name"),
                            size = obj.optLong("size", 0L),
                            lastModified = lm,
                            ctime = obj.optLong("ctime", lm),
                            fromLiveEvent = obj.optBoolean("liveEvent", false)
                        )
                    )
                }
                list
            }.onFailure { err ->
                RuntimeStateStore.appendLog("UserService 扫描异常，自动切换 Remote Shell 兜底：${err.message ?: "连接中断"}")
            }.getOrNull()

            if (!userSvcRes.isNullOrEmpty()) {
                val newest = userSvcRes.firstOrNull()?.name ?: "无"
                mainHandler.post {
                    lastScanDiagnostic = "UserService 命中 ${userSvcRes.size} 个文件（最新：$newest）"
                }
                return userSvcRes
            }
        }

        // 若 UserService 未连接或返回空（例如 Android 14–16 FUSE 限制 Java File.listFiles），强制走 Remote Shell 兜底！
        val shellRes = scanViaShizukuShell(sinceEpochMs)
        val diagText = if (shellRes.isNotEmpty()) {
            "Remote Shell 命中 ${shellRes.size} 个文件（最新：${shellRes.first().name}）"
        } else if (!binderAlive || !permissionGranted) {
            "Shizuku 未运行或未授权"
        } else {
            "Shizuku 扫描返回 0 个文件（系统可能隔离了 Android/data 或微信尚未将文件落盘到外部存储）"
        }
        mainHandler.post { lastScanDiagnostic = diagText }
        return shellRes
    }

    fun diagnoseWeChatDirs(): List<ShizukuDirDiag> {
        val svc = remoteService
        if (svc != null) {
            val fromSvc = runCatching {
                val jsonStr = svc.diagnoseWeChatDirsJson(defaultPrivateChatDirs().toTypedArray())
                val arr = JSONArray(jsonStr)
                val list = ArrayList<ShizukuDirDiag>(arr.length())
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    list.add(
                        ShizukuDirDiag(
                            dirPath = obj.optString("dirPath"),
                            fileCount = obj.optInt("fileCount", 0),
                            latestFileName = obj.optString("latestFileName", ""),
                            latestModified = obj.optLong("latestModified", 0L),
                            exists = obj.optBoolean("exists", true),
                            readable = obj.optBoolean("readable", true),
                            probeMethod = obj.optString("probeMethod", "java_io")
                        )
                    )
                }
                list.sortedByDescending { it.latestModified }
            }.getOrNull()
            if (!fromSvc.isNullOrEmpty()) return fromSvc
        }

        // Shell 兜底诊断：同样精确汇报每个真实探测到的微信/QQ 目录及最新文件
        if (!binderAlive || !permissionGranted) return emptyList()
        val discoverScript = buildWeChatShellDiscoverScript()
        val dirs = runShizukuShell(discoverScript)
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        if (dirs.isEmpty()) {
            val probeMm = runShizukuShell("ls -ld /storage/emulated/0/Android/data/com.tencent.mm/MicroMsg 2>&1").trim()
            return listOf(
                ShizukuDirDiag(
                    dirPath = "/storage/emulated/0/Android/data/com.tencent.mm/MicroMsg",
                    fileCount = 0,
                    latestFileName = probeMm.take(80),
                    latestModified = 0L,
                    exists = probeMm.startsWith("d"),
                    readable = false,
                    probeMethod = "shell_probe"
                )
            )
        }
        val allEntries = scanViaShizukuShell(0L)
        return dirs.map { d ->
            val prefix = d.trimEnd('/') + "/"
            val matched = allEntries.filter { it.path.startsWith(prefix) }
            val newest = matched.maxByOrNull { it.lastModified }
            ShizukuDirDiag(
                dirPath = d,
                fileCount = matched.size,
                latestFileName = newest?.name ?: "",
                latestModified = newest?.lastModified ?: 0L,
                exists = true,
                readable = true,
                probeMethod = "shizuku_shell"
            )
        }.sortedByDescending { it.latestModified }
    }

    fun openReadFd(sourcePath: String): ParcelFileDescriptor? {
        val svc = remoteService ?: return null
        return runCatching { svc.openReadFd(sourcePath) }.getOrNull()
    }

    /**
     * 统一读取流：优先通过 UserService ParcelFileDescriptor 零拷贝读取；
     * 若 UserService 未连接（例如 HyperOS 受限），自动通过 Shizuku Remote Shell cat 流式读取字节给主 App 写入 Documents！
     */
    fun openReadStream(sourcePath: String): Pair<InputStream, Long>? {
        val pfd = openReadFd(sourcePath)
        if (pfd != null) {
            val statSize = runCatching { pfd.statSize }.getOrDefault(-1L)
            return ParcelFileDescriptor.AutoCloseInputStream(pfd) to statSize
        }
        if (!binderAlive || !permissionGranted) return null
        val proc = startShizukuRemoteProcess(arrayOf("cat", sourcePath)) ?: return null
        val wrapped = object : FilterInputStream(proc.inputStream) {
            override fun close() {
                runCatching { super.close() }
                runCatching { proc.waitFor() }
                runCatching { proc.destroy() }
            }
        }
        return wrapped to -1L
    }

    fun deleteFile(filePath: String): Boolean {
        val svc = remoteService
        if (svc != null) {
            val ok = runCatching { svc.deleteFile(filePath) }.getOrDefault(false)
            if (ok) return true
        }
        if (!binderAlive || !permissionGranted) return false
        return runCatching {
            val proc = startShizukuRemoteProcess(arrayOf("rm", "-f", "--", filePath)) ?: return false
            val code = proc.waitFor()
            proc.destroy()
            code == 0
        }.getOrDefault(false)
    }

    fun transferFile(sourcePath: String, targetPath: String, copyOnly: Boolean): Boolean {
        val svc = remoteService ?: return false
        return runCatching {
            svc.transferFile(sourcePath, targetPath, copyOnly)
        }.getOrDefault(false)
    }

    fun computeSha256(sourcePath: String): String? {
        val svc = remoteService ?: return null
        return runCatching {
            svc.computeFileSha256(sourcePath)
        }.getOrNull()
    }
}

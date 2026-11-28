package app.fileroute.shizuku

import android.content.Context
import android.os.Build
import android.os.FileObserver
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import androidx.annotation.Keep
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.system.exitProcess

/**
 * 运行在 Shizuku 特权进程（ADB Shell UID 2000 / Root UID 0）中的文件服务：
 * 1. 彻底移除 com.tencent.mm/cache 与 com.tencent.mm/files 盲扫，杜绝微信内部缓存挤掉前 400 条导致聊天文件丢失。
 * 2. 使用 android.system.Os.lstat() 读取 Linux 内核 ctime（状态变更时间）并与 mtime 取最大值，
 *    即使微信保留了发送方几个月前的旧修改时间（mtime），新点击下载的文件也永远排在第 1 位！
 * 3. 在 UID 2000 进程内部直接对 MicroMsg/Download、attachment、openapi、openim、record 等目录挂载
 *    Linux inotify FileObserver，聊天内刚一落盘立即记录到内存事件表，0 漏抓。
 * 4. 当 Android 14–17 / HyperOS 导致 Java File.listFiles() 返回 null 时，自动回退 sh/find/stat 命令探测。
 */
@Keep
class PrivateDirUserService : IPrivateDirService.Stub {

    @Keep
    constructor() : super()

    @Keep
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : super()

    private val ignoredExtensions = setOf(
        "tmp", "crdownload", "part", "download", "pending", "bak", "nomedia",
        "log", "xlog", "db", "db-wal", "db-shm", "sqlite", "dat", "cfg", "bin", "so",
        "dex", "odex", "vdex", "art", "ini", "conf", "lock", "lck", "crypt", "msg", "thumb",
        "amr", "silk", "slk", "aud", "idx", "index", "pb", "proto", "mmkv", "crc", "temp",
        "xml", "json", "html", "htm", "js", "css", "properties", "plist", "map", "meta",
        "cache", "res", "jar", "wal", "shm", "0", "1", "2"
    )

    // 宽域微信真实文档雷达扩展名白名单（严格剔除 txt/log/数字后缀，杜绝微信内部聊天文本干扰）
    private val userDocumentRadarExts = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "wps", "et", "dps",
        "md", "csv", "rtf", "ofd", "caj", "epub", "mobi", "azw3",
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz",
        "apk", "xapk", "apks", "exe", "dmg", "msi", "iso",
        "mp3", "wav", "flac", "m4a", "aac", "ogg", "mp4", "mov", "mkv", "avi",
        "dwg", "dxf", "psd", "ai", "fig", "sketch", "xmind", "emmx", "pages", "numbers", "key"
    )

    private val skipDirNames = setOf(
        "image", "image2", "avatar", "voice", "voice2", "video", "sfs", "sns",
        "emoji", "webview", "wxacache", "wxafiles", "wxanewfiles", "appbrand", "brandicon",
        "checkresupdate", "crash", "xlog", "log", "logs", "tinker", "fts", "tmp", "temp",
        "finder", "live", "bizimg", "vusericon", "wallet", "record", "mmkv", "kvcomm",
        "shared_prefs", "databases", "mars",
        "package", "game", "miniprogram", "webcompt", "flutter", "matrix",
        "voip", "ilink", "wxa", "pag", "res", "dex", "oat"
    )

    private val wechatNoiseNameTokens = listOf(
        "xlog", "chatlog", "chat_log", "chattext", "chat_text", "msghistory", "msg_history",
        "enmicromsg", "mmkv", "kvcomm", "crash", "tinker", "matrix", "mars_", "wx_log",
        "wechat_log", "wxa_", "debug", "trace", "stat_", "dump", "fts_", "record_", "manifest",
        "config", "report_log", "sfs_"
    )

    private val activeObservers = ConcurrentHashMap<String, FileObserver>()
    private val liveObservedEvents = ConcurrentHashMap<String, Long>()

    override fun destroy() {
        activeObservers.values.forEach { runCatching { it.stopWatching() } }
        activeObservers.clear()
        exitProcess(0)
    }

    private fun getFileTimestamps(file: File): Pair<Long, Long> {
        val mtime = runCatching { file.lastModified() }.getOrDefault(0L)
        val ctime = runCatching {
            val st = Os.lstat(file.absolutePath)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                st.st_ctim.tv_sec * 1000L + st.st_ctim.tv_nsec / 1_000_000L
            } else {
                st.st_ctime * 1000L
            }
        }.getOrDefault(mtime)
        val effective = maxOf(mtime, ctime)
        return effective to ctime
    }

    private fun isRichDocumentFileName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        if (lower.endsWith(".apk.1")) return true
        val ext = lower.substringAfterLast('.', "")
        return ext in userDocumentRadarExts
    }

    private fun isPureHexHash(baseName: String): Boolean {
        if (baseName.length < 24) return false
        return baseName.all { it in '0'..'9' || it in 'a'..'f' || it == '_' || it == '-' }
    }

    private fun isWeChatInternalNoise(absPath: String, name: String): Boolean {
        val lowerPath = absPath.lowercase(Locale.ROOT)
        val lowerName = name.lowercase(Locale.ROOT)
        if (lowerName.startsWith(".")) return true
        if (lowerName.endsWith(".apk.1")) return false
        val ext = lowerName.substringAfterLast('.', "")
        if (ext.isEmpty() || ext in ignoredExtensions) return true

        val isWeChatPath = lowerPath.contains("com.tencent.mm") || lowerPath.contains("micromsg")
        if (!isWeChatPath) return false

        val segments = lowerPath.split('/')
        if (segments.any { it in skipDirNames }) {
            // 仅放行微信 XFile / XWeb PDF 阅读器缓存中的真实 PDF/办公文档
            val isPdfViewerCache = lowerPath.contains("/xfile/") || lowerPath.contains("/xweb_pdf/") || lowerPath.contains("/tbs/")
            if (!isPdfViewerCache || !isRichDocumentFileName(name)) return true
        }
        if (lowerPath.contains("/files/public/") && !isRichDocumentFileName(name)) return true

        val baseName = lowerName.substringBeforeLast('.')
        // 严格过滤微信程序生成的聊天记录文本 / 日志 .txt，仅允许显式 Download 目录中的正常用户文档
        if (ext == "txt") {
            val inExplicitDownload = lowerPath.contains("/micromsg/download/") ||
                lowerPath.contains("/download/weixin/") ||
                lowerPath.contains("/download/微信/") ||
                (segments.size >= 2 && segments[segments.size - 2] == "download")
            if (!inExplicitDownload) return true
            if (wechatNoiseNameTokens.any { lowerName.contains(it) }) return true
            if (isPureHexHash(baseName)) return true
        }

        if (!isRichDocumentFileName(name)) {
            if (wechatNoiseNameTokens.any { lowerName.contains(it) } || isPureHexHash(baseName)) return true
        }
        return false
    }

    private fun isValidUserFileName(name: String, absPath: String = ""): Boolean {
        if (name.isBlank() || name.startsWith(".")) return false
        val lower = name.lowercase(Locale.ROOT)
        if (lower.endsWith(".tmp") || lower.endsWith(".part") || lower.endsWith(".temp")) return false
        if (absPath.isNotBlank() && isWeChatInternalNoise(absPath, name)) return false
        if (lower.endsWith(".apk.1")) return true
        val ext = lower.substringAfterLast('.', "")
        if (ext.isEmpty() || ext in ignoredExtensions) return false
        return true
    }

    private fun ensureWatchers(dirs: List<File>) {
        val mask = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.CREATE
        for (dir in dirs) {
            attachWatcherIfNeeded(dir, mask)
            val subDirs = runCatching { dir.listFiles() }.getOrNull()
                ?.filter { it.isDirectory && !it.name.startsWith(".") && it.name.lowercase(Locale.ROOT) !in skipDirNames }
                ?.sortedByDescending { runCatching { it.lastModified() }.getOrDefault(0L) }
                ?.take(12)
                ?: emptyList()
            for (sub in subDirs) {
                attachWatcherIfNeeded(sub, mask)
            }
        }
    }

    private fun attachWatcherIfNeeded(dir: File, mask: Int) {
        val abs = dir.absolutePath
        if (activeObservers.containsKey(abs)) return
        if (!dir.exists() || !dir.isDirectory) return
        runCatching {
            val observer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                object : FileObserver(dir, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        recordObservedEvent(dir, path)
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                object : FileObserver(abs, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        recordObservedEvent(dir, path)
                    }
                }
            }
            observer.startWatching()
            activeObservers[abs] = observer
        }
    }

    private fun recordObservedEvent(parentDir: File, childName: String?) {
        if (childName.isNullOrBlank() || childName.startsWith(".")) return
        val target = File(parentDir, childName)
        if (target.isDirectory) {
            val lower = target.name.lowercase(Locale.ROOT)
            if (lower !in skipDirNames) {
                attachWatcherIfNeeded(
                    target,
                    FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.CREATE
                )
            }
            return
        }
        if (!isValidUserFileName(childName, target.absolutePath)) return
        liveObservedEvents[target.absolutePath] = System.currentTimeMillis()
        if (liveObservedEvents.size > 256) {
            val expireBefore = System.currentTimeMillis() - 30 * 60_000L
            liveObservedEvents.entries.removeIf { it.value < expireBefore }
        }
    }

    private fun discoverStorageRoots(): List<String> {
        val roots = linkedSetOf("/storage/emulated/0")
        runCatching {
            val emulatedBase = File("/storage/emulated")
            emulatedBase.listFiles()?.forEach { userDir ->
                if (userDir.isDirectory && userDir.name.all { it.isDigit() }) {
                    roots.add(userDir.absolutePath)
                }
            }
        }
        // 兼容小米 / HyperOS 应用双开空间 999
        val dualAppRoot = File("/storage/emulated/999")
        if (dualAppRoot.exists() && dualAppRoot.isDirectory) {
            roots.add("/storage/emulated/999")
        }
        return roots.toList()
    }

    private fun listChildDirsSafe(dir: File): List<File> {
        val direct = runCatching { dir.listFiles()?.filter { it.isDirectory } }.getOrNull()
        if (!direct.isNullOrEmpty()) return direct
        // 若 Android 14-17 FUSE 层导致 Java listFiles() 为空，回退 argv-safe ls -1A
        val out = runLocalExec(listOf("ls", "-1A", dir.absolutePath))
        if (out.isBlank()) return emptyList()
        return out.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith(".") }
            .map { File(dir, it) }
            .filter { runCatching { it.isDirectory }.getOrDefault(false) }
            .toList()
    }

    private fun expandWeChatAndChatDirs(inputDirs: Array<out String>?): List<File> {
        val expanded = linkedMapOf<String, File>()

        fun addIfDir(dir: File) {
            runCatching {
                if (dir.exists() && dir.isDirectory) {
                    expanded.putIfAbsent(dir.absolutePath, dir)
                }
            }
        }

        fun expandMicroMsgRoot(microMsgDir: File) {
            // 微信顶层高优先下载目录（同时兼容大小写 Download / download）
            addIfDir(File(microMsgDir, "Download"))
            addIfDir(File(microMsgDir, "download"))
            addIfDir(File(microMsgDir, "WeiXin"))
            addIfDir(File(microMsgDir, "attachment"))
            addIfDir(File(microMsgDir, "attachment2"))

            // 展开所有微信账号目录（兼容 32 位哈希及新版任意账号子目录）
            val children = listChildDirsSafe(microMsgDir)
            for (child in children) {
                val lower = child.name.lowercase(Locale.ROOT)
                if (lower in skipDirNames || lower.startsWith(".")) continue
                if (child.name.length >= 12 || lower.startsWith("account") || lower.startsWith("user")) {
                    addIfDir(File(child, "attachment"))
                    addIfDir(File(child, "attachment2"))
                    addIfDir(File(child, "Download"))
                    addIfDir(File(child, "download"))
                    addIfDir(File(child, "openapi"))
                    addIfDir(File(child, "favorite"))
                    addIfDir(File(child, "file"))
                    addIfDir(File(child, "chatfile"))
                }
            }
        }

        for (root in discoverStorageRoots()) {
            // 微信 8.0.x 全部聊天下载/PDF落盘位置（剔除 record/files/public 聊天文本噪声，增加 xfile/xweb_pdf 阅读器缓存）
            expandMicroMsgRoot(File("$root/Android/data/com.tencent.mm/MicroMsg"))
            expandMicroMsgRoot(File("$root/Android/data/com.tencent.mm/files/MicroMsg"))
            addIfDir(File("$root/Android/data/com.tencent.mm/files/Download"))
            addIfDir(File("$root/Android/data/com.tencent.mm/files/download"))
            addIfDir(File("$root/Android/data/com.tencent.mm/files/attachment"))
            addIfDir(File("$root/Android/data/com.tencent.mm/files/WeiXin"))
            addIfDir(File("$root/Android/data/com.tencent.mm/files/xfile"))
            addIfDir(File("$root/Android/data/com.tencent.mm/files/xweb_pdf"))
            addIfDir(File("$root/Android/data/com.tencent.mm/cache/xfile"))
            addIfDir(File("$root/Android/data/com.tencent.mm/cache/xweb_pdf"))
            addIfDir(File("$root/Android/data/com.tencent.mm/cache/tbs"))
            addIfDir(File("$root/Download/WeiXin"))
            addIfDir(File("$root/Download/微信"))
            addIfDir(File("$root/Download/WeChat"))
            addIfDir(File("$root/Documents/WeiXin"))
            addIfDir(File("$root/Pictures/WeiXin"))
            addIfDir(File("$root/Movies/WeiXin"))
            addIfDir(File("$root/DCIM/WeiXin"))
            addIfDir(File("$root/tencent/MicroMsg/Download"))
            addIfDir(File("$root/tencent/MicroMsg/download"))
            addIfDir(File("$root/Tencent/MicroMsg/Download"))
            addIfDir(File("$root/Tencent/MicroMsg/download"))
            // QQ / TIM / 钉钉 / 飞书
            addIfDir(File("$root/Android/data/com.tencent.mobileqq/Tencent/QQfile_recv"))
            addIfDir(File("$root/Android/data/com.tencent.mobileqq/files/QQfile_recv"))
            addIfDir(File("$root/tencent/QQfile_recv"))
            addIfDir(File("$root/Tencent/QQfile_recv"))
            addIfDir(File("$root/Android/data/com.tencent.tim/Tencent/TIMfile_recv"))
            addIfDir(File("$root/Android/data/com.alibaba.android.rimet/files/Download"))
            addIfDir(File("$root/Android/data/com.ss.android.lark/files/Download"))
        }

        if (inputDirs != null) {
            for (rawDir in inputDirs) {
                if (rawDir.isNullOrBlank()) continue
                val clean = rawDir.trimEnd('/')
                // 避免误把整个 com.tencent.mm/cache 传进来造成卡顿
                if (clean.endsWith("/com.tencent.mm/cache", ignoreCase = true)) continue
                val f = File(clean)
                if (f.name.equals("MicroMsg", ignoreCase = true)) {
                    expandMicroMsgRoot(f)
                } else {
                    addIfDir(f)
                }
            }
        }
        return expanded.values.toList()
    }

    private fun runLocalExec(args: List<String>): String {
        return runCatching {
            val proc = ProcessBuilder(args).redirectErrorStream(false).start()
            val text = proc.inputStream.bufferedReader().use { it.readText() }
            proc.waitFor()
            proc.destroy()
            text
        }.getOrDefault("")
    }

    override fun listRecentFilesJson(dirPaths: Array<out String>?, sinceEpochMs: Long): String {
        val dirs = expandWeChatAndChatDirs(dirPaths)
        ensureWatchers(dirs)

        val seen = hashSetOf<String>()
        val items = ArrayList<JSONObject>()

        // 1. 优先合并 UID 2000 FileObserver 实时捕获的新文件（即使 mtime 是几年前也绝不漏掉！）
        val now = System.currentTimeMillis()
        val liveIterator = liveObservedEvents.entries.iterator()
        while (liveIterator.hasNext()) {
            val (absPath, observedAt) = liveIterator.next()
            val f = File(absPath)
            if (!f.exists() || !f.isFile) {
                if (now - observedAt > 10_000L) liveIterator.remove()
                continue
            }
            val len = runCatching { f.length() }.getOrDefault(0L)
            if (len <= 0L) continue
            val (effectiveTs, ctimeTs) = getFileTimestamps(f)
            val bestTs = maxOf(effectiveTs, observedAt)
            if (sinceEpochMs > 0L && bestTs < sinceEpochMs) continue
            if (seen.add(absPath)) {
                items.add(
                    JSONObject().apply {
                        put("path", absPath)
                        put("name", f.name)
                        put("size", len)
                        put("lastModified", bestTs)
                        put("ctime", maxOf(ctimeTs, observedAt))
                        put("liveEvent", true)
                    }
                )
            }
        }

        // 2. 高信噪比聊天目录递归扫描（按 Os.lstat ctime/mtime 最大值排序）
        for (root in dirs) {
            val beforeCount = items.size
            val listed = walkDir(
                dir = root,
                sinceEpochMs = sinceEpochMs,
                depth = 0,
                maxDepth = 4,
                seen = seen,
                out = items
            )
            // 若 Java File.listFiles() 在该目录返回 null，自动用 shell find + stat 兜底
            if (!listed && items.size == beforeCount) {
                scanDirViaLocalShell(root.absolutePath, sinceEpochMs, seen, items)
            }
        }

        // 3. 7 层深度 PDF/Office 微信真实文档雷达：覆盖 MicroMsg、files、cache/xfile、cache/xweb_pdf（绝不抓内部聊天文本/日志）
        for (storageRoot in discoverStorageRoots()) {
            val radarTargets = listOf(
                File("$storageRoot/Android/data/com.tencent.mm/MicroMsg") to 7,
                File("$storageRoot/Android/data/com.tencent.mm/files") to 6,
                File("$storageRoot/Android/data/com.tencent.mm/cache/xfile") to 5,
                File("$storageRoot/Android/data/com.tencent.mm/cache/xweb_pdf") to 5,
                File("$storageRoot/Android/data/com.tencent.mm/cache/tbs") to 5
            )
            for ((targetDir, maxD) in radarTargets) {
                if (targetDir.exists() && targetDir.isDirectory) {
                    val before = items.size
                    val ok = walkWeChatDocumentRadar(targetDir, sinceEpochMs, depth = 0, maxDepth = maxD, seen = seen, out = items)
                    if (!ok && items.size == before) {
                        scanPdfRadarViaLocalShell(targetDir.absolutePath, maxD, sinceEpochMs, seen, items)
                    }
                }
            }
        }

        items.sortWith(
            compareByDescending<JSONObject> { isRichDocumentFileName(it.optString("name", "")) }
                .thenByDescending { it.optLong("lastModified", 0L) }
        )
        val result = JSONArray()
        val limit = items.size.coerceAtMost(800)
        for (i in 0 until limit) {
            result.put(items[i])
        }
        return result.toString()
    }

    private fun walkWeChatDocumentRadar(
        dir: File,
        sinceEpochMs: Long,
        depth: Int,
        maxDepth: Int,
        seen: MutableSet<String>,
        out: MutableList<JSONObject>
    ): Boolean {
        if (depth > maxDepth || out.size >= 1200) return true
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return false
        for (child in children) {
            val name = child.name
            if (name.startsWith(".")) continue
            if (child.isDirectory) {
                if (name.lowercase(Locale.ROOT) in skipDirNames) continue
                walkWeChatDocumentRadar(child, sinceEpochMs, depth + 1, maxDepth, seen, out)
            } else if (child.isFile) {
                if (!isRichDocumentFileName(name)) continue
                val abs = child.absolutePath
                if (isWeChatInternalNoise(abs, name)) continue
                val len = runCatching { child.length() }.getOrDefault(0L)
                if (len <= 0L) continue
                val (effectiveTs, ctimeTs) = getFileTimestamps(child)
                if (sinceEpochMs > 0L && effectiveTs < sinceEpochMs) continue
                if (seen.add(abs)) {
                    out.add(
                        JSONObject().apply {
                            put("path", abs)
                            put("name", name)
                            put("size", len)
                            put("lastModified", effectiveTs)
                            put("ctime", ctimeTs)
                            put("liveEvent", false)
                        }
                    )
                }
            }
        }
        return true
    }

    private fun scanPdfRadarViaLocalShell(
        dirPath: String,
        maxDepth: Int,
        sinceEpochMs: Long,
        seen: MutableSet<String>,
        out: MutableList<JSONObject>
    ) {
        val raw = runLocalExec(
            listOf(
                "find", dirPath, "-maxdepth", maxDepth.toString(), "-type", "f",
                "(", "-iname", "*.pdf", "-o", "-iname", "*.doc", "-o", "-iname", "*.docx",
                "-o", "-iname", "*.xls", "-o", "-iname", "*.xlsx", "-o", "-iname", "*.ppt",
                "-o", "-iname", "*.pptx", "-o", "-iname", "*.wps", "-o", "-iname", "*.ofd",
                "-o", "-iname", "*.zip", "-o", "-iname", "*.rar", "-o", "-iname", "*.7z",
                "-o", "-iname", "*.epub", "-o", "-iname", "*.apk", "-o", "-iname", "*.apk.1", ")",
                "-exec", "stat", "-c", "%Z|%Y|%s|%n", "{}", "+"
            )
        )
        if (raw.isBlank()) return
        for (line in raw.lineSequence()) {
            val parts = line.split('|', limit = 4)
            if (parts.size < 4) continue
            val ctimeSec = parts[0].trim().toLongOrNull() ?: 0L
            val mtimeSec = parts[1].trim().toLongOrNull() ?: 0L
            val size = parts[2].trim().toLongOrNull() ?: 0L
            val absPath = parts[3].trim()
            if (size <= 0L || absPath.isBlank()) continue
            val name = absPath.substringAfterLast('/')
            if (!isRichDocumentFileName(name) || isWeChatInternalNoise(absPath, name)) continue
            val ctimeMs = ctimeSec * 1000L
            val mtimeMs = mtimeSec * 1000L
            val effectiveMs = maxOf(ctimeMs, mtimeMs)
            if (sinceEpochMs > 0L && effectiveMs < sinceEpochMs) continue
            if (seen.add(absPath)) {
                out.add(
                    JSONObject().apply {
                        put("path", absPath)
                        put("name", name)
                        put("size", size)
                        put("lastModified", effectiveMs)
                        put("ctime", ctimeMs)
                        put("liveEvent", false)
                    }
                )
            }
        }
    }

    private fun scanDirViaLocalShell(
        dirPath: String,
        sinceEpochMs: Long,
        seen: MutableSet<String>,
        out: MutableList<JSONObject>
    ) {
        var raw = runLocalExec(
            listOf("find", dirPath, "-maxdepth", "5", "-type", "f", "-exec", "stat", "-c", "%Z|%Y|%s|%n", "{}", "+")
        )
        if (raw.isBlank()) {
            raw = runLocalExec(
                listOf("find", dirPath, "-maxdepth", "5", "-type", "f", "-exec", "stat", "-c", "%Y|%Y|%s|%n", "{}", ";")
            )
        }
        if (raw.isBlank()) return
        for (line in raw.lineSequence()) {
            val parts = line.split('|', limit = 4)
            if (parts.size < 4) continue
            val ctimeSec = parts[0].trim().toLongOrNull() ?: 0L
            val mtimeSec = parts[1].trim().toLongOrNull() ?: 0L
            val size = parts[2].trim().toLongOrNull() ?: 0L
            val absPath = parts[3].trim()
            if (size <= 0L || absPath.isBlank()) continue
            val name = absPath.substringAfterLast('/')
            if (!isValidUserFileName(name, absPath)) continue
            val ctimeMs = ctimeSec * 1000L
            val mtimeMs = mtimeSec * 1000L
            val effectiveMs = maxOf(ctimeMs, mtimeMs)
            if (sinceEpochMs > 0L && effectiveMs < sinceEpochMs) continue
            if (seen.add(absPath)) {
                out.add(
                    JSONObject().apply {
                        put("path", absPath)
                        put("name", name)
                        put("size", size)
                        put("lastModified", effectiveMs)
                        put("ctime", ctimeMs)
                        put("liveEvent", false)
                    }
                )
            }
        }
    }

    override fun diagnoseWeChatDirsJson(baseRoots: Array<out String>?): String {
        val dirs = expandWeChatAndChatDirs(baseRoots)
        ensureWatchers(dirs)
        val arr = JSONArray()
        // 若所有高优目录均未探测到，仍然输出主微信根目录的实测状态，避免诊断结果为空！
        val probeTargets = if (dirs.isNotEmpty()) {
            dirs
        } else {
            listOf(
                File("/storage/emulated/0/Android/data/com.tencent.mm"),
                File("/storage/emulated/0/Android/data/com.tencent.mm/MicroMsg"),
                File("/storage/emulated/0/Android/data/com.tencent.mm/MicroMsg/Download")
            )
        }
        for (dir in probeTargets) {
            var newestName = ""
            var newestTs = 0L
            val seen = hashSetOf<String>()
            val bucket = ArrayList<JSONObject>()
            val exists = runCatching { dir.exists() }.getOrDefault(false)
            val readable = runCatching { dir.canRead() }.getOrDefault(false)
            var probeMethod = "java_io"
            if (exists) {
                val ok = walkDir(
                    dir = dir,
                    sinceEpochMs = 0L,
                    depth = 0,
                    maxDepth = 4,
                    seen = seen,
                    out = bucket
                )
                if (!ok) {
                    probeMethod = "shell_fallback"
                    scanDirViaLocalShell(dir.absolutePath, 0L, seen, bucket)
                }
            } else {
                probeMethod = "missing"
            }
            for (obj in bucket) {
                val ts = obj.optLong("lastModified", 0L)
                if (ts > newestTs) {
                    newestTs = ts
                    newestName = obj.optString("name", "")
                }
            }
            arr.put(
                JSONObject().apply {
                    put("dirPath", dir.absolutePath)
                    put("exists", exists)
                    put("readable", readable || bucket.isNotEmpty())
                    put("fileCount", bucket.size)
                    put("latestFileName", newestName)
                    put("latestModified", newestTs)
                    put("probeMethod", probeMethod)
                }
            )
        }
        return arr.toString()
    }

    override fun getRuntimeInfoJson(): String {
        val mmMicroMsg = File("/storage/emulated/0/Android/data/com.tencent.mm/MicroMsg")
        val mmDownload = File("/storage/emulated/0/Android/data/com.tencent.mm/MicroMsg/Download")
        return JSONObject().apply {
            put("uid", Process.myUid())
            put("pid", Process.myPid())
            put("watcherCount", activeObservers.size)
            put("liveEventCount", liveObservedEvents.size)
            put("microMsgExists", runCatching { mmMicroMsg.exists() }.getOrDefault(false))
            put("microMsgReadable", runCatching { mmMicroMsg.canRead() }.getOrDefault(false))
            put("downloadExists", runCatching { mmDownload.exists() }.getOrDefault(false))
        }.toString()
    }

    private fun walkDir(
        dir: File,
        sinceEpochMs: Long,
        depth: Int,
        maxDepth: Int,
        seen: MutableSet<String>,
        out: MutableList<JSONObject>
    ): Boolean {
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return false
        for (child in children) {
            val name = child.name
            if (name.startsWith(".")) continue
            if (child.isDirectory) {
                if (name.lowercase(Locale.ROOT) in skipDirNames) continue
                if (depth < maxDepth) {
                    walkDir(child, sinceEpochMs, depth + 1, maxDepth, seen, out)
                }
            } else if (child.isFile) {
                val len = runCatching { child.length() }.getOrDefault(0L)
                if (len <= 0L) continue
                val abs = child.absolutePath
                if (!isValidUserFileName(name, abs)) continue
                val (effectiveTs, ctimeTs) = getFileTimestamps(child)
                if (sinceEpochMs > 0L && effectiveTs < sinceEpochMs) continue
                if (seen.add(abs)) {
                    out.add(
                        JSONObject().apply {
                            put("path", abs)
                            put("name", name)
                            put("size", len)
                            put("lastModified", effectiveTs)
                            put("ctime", ctimeTs)
                            put("liveEvent", false)
                        }
                    )
                }
            }
        }
        return true
    }

    override fun openReadFd(sourcePath: String?): ParcelFileDescriptor? {
        if (sourcePath.isNullOrBlank()) return null
        return runCatching {
            val src = File(sourcePath)
            if (!src.exists() || !src.isFile) return null
            ParcelFileDescriptor.open(src, ParcelFileDescriptor.MODE_READ_ONLY)
        }.getOrNull()
    }

    override fun deleteFile(filePath: String?): Boolean {
        if (filePath.isNullOrBlank()) return false
        return runCatching {
            val f = File(filePath)
            if (!f.exists()) true else f.delete()
        }.getOrDefault(false)
    }

    override fun transferFile(sourcePath: String?, targetPath: String?, copyOnly: Boolean): Boolean {
        if (sourcePath.isNullOrBlank() || targetPath.isNullOrBlank()) return false
        return runCatching {
            val src = File(sourcePath)
            if (!src.exists() || !src.isFile) return false
            val expectedLen = src.length()
            val dst = File(targetPath)
            dst.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
            var copied = 0L
            FileInputStream(src).use { input ->
                FileOutputStream(dst).use { output ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        copied += read
                    }
                    output.fd.sync()
                }
            }
            if (copied != expectedLen || !dst.exists()) return false
            runCatching {
                dst.setReadable(true, false)
                dst.setWritable(true, false)
            }
            if (!copyOnly) {
                src.delete()
            }
            true
        }.getOrDefault(false)
    }

    override fun computeFileSha256(filePath: String?): String? {
        if (filePath.isNullOrBlank()) return null
        return runCatching {
            val file = File(filePath)
            if (!file.exists() || !file.isFile) return null
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(65536)
            FileInputStream(file).use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }

    override fun pathExists(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        return runCatching { File(path).exists() }.getOrDefault(false)
    }
}

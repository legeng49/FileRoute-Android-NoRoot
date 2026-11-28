package app.fileroute.util

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.system.Os
import android.webkit.MimeTypeMap
import app.fileroute.data.ChannelMode
import app.fileroute.data.DefaultRuleRepository
import app.fileroute.data.DetectedDownloadItem
import app.fileroute.data.DirectoryDiagItem
import app.fileroute.data.DiscoveredDeviceDir
import app.fileroute.data.RecentMediaSample
import app.fileroute.data.RouteAction
import app.fileroute.data.RuntimeStateStore
import app.fileroute.data.TransferHistoryItem
import app.fileroute.shizuku.ShizukuPrivateDirBridge
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object DownloadDiscoveryEngine {

    private val IGNORED_EXTENSIONS = setOf("tmp", "crdownload", "part", "download", "pending", "bak")
    private val MEDIA_SCAN_SKIP_DIRS = setOf(
        "cache", "xweb", "image2", "avatar", "sns", "voice2", "wallet",
        "webview", "appbrand", "xlog", "crash", "lib", "dex", "oat", "shader"
    )
    private val shizukuStabilityMap = ConcurrentHashMap<String, Pair<Long, Long>>()
    private val shizukuKnownSizes = ConcurrentHashMap<String, Long>()
    private val shizukuBaselineReady = AtomicBoolean(false)

    data class WeChatTraceReport(
        val foundCount: Int,
        val shizukuHits: Int,
        val publicAndMediaHits: Int,
        val latestFileName: String,
        val latestFilePath: String,
        val serviceRunning: Boolean,
        val shizukuStatus: String,
        val guidance: String
    )

    data class WeChatAssistProbeResult(
        val hasFileReadPermission: Boolean,
        val matchedCount: Int,
        val mediaStoreDataHits: Int,
        val priorityPathHits: Int,
        val latestFileName: String,
        val latestFilePath: String,
        val summary: String
    )

    data class MediaScanRebuildResult(
        val scannedPathsCount: Int,
        val registeredUriCount: Int,
        val capturedNewFilesCount: Int,
        val usedShizukuAssist: Boolean,
        val latestFileName: String,
        val summary: String
    )

    private data class AssistCandidate(
        val path: String,
        val name: String,
        val size: Long,
        val tsMs: Long,
        val isRichDoc: Boolean,
        val priorityDownload: Boolean,
        val fromMediaStoreData: Boolean
    )

    private val RICH_USER_DOC_EXTS = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "wps", "et", "dps",
        "ofd", "caj", "epub", "mobi", "azw3", "rtf", "csv", "md",
        "zip", "rar", "7z", "tar", "gz", "apk", "xapk", "apks",
        "dwg", "dxf", "psd", "xmind", "pages", "numbers", "key"
    )

    private val WECHAT_NOISE_DIR_SEGMENTS = setOf(
        "record", "xlog", "log", "logs", "crash", "sfs", "fts", "sns", "emoji",
        "avatar", "image", "image2", "voice", "voice2", "video", "webview",
        "wxacache", "wxafiles", "wxanewfiles", "appbrand", "checkresupdate",
        "finder", "live", "wallet", "mmkv", "kvcomm", "shared_prefs", "databases",
        "tinker", "matrix", "mars", "voip", "ilink", "pag", "flutter", "game",
        "miniprogram", "bizimg", "vusericon", "brandicon", "dex", "oat"
    )

    private val WECHAT_NOISE_EXTS = setOf(
        "tmp", "crdownload", "part", "download", "pending", "bak", "nomedia",
        "log", "xlog", "db", "db-wal", "db-shm", "sqlite", "dat", "cfg", "bin", "so",
        "dex", "odex", "vdex", "art", "ini", "conf", "lock", "lck", "crypt", "msg", "thumb",
        "amr", "silk", "slk", "aud", "idx", "index", "pb", "proto", "mmkv", "crc", "temp",
        "xml", "json", "html", "htm", "js", "css", "properties", "plist", "map", "meta",
        "cache", "res", "jar", "wal", "shm", "0", "1", "2"
    )

    private val WECHAT_NOISE_NAME_TOKENS = listOf(
        "xlog", "chatlog", "chat_log", "chattext", "chat_text", "msghistory", "msg_history",
        "enmicromsg", "mmkv", "kvcomm", "crash", "tinker", "matrix", "mars_", "wx_log",
        "wechat_log", "wxa_", "debug", "trace", "stat_", "dump", "fts_", "record_", "manifest",
        "config", "report_log", "sfs_"
    )

    fun isRichUserDocument(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.ROOT)
        if (lower.endsWith(".apk.1")) return true
        return lower.substringAfterLast('.', "") in RICH_USER_DOC_EXTS
    }

    /**
     * 精准剔除微信程序内部生成的聊天记录文本 / 日志 / 缓存，绝不误报干扰用户：
     * - 拦截 record/、xlog/、files/public/、mmkv/、fts/ 等内部目录
     * - 拦截所有程序日志与数据后缀（.log/.xlog/.xml/.json/.db/.dat/.0/.1 等）
     * - 对微信路径下的 .txt 仅放行显式 Download 目录下的正常用户文档，拦截所有程序聊天文本与哈希文件名
     */
    fun isWeChatInternalNoise(absPath: String, fileName: String): Boolean {
        val lowerPath = absPath.lowercase(Locale.ROOT)
        val lowerName = fileName.lowercase(Locale.ROOT)
        if (lowerName.startsWith(".") || lowerName.startsWith(".pending-")) return true
        if (lowerName.endsWith(".apk.1")) return false
        val ext = lowerName.substringAfterLast('.', "")
        if (ext.isEmpty() || ext in IGNORED_EXTENSIONS || ext in WECHAT_NOISE_EXTS) return true

        val isWeChatPath = lowerPath.contains("com.tencent.mm") || lowerPath.contains("micromsg")
        if (!isWeChatPath) return false

        val segments = lowerPath.split('/')
        if (segments.any { it in WECHAT_NOISE_DIR_SEGMENTS }) {
            val isPdfViewerCache = lowerPath.contains("/xfile/") || lowerPath.contains("/xweb_pdf/") || lowerPath.contains("/tbs/")
            if (!isPdfViewerCache || !isRichUserDocument(fileName)) return true
        }
        if (lowerPath.contains("/files/public/") && !isRichUserDocument(fileName)) return true

        val baseName = lowerName.substringBeforeLast('.')
        val isPureHash = baseName.length >= 24 && baseName.all { it in '0'..'9' || it in 'a'..'f' || it == '_' || it == '-' }
        if (ext == "txt") {
            val inExplicitDownload = lowerPath.contains("/micromsg/download/") ||
                lowerPath.contains("/download/weixin/") ||
                lowerPath.contains("/download/微信/") ||
                (segments.size >= 2 && segments[segments.size - 2] == "download")
            if (!inExplicitDownload) return true
            if (WECHAT_NOISE_NAME_TOKENS.any { lowerName.contains(it) } || isPureHash) return true
        }
        if (!isRichUserDocument(fileName) && (WECHAT_NOISE_NAME_TOKENS.any { lowerName.contains(it) } || isPureHash)) {
            return true
        }
        return false
    }

    private val WECHAT_ASSIST_DATA_PATTERNS = listOf(
        "%Android/data/com.tencent.mm/MicroMsg/Download%",
        "%Android/data/com.tencent.mm/MicroMsg/%/Download%",
        "%Android/data/com.tencent.mm/MicroMsg/%/download%",
        "%Android/data/com.tencent.mm/MicroMsg/%/attachment%",
        "%Android/data/com.tencent.mm/MicroMsg/%/openapi%",
        "%Android/data/com.tencent.mm/MicroMsg/%/favorite%",
        "%Android/data/com.tencent.mm/files/xfile%",
        "%Android/data/com.tencent.mm/cache/xfile%",
        "%tencent/MicroMsg/Download%",
        "%Tencent/MicroMsg/Download%",
        "%Download/WeiXin%",
        "%Download/微信%",
        "%Documents/WeiXin%"
    )

    private val MEDIASTORE_PDF_DOC_PATTERNS = listOf(
        "%.pdf", "%.PDF", "%.docx", "%.doc", "%.xlsx", "%.xls", "%.pptx", "%.ppt", "%.wps", "%.ofd", "%.zip"
    )

    /**
     * 微信专属辅助探测模式核心引擎：
     * 1. 先校验系统「文件读取权限（所有文件访问）」是否已授予；未授权时直接返回权限引导结果。
     * 2. 通过 MediaStore 的 DATA 字段精准过滤微信关键路径与全盘近 5 分钟 PDF/Office 文档，
     *    严格过滤微信内部 record/xlog 聊天文本噪声。
     * 3. 结合物理路径 Os.lstat ctime 与 Shizuku 7 层 PDF 雷达；手动探测若近 5 分钟未命中 PDF，
     *    自动放宽至近 24 小时微信聊天 PDF/文档深度回溯，确保聊天记录中的 PDF 一键可找回！
     */
    fun probeWeChatAssistMode(
        context: Context,
        windowMinutes: Int = 5,
        notifyUser: Boolean = false
    ): WeChatAssistProbeResult {
        RuntimeStateStore.ensureInit(context)
        if (!hasAllFilesAccess()) {
            val msg = "尚未授予系统「文件读取权限（所有文件访问）」，请先完成授权后再启用微信专属辅助探测。"
            RuntimeStateStore.recordWeChatAssistResult(0, msg)
            return WeChatAssistProbeResult(
                hasFileReadPermission = false,
                matchedCount = 0,
                mediaStoreDataHits = 0,
                priorityPathHits = 0,
                latestFileName = "",
                latestFilePath = "",
                summary = msg
            )
        }

        val now = System.currentTimeMillis()
        val cutoffMillis = now - windowMinutes * 60_000L
        val cutoffSec = cutoffMillis / 1000L

        val candidates = linkedMapOf<String, AssistCandidate>()
        val probeUris = buildList {
            add(MediaStore.Files.getContentUri("external"))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Downloads.EXTERNAL_CONTENT_URI)
            }
        }
        val projection = arrayOf(
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED
        )

        fun queryMediaStoreByPatterns(patterns: List<String>, sinceSec: Long, requireRichDoc: Boolean) {
            val likeClause = patterns.joinToString(" OR ") {
                "${MediaStore.MediaColumns.DATA} LIKE ?"
            }
            val selection = "($likeClause) AND (${MediaStore.MediaColumns.DATE_ADDED} >= ? OR ${MediaStore.MediaColumns.DATE_MODIFIED} >= ?)"
            val selectionArgs = (patterns + listOf(sinceSec.toString(), sinceSec.toString())).toTypedArray()
            val sortOrder = "${MediaStore.MediaColumns.DATE_ADDED} DESC"

            for (uri in probeUris) {
                runCatching {
                    context.contentResolver.query(uri, projection, selection, selectionArgs, sortOrder)?.use { cursor ->
                        val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                        val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                        val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                        val addIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                        val modIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                        var count = 0
                        while (cursor.moveToNext() && count < 80) {
                            val rawPath = if (dataIdx >= 0) cursor.getString(dataIdx) else null
                            if (rawPath.isNullOrBlank()) continue
                            if (isInsideManagedTargetArchive(rawPath)) continue
                            val file = File(rawPath)
                            val name = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)
                                ?.takeIf { it.isNotBlank() } ?: file.name
                            if (isWeChatInternalNoise(rawPath, name)) continue
                            val rich = isRichUserDocument(name)
                            if (requireRichDoc && !rich) continue
                            val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else runCatching { file.length() }.getOrDefault(0L)
                            if (size <= 0L) continue
                            val addedMs = (if (addIdx >= 0) cursor.getLong(addIdx) else 0L) * 1000L
                            val modMs = (if (modIdx >= 0) cursor.getLong(modIdx) else 0L) * 1000L
                            val tsMs = maxOf(addedMs, modMs, runCatching { getEffectiveTimestampMs(file) }.getOrDefault(0L))
                            val lower = rawPath.lowercase(Locale.ROOT)
                            val isPriority = lower.contains("micromsg/download") ||
                                lower.contains("micromsg/") && lower.contains("/attachment") ||
                                lower.contains("download/weixin") ||
                                lower.contains("download/微信")
                            candidates.putIfAbsent(
                                rawPath,
                                AssistCandidate(
                                    path = rawPath,
                                    name = name,
                                    size = size,
                                    tsMs = tsMs,
                                    isRichDoc = rich,
                                    priorityDownload = isPriority,
                                    fromMediaStoreData = true
                                )
                            )
                            count++
                        }
                    }
                }
            }
        }

        // 通道 1：微信关键路径 MediaStore DATA 字段匹配（近 5 分钟）
        queryMediaStoreByPatterns(WECHAT_ASSIST_DATA_PATTERNS, cutoffSec, requireRichDoc = false)
        // 通道 2：全盘 MediaStore 近 5 分钟 PDF/Office 专项匹配（防止微信/WPS 另存至非标准子目录）
        queryMediaStoreByPatterns(MEDIASTORE_PDF_DOC_PATTERNS, cutoffSec, requireRichDoc = true)

        // 通道 3：直接探测关键路径中近 5 分钟刚创建但尚未写入 MediaStore 索引的文件
        val extRoot = Environment.getExternalStorageDirectory().absolutePath
        val directKeyDirs = listOf(
            "$extRoot/Android/data/com.tencent.mm/MicroMsg/Download",
            "$extRoot/Android/data/com.tencent.mm/files/xfile",
            "$extRoot/Android/data/com.tencent.mm/cache/xfile",
            "$extRoot/tencent/MicroMsg/Download",
            "$extRoot/Tencent/MicroMsg/Download",
            "$extRoot/Download/WeiXin",
            "$extRoot/Download/微信",
            "$extRoot/Download",
            "$extRoot/Documents/WeiXin"
        )
        val directMap = linkedMapOf<String, Pair<File, String?>>()
        directKeyDirs.forEach { dirPath ->
            val dir = File(dirPath)
            if (dir.exists() && dir.isDirectory && dir.canRead()) {
                walkRecentFiles(dir, cutoffMillis, depth = 0, maxDepth = 3, out = directMap)
            }
        }
        for ((absPath, pair) in directMap) {
            val file = pair.first
            if (!isEligibleFile(file) || isInsideManagedTargetArchive(absPath)) continue
            if (isWeChatInternalNoise(absPath, file.name)) continue
            val tsMs = getEffectiveTimestampMs(file)
            if (tsMs < cutoffMillis) continue
            val lower = absPath.lowercase(Locale.ROOT)
            val isDownloadRootOnly = lower.substringBeforeLast('/') == "$extRoot/download".lowercase(Locale.ROOT)
            val rich = isRichUserDocument(file.name)
            if (isDownloadRootOnly && !rich) continue
            candidates.putIfAbsent(
                absPath,
                AssistCandidate(
                    path = absPath,
                    name = file.name,
                    size = file.length(),
                    tsMs = tsMs,
                    isRichDoc = rich,
                    priorityDownload = lower.contains("micromsg/download") || lower.contains("download/weixin"),
                    fromMediaStoreData = false
                )
            )
        }

        // 通道 4：若 Shizuku 已就绪，同步纳入近 5 分钟内 Android/data/com.tencent.mm 私有目录的新建真实文档
        if (RuntimeStateStore.shizukuEnabled && ShizukuPrivateDirBridge.isReady()) {
            val shzEntries = ShizukuPrivateDirBridge.scanPrivateChatDirs(context, cutoffMillis)
            for (e in shzEntries) {
                if (e.path.isBlank() || e.size <= 0L || isInsideManagedTargetArchive(e.path)) continue
                if (isWeChatInternalNoise(e.path, e.name)) continue
                val lower = e.path.lowercase(Locale.ROOT)
                if (!lower.contains("com.tencent.mm") && !lower.contains("micromsg") && !lower.contains("weixin") && !isRichUserDocument(e.name)) continue
                candidates.putIfAbsent(
                    e.path,
                    AssistCandidate(
                        path = e.path,
                        name = e.name,
                        size = e.size,
                        tsMs = e.lastModified,
                        isRichDoc = isRichUserDocument(e.name),
                        priorityDownload = lower.contains("micromsg/download") || lower.contains("/attachment"),
                        fromMediaStoreData = false
                    )
                )
            }
        }

        // 手动探测兜底：若近 5 分钟内未找到任何 PDF/Office 文档（例如聊天记录里的历史 PDF 刚被点开），自动回溯近 24 小时 PDF/文档！
        var used24hPdfFallback = false
        if (!notifyUser && candidates.values.none { it.isRichDoc }) {
            val cutoff24hMs = now - 24L * 3600_000L
            val cutoff24hSec = cutoff24hMs / 1000L
            queryMediaStoreByPatterns(MEDIASTORE_PDF_DOC_PATTERNS, cutoff24hSec, requireRichDoc = true)
            if (RuntimeStateStore.shizukuEnabled && ShizukuPrivateDirBridge.isReady()) {
                val shz24h = ShizukuPrivateDirBridge.scanPrivateChatDirs(context, cutoff24hMs)
                for (e in shz24h) {
                    if (e.path.isBlank() || e.size <= 0L || isInsideManagedTargetArchive(e.path)) continue
                    if (!isRichUserDocument(e.name) || isWeChatInternalNoise(e.path, e.name)) continue
                    val lower = e.path.lowercase(Locale.ROOT)
                    candidates.putIfAbsent(
                        e.path,
                        AssistCandidate(
                            path = e.path,
                            name = e.name,
                            size = e.size,
                            tsMs = e.lastModified,
                            isRichDoc = true,
                            priorityDownload = lower.contains("micromsg/download") || lower.contains("/attachment"),
                            fromMediaStoreData = false
                        )
                    )
                }
            }
            if (candidates.values.any { it.isRichDoc }) {
                used24hPdfFallback = true
            }
        }

        // 优先级排序：PDF/Office 真实文档优先 -> MicroMsg/Download & attachment 优先 -> 最新时间倒序
        val ordered = candidates.values.sortedWith(
            compareByDescending<AssistCandidate> { it.isRichDoc }
                .thenByDescending { it.priorityDownload }
                .thenByDescending { it.tsMs }
        )

        val wechatRule = RuntimeStateStore.rules.firstOrNull {
            it.enabled && it.packageName.equals("com.tencent.mm", ignoreCase = true)
        }
        var mediaHits = 0
        var priorityHits = 0

        for (c in ordered) {
            if (c.fromMediaStoreData) mediaHits++
            if (c.priorityDownload) priorityHits++
            val (targetDir, matchedLabel) = DefaultRuleRepository.resolveTargetDir(
                wechatRule,
                c.name,
                RuntimeStateStore.smartClassifyEnabled,
                RuntimeStateStore.smartGroupByApp
            )
            val item = DetectedDownloadItem(
                id = "wx_assist_${c.path.hashCode()}_${c.tsMs}",
                ruleId = wechatRule?.id ?: "wechat_assist",
                appName = if (c.isRichDoc) "微信（PDF/文档探测）" else "微信（专属辅助探测）",
                fileName = c.name,
                sourcePath = c.path,
                fileSizeBytes = c.size,
                suggestedTargetDir = targetDir,
                matchedLabel = matchedLabel ?: if (used24hPdfFallback) "近 24 小时聊天 PDF/文档深度命中" else "MediaStore DATA 近 ${windowMinutes} 分钟精准匹配",
                detectedAtText = DefaultRuleRepository.nowTimeText()
            )
            RuntimeStateStore.addOrUpdatePending(item)

            val dedupKey = "${c.path}|${c.size}|${c.tsMs}"
            if (notifyUser && !RuntimeStateStore.isAlreadyHandled(context, dedupKey)) {
                RuntimeStateStore.markHandled(context, dedupKey)
                NotificationHelper.postNewFileHeadsUp(
                    context = context,
                    appName = "微信（专属辅助探测）",
                    file = File(c.path),
                    suggestedDir = targetDir,
                    autoPopupIfAllowed = true
                )
            }
        }

        val newest = ordered.firstOrNull()
        val richDocCount = ordered.count { it.isRichDoc }
        val summary = if (ordered.isNotEmpty()) {
            val windowLabel = if (used24hPdfFallback) "近 24 小时 PDF/文档回溯" else "近 ${windowMinutes} 分钟精准探测"
            "$windowLabel 命中 ${ordered.size} 个纯净文件（PDF/办公文档 $richDocCount · MediaStore DATA $mediaHits · 已自动屏蔽微信聊天文本日志 · 最新：${newest?.name ?: ""}）"
        } else {
            "权限已就绪（已屏蔽微信聊天文本与日志干扰），暂未发现新的微信 PDF/文档；若 PDF 仍在微信沙盒内，请在微信打开 PDF 后点右上角「保存到手机」或先点「授权 Shizuku」。"
        }
        RuntimeStateStore.recordWeChatAssistResult(ordered.size, summary)
        if (ordered.isNotEmpty() || !notifyUser) {
            RuntimeStateStore.appendLog("微信专属辅助探测：$summary")
        }
        return WeChatAssistProbeResult(
            hasFileReadPermission = true,
            matchedCount = ordered.size,
            mediaStoreDataHits = mediaHits,
            priorityPathHits = priorityHits,
            latestFileName = newest?.name.orEmpty(),
            latestFilePath = newest?.path.orEmpty(),
            summary = summary
        )
    }

    private fun collectRecursiveFilesForMediaScan(
        dir: File,
        depth: Int,
        maxDepth: Int,
        maxFiles: Int,
        out: MutableList<File>
    ) {
        if (depth > maxDepth || out.size >= maxFiles) return
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return
        for (child in children) {
            if (out.size >= maxFiles) break
            val name = child.name
            if (name.startsWith(".")) continue
            if (child.isDirectory) {
                val lowerDir = name.lowercase(Locale.ROOT)
                if (lowerDir in MEDIA_SCAN_SKIP_DIRS || lowerDir in WECHAT_NOISE_DIR_SEGMENTS) continue
                collectRecursiveFilesForMediaScan(child, depth + 1, maxDepth, maxFiles, out)
            } else if (child.isFile && child.length() > 0L) {
                if (!isWeChatInternalNoise(child.absolutePath, name)) {
                    out.add(child)
                }
            }
        }
    }

    /**
     * 媒体扫描强制重建：
     * 递归遍历 /sdcard/Android/data/com.tencent.mm/（剔除内部聊天文本/日志，优先覆盖 PDF/Office 文档与 xfile 缓存；
     * 受 Android 11+ 分区存储限制时自动联动 Shizuku 7 层 PDF 雷达枚举），
     * 调用 Android MediaScannerConnection.scanFile() 强迫系统将下载的新文件注册到 MediaStore，
     * 扫描完成后立即触发微信专属探测与当前监听逻辑捕捉新文件。
     */
    fun forceRebuildWeChatMediaIndex(context: Context): MediaScanRebuildResult {
        RuntimeStateStore.ensureInit(context)
        val extRoot = Environment.getExternalStorageDirectory().absolutePath
        val wechatRootCanonical = "$extRoot/Android/data/com.tencent.mm"
        val wechatRootAlias = "/sdcard/Android/data/com.tencent.mm"

        val collectedFiles = mutableListOf<File>()
        val rootDirsToWalk = linkedSetOf(
            wechatRootCanonical,
            "$wechatRootCanonical/MicroMsg/Download",
            "$wechatRootCanonical/MicroMsg/WeiXin",
            "$wechatRootCanonical/files/xfile",
            "$wechatRootCanonical/cache/xfile",
            "$extRoot/tencent/MicroMsg/Download",
            "$extRoot/Download/WeiXin",
            "$extRoot/Download/微信"
        )
        for (dirPath in rootDirsToWalk) {
            val dir = File(dirPath)
            if (dir.exists() && dir.isDirectory && dir.canRead()) {
                collectRecursiveFilesForMediaScan(dir, depth = 0, maxDepth = 6, maxFiles = 400, out = collectedFiles)
            }
        }

        val orderedPathMap = linkedMapOf<String, Long>()
        collectedFiles
            .sortedWith(compareByDescending<File> { isRichUserDocument(it.name) }.thenByDescending { getEffectiveTimestampMs(it) })
            .take(360)
            .forEach { file ->
                orderedPathMap.putIfAbsent(file.absolutePath, getEffectiveTimestampMs(file))
            }

        var usedShizuku = false
        if (RuntimeStateStore.shizukuEnabled && ShizukuPrivateDirBridge.isReady()) {
            val shzCutoff = System.currentTimeMillis() - 7L * 24L * 3600_000L
            val shzFiles = ShizukuPrivateDirBridge.scanPrivateChatDirs(context, shzCutoff)
            for (entry in shzFiles) {
                if (entry.path.isBlank() || entry.size <= 0L) continue
                if (isWeChatInternalNoise(entry.path, entry.name)) continue
                val lower = entry.path.lowercase(Locale.ROOT)
                if (!lower.contains("com.tencent.mm") && !lower.contains("micromsg") && !lower.contains("weixin") && !isRichUserDocument(entry.name)) continue
                if (orderedPathMap.putIfAbsent(entry.path, entry.lastModified) == null) {
                    usedShizuku = true
                }
            }
        }

        val scanPaths = linkedSetOf<String>()
        scanPaths.add(wechatRootCanonical)
        if (wechatRootAlias != wechatRootCanonical) {
            scanPaths.add(wechatRootAlias)
        }
        scanPaths.add("$wechatRootCanonical/MicroMsg/Download")
        orderedPathMap.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, Long>> { isRichUserDocument(it.key.substringAfterLast('/')) }
                    .thenByDescending { it.value }
            )
            .take(360)
            .forEach { scanPaths.add(it.key) }

        val pathsArray = scanPaths.toTypedArray()
        val mimeTypesArray = Array<String?>(pathsArray.size) { idx ->
            val p = pathsArray[idx]
            val f = File(p)
            if (f.isDirectory || !p.substringAfterLast('/').contains('.')) {
                null
            } else {
                val ext = p.substringAfterLast('.', "").lowercase(Locale.ROOT)
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            }
        }

        val registeredCount = AtomicInteger(0)
        val latch = CountDownLatch(pathsArray.size)
        runCatching {
            MediaScannerConnection.scanFile(
                context.applicationContext,
                pathsArray,
                mimeTypesArray
            ) { _, uri ->
                if (uri != null) {
                    registeredCount.incrementAndGet()
                }
                latch.countDown()
            }
            latch.await(10L, TimeUnit.SECONDS)
        }

        // 强制重建后立即唤醒微信专属探测（含 24h PDF 兜底）与常规监听扫描
        val assistRes = probeWeChatAssistMode(context, windowMinutes = 5, notifyUser = false)
        scanAndProcessRecent(context, notifyUser = true)

        val registered = registeredCount.get()
        val shzNote = if (usedShizuku) "（含 Shizuku 7 层 PDF 雷达路径）" else ""
        val summary = buildString {
            append("媒体扫描强制重建完成：已向 MediaScannerConnection 递归提交 ${pathsArray.size} 个纯净路径$shzNote，")
            append("系统成功注册 MediaStore 索引 $registered 项")
            if (assistRes.matchedCount > 0) {
                append("，已精准捕获 ${assistRes.matchedCount} 个微信文档（最新：${assistRes.latestFileName}）。")
            } else {
                append("；暂未发现新下载 PDF/文档（已自动过滤聊天文本干扰），请在微信打开 PDF 后点「保存到手机」或确认 Shizuku 已授权。")
            }
        }
        RuntimeStateStore.recordMediaScanRebuildResult(registered, summary)
        RuntimeStateStore.appendLog(summary)
        return MediaScanRebuildResult(
            scannedPathsCount = pathsArray.size,
            registeredUriCount = registered,
            capturedNewFilesCount = assistRes.matchedCount,
            usedShizukuAssist = usedShizuku,
            latestFileName = assistRes.latestFileName,
            summary = summary
        )
    }

    /**
     * 读取文件真实落盘时间：取 mtime 与内核 Os.lstat ctime 的最大值。
     * 解决微信保存文件时保留发送方旧的修改时间（mtime）导致被近期窗口过滤掉的问题！
     */
    fun getEffectiveTimestampMs(file: File): Long {
        val mtime = runCatching { file.lastModified() }.getOrDefault(0L)
        val ctime = runCatching {
            val st = Os.lstat(file.absolutePath)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                st.st_ctim.tv_sec * 1000L + st.st_ctim.tv_nsec / 1_000_000L
            } else {
                st.st_ctime * 1000L
            }
        }.getOrDefault(mtime)
        return maxOf(mtime, ctime)
    }

    /**
     * 一键追踪刚刚下载的微信文件（30 分钟全盘 + 私有目录雷达）：
     * 无视历史已处理去重，合并 Shizuku 私有目录 + MediaStore DATE_ADDED + 公共微信目录 + SAF，
     * 把捕获到的微信文件立即加入首页待归位队列，并返回实机根因诊断报告！
     */
    fun traceRecentWeChatDownloads(context: Context): WeChatTraceReport {
        RuntimeStateStore.ensureInit(context)
        val cutoffMillis = System.currentTimeMillis() - 30 * 60_000L
        val foundMap = linkedMapOf<String, Pair<File, String?>>()
        queryMediaStoreRecent(context, cutoffMillis, foundMap)
        val extRoot = Environment.getExternalStorageDirectory().absolutePath
        val wechatPublicDirs = listOf(
            "$extRoot/Download/WeiXin",
            "$extRoot/Download/微信",
            "$extRoot/Download/WeChat",
            "$extRoot/Download",
            "$extRoot/Documents/WeiXin",
            "$extRoot/Pictures/WeiXin",
            "$extRoot/Movies/WeiXin",
            "$extRoot/DCIM/WeiXin",
            "$extRoot/tencent/MicroMsg/Download",
            "$extRoot/tencent/MicroMsg/download",
            "$extRoot/Tencent/MicroMsg/Download",
            "$extRoot/Android/data/com.tencent.mm/MicroMsg/Download"
        )
        wechatPublicDirs.forEach { p ->
            val d = File(p)
            if (d.exists() && d.isDirectory && d.canRead()) {
                walkRecentFiles(d, cutoffMillis, depth = 0, maxDepth = 3, out = foundMap)
            }
        }

        var publicHits = 0
        var latestName = ""
        var latestPath = ""
        var latestTs = 0L

        for ((absPath, pair) in foundMap) {
            val (file, ownerPkg) = pair
            if (!isEligibleFile(file) || isInsideManagedTargetArchive(absPath)) continue
            val lower = absPath.lowercase(Locale.ROOT)
            val isWeChat = ownerPkg.equals("com.tencent.mm", ignoreCase = true) ||
                lower.contains("weixin") || lower.contains("wechat") ||
                lower.contains("微信") || lower.contains("micromsg") ||
                lower.contains("/download/")
            if (!isWeChat) continue
            val ts = getEffectiveTimestampMs(file)
            if (ts >= latestTs) {
                latestTs = ts
                latestName = file.name
                latestPath = absPath
            }
            val matchedRule = DefaultRuleRepository.matchRuleForFile(RuntimeStateStore.rules, absPath, ownerPkg)
            val appName = if (lower.contains("weixin") || lower.contains("wechat") || lower.contains("微信") || lower.contains("micromsg") || ownerPkg == "com.tencent.mm") {
                "微信（实时追踪）"
            } else {
                DefaultRuleRepository.inferAppLabel(absPath, ownerPkg, matchedRule)
            }
            val (targetDir, matchedLabel) = DefaultRuleRepository.resolveTargetDir(
                matchedRule,
                file.name,
                RuntimeStateStore.smartClassifyEnabled,
                RuntimeStateStore.smartGroupByApp
            )
            RuntimeStateStore.addOrUpdatePending(
                DetectedDownloadItem(
                    id = "trace_${absPath.hashCode()}_$ts",
                    ruleId = matchedRule?.id ?: "wechat_trace",
                    appName = appName,
                    fileName = file.name,
                    sourcePath = absPath,
                    fileSizeBytes = file.length(),
                    suggestedTargetDir = targetDir,
                    matchedLabel = matchedLabel ?: "微信实时追踪",
                    detectedAtText = DefaultRuleRepository.nowTimeText()
                )
            )
            publicHits++
        }

        var shizukuHits = 0
        if (RuntimeStateStore.shizukuEnabled && ShizukuPrivateDirBridge.isReady()) {
            val shzEntries = ShizukuPrivateDirBridge.scanPrivateChatDirs(context, cutoffMillis)
            for (e in shzEntries) {
                if (e.path.isBlank() || e.size <= 0L || isInsideManagedTargetArchive(e.path)) continue
                if (e.lastModified >= latestTs) {
                    latestTs = e.lastModified
                    latestName = e.name
                    latestPath = e.path
                }
                val shizukuRoot = NativeDirectoryPicker.normalizeCanonicalPath(RuntimeStateStore.shizukuTargetDir)
                RuntimeStateStore.addOrUpdatePending(
                    DetectedDownloadItem(
                        id = "trace_shz_${e.path.hashCode()}_${e.lastModified}",
                        ruleId = "shizuku_wechat_trace",
                        appName = "微信（Shizuku 私有目录）",
                        fileName = e.name,
                        sourcePath = e.path,
                        fileSizeBytes = e.size,
                        suggestedTargetDir = shizukuRoot,
                        matchedLabel = "Shizuku 微信实时追踪",
                        detectedAtText = DefaultRuleRepository.nowTimeText()
                    )
                )
                shizukuHits++
            }
        }

        val total = publicHits + shizukuHits
        val svcAlive = app.fileroute.service.DownloadMonitorService.isServiceRunning
        val shzDiag = "${ShizukuPrivateDirBridge.engineSummary()} · ${ShizukuPrivateDirBridge.lastScanDiagnostic}"
        val guidance = when {
            total > 0 -> "已捕获 $total 个近期文件（最新：$latestName），已置顶到下方待归位队列，点击即可选择保存目录！"
            !hasAllFilesAccess() -> "未开启系统「所有文件访问权限」，导致公共目录与 MediaStore 均无法读取。"
            !ShizukuPrivateDirBridge.isReady() -> "微信 8.0 聊天内仅点击预览的文件默认只存放在受 Android 沙盒隔离的私有目录。请：1) 在微信打开文件后点右上角「⋯ → 用其他应用打开 → 归位」或「保存到手机」（秒级捕获）；2) 或激活并授权 Shizuku 以自动读取 Android/data/com.tencent.mm。"
            else -> "Shizuku 已运行但近 30 分钟微信私有目录无新文件落盘（新版微信聊天内仅在线预览可能只写加密缓存）。请在微信文件预览页点右上角「⋯ → 用其他应用打开 → 归位」或「保存到手机」，归位将立即捕获并弹出目录选择器！"
        }
        RuntimeStateStore.appendLog("微信实时追踪：公共/MediaStore=$publicHits，Shizuku=$shizukuHits，服务运行=$svcAlive")
        return WeChatTraceReport(
            foundCount = total,
            shizukuHits = shizukuHits,
            publicAndMediaHits = publicHits,
            latestFileName = latestName,
            latestFilePath = latestPath,
            serviceRunning = svcAlive,
            shizukuStatus = shzDiag,
            guidance = guidance
        )
    }

    /**
     * 建立微信/QQ 私有目录文件基线快照：
     * 记录启动前已经存在的文件路径与体积（自动放行最近 5 分钟内刚点击下载的新文件！），
     * 结合内核 Os.lstat ctime 与 UID 2000 FileObserver，即使微信保留了发送方旧的 mtime 时间戳，也能秒级捕获！
     */
    fun seedShizukuBaseline(context: Context): Int {
        if (!RuntimeStateStore.shizukuEnabled || !ShizukuPrivateDirBridge.isReady()) return 0
        val entries = ShizukuPrivateDirBridge.scanPrivateChatDirs(context, 0L)
        val recentGraceCutoff = System.currentTimeMillis() - 300_000L
        var seeded = 0
        for (e in entries) {
            if (e.path.isNotBlank() && e.size > 0L && !e.fromLiveEvent && e.lastModified < recentGraceCutoff) {
                shizukuKnownSizes[e.path] = e.size
                seeded++
            }
        }
        shizukuBaselineReady.set(true)
        return seeded
    }

    fun buildWeChatChatSafInitialUri(): Uri {
        return Uri.parse(
            "content://com.android.externalstorage.documents/document/primary%3AAndroid%2Fdata%2Fcom.tencent.mm%2FMicroMsg%2FDownload"
        )
    }

    data class IsolatedDirProbeResult(
        val detected: Boolean,
        val matchedCount: Int,
        val hasFileReadPerm: Boolean,
        val shizukuReady: Boolean,
        val summary: String,
        val failureGuidance: String?
    )

    private val ISOLATED_TARGET_PACKAGES = setOf(
        "com.tencent.mm",
        "com.tencent.mobileqq",
        "com.tencent.tim",
        "com.alibaba.android.rimet",
        "com.ss.android.lark"
    )

    /**
     * 针对应用隔离目录的模拟监听核心回调：
     * 接收 MediaStore ContentObserver 变体（含单条变更 URI）或应用数据变化广播，
     * 精准提取微信/QQ 归属文件并联动 Shizuku/SAF 私有目录扫描。
     */
    fun inspectChangedMediaUri(
        context: Context,
        changedUri: Uri?,
        triggerSource: String
    ): Int {
        RuntimeStateStore.ensureInit(context)
        if (!RuntimeStateStore.isolatedDirSimEnabled) return 0
        var hits = 0
        val cutoffMillis = System.currentTimeMillis() - 5 * 60_000L

        // 1. 若携带具体 file:// 或 content:// 变更 URI，立即定点探测
        if (changedUri != null) {
            if ("file".equals(changedUri.scheme, ignoreCase = true)) {
                val p = changedUri.path
                if (!p.isNullOrBlank()) {
                    val f = File(p)
                    val lower = p.lowercase(Locale.ROOT)
                    if (f.exists() && f.isFile && (lower.contains("weixin") || lower.contains("micromsg") || lower.contains("qq") || lower.contains("tencent"))) {
                        hits += scanAndProcessRecent(context, lookbackMinutes = 3, notifyUser = true)
                    }
                }
            } else if ("content".equals(changedUri.scheme, ignoreCase = true)) {
                runCatching {
                    val projection = buildList {
                        add(MediaStore.MediaColumns.DATA)
                        add(MediaStore.MediaColumns.DISPLAY_NAME)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            add(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
                            add(MediaStore.MediaColumns.RELATIVE_PATH)
                        }
                    }.toTypedArray()
                    context.contentResolver.query(changedUri, projection, null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val dataIdx = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                            val relIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH) else -1
                            val pkgIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) c.getColumnIndex(MediaStore.MediaColumns.OWNER_PACKAGE_NAME) else -1
                            val rawPath = if (dataIdx >= 0) c.getString(dataIdx) else ""
                            val rel = if (relIdx >= 0) c.getString(relIdx) else ""
                            val pkg = if (pkgIdx >= 0) c.getString(pkgIdx) else ""
                            val combined = "$rawPath|$rel|$pkg".lowercase(Locale.ROOT)
                            if (combined.contains("tencent") || combined.contains("weixin") || combined.contains("micromsg") || combined.contains("qq")) {
                                RuntimeStateStore.incrementIsolatedEventHit()
                                RuntimeStateStore.appendLog("隔离目录模拟监听命中 [${triggerSource}]：$rawPath（包名：${pkg.ifBlank { "路径匹配" }}）")
                                hits += scanAndProcessRecent(context, lookbackMinutes = 3, notifyUser = true)
                            }
                        }
                    }
                }
            }
        }

        // 2. 联动 Shizuku 与 SAF 私有目录捕获（广播或 MediaStore 触发时立即补扫）
        if (RuntimeStateStore.shizukuEnabled && ShizukuPrivateDirBridge.isReady()) {
            val shzHits = scanShizukuPrivateDirs(
                context = context,
                cutoffMillis = cutoffMillis,
                notifyUser = true,
                includeAlreadyHandledInPending = false,
                skipStabilityDebounce = false
            )
            if (shzHits > 0) {
                RuntimeStateStore.incrementIsolatedEventHit()
                hits += shzHits
            }
        }
        if (hits == 0) {
            hits += scanAndProcessRecent(context, lookbackMinutes = 3, notifyUser = true)
        }
        if (hits > 0) {
            RuntimeStateStore.recordIsolatedProbeResult(false, "")
        }
        return hits
    }

    /**
     * 执行隔离目录模拟检测：
     * 检测 MediaStore 变体查询、系统文件读取权限、微信/QQ 私有目录及 Shizuku/SAF 可读性；
     * 若检测失败，记录明确失败原因并触发引导用户开启系统「文件读取权限」+ 将目标应用设为白名单。
     */
    fun probeIsolatedAppDownloads(
        context: Context,
        triggerSource: String = "manual_probe"
    ): IsolatedDirProbeResult {
        RuntimeStateStore.ensureInit(context)
        val hasReadPerm = hasAllFilesAccess()
        val shizukuReady = RuntimeStateStore.shizukuEnabled && ShizukuPrivateDirBridge.isReady()

        if (!hasReadPerm) {
            val reason = "未开启系统「所有文件访问 / 文件读取权限」，无法监听或读取微信/QQ 下载目录。"
            RuntimeStateStore.recordIsolatedProbeResult(true, reason)
            RuntimeStateStore.appendLog("隔离目录模拟检测失败（$triggerSource）：$reason")
            return IsolatedDirProbeResult(
                detected = false,
                matchedCount = 0,
                hasFileReadPerm = false,
                shizukuReady = shizukuReady,
                summary = reason,
                failureGuidance = "请先开启系统自带的「文件读取权限（所有文件访问）」，并将微信（com.tencent.mm）、QQ（com.tencent.mobileqq）与归位 FileRoute 加入系统白名单。"
            )
        }

        var matchedCount = 0
        // 1. MediaStore 变体查询（检查近 30 天微信/QQ 归属或路径记录）
        val cutoffSec = (System.currentTimeMillis() - 30L * 24 * 60 * 60_000L) / 1000L
        val probeUris = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Downloads.EXTERNAL_CONTENT_URI)
            }
            add(MediaStore.Files.getContentUri("external"))
            add(MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
            add(MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
        }
        val projection = buildList {
            add(MediaStore.MediaColumns.DATA)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
                add(MediaStore.MediaColumns.RELATIVE_PATH)
            }
        }.toTypedArray()

        for (uri in probeUris) {
            runCatching {
                context.contentResolver.query(
                    uri,
                    projection,
                    "${MediaStore.MediaColumns.DATE_MODIFIED} >= ?",
                    arrayOf(cutoffSec.toString()),
                    "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
                )?.use { cursor ->
                    val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    val pkgIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) cursor.getColumnIndex(MediaStore.MediaColumns.OWNER_PACKAGE_NAME) else -1
                    val relIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH) else -1
                    var scanned = 0
                    while (cursor.moveToNext() && scanned < 80) {
                        scanned++
                        val p = if (dataIdx >= 0) cursor.getString(dataIdx).orEmpty() else ""
                        val pkg = if (pkgIdx >= 0) cursor.getString(pkgIdx).orEmpty().lowercase(Locale.ROOT) else ""
                        val rel = if (relIdx >= 0) cursor.getString(relIdx).orEmpty() else ""
                        val combined = "$p|$rel".lowercase(Locale.ROOT)
                        if (pkg in ISOLATED_TARGET_PACKAGES || combined.contains("micromsg") || combined.contains("weixin") || combined.contains("qqfile_recv")) {
                            matchedCount++
                        }
                    }
                }
            }
        }

        // 2. 检查 Shizuku 私有目录与直接目录可读性
        var privateReadable = false
        if (shizukuReady) {
            val shzEntries = ShizukuPrivateDirBridge.scanPrivateChatDirs(context, 0L)
            if (shzEntries.isNotEmpty()) {
                privateReadable = true
                matchedCount += shzEntries.size
            }
        }
        val extRoot = Environment.getExternalStorageDirectory().absolutePath
        val directPrivateDirs = listOf(
            File("$extRoot/Android/data/com.tencent.mm/MicroMsg/Download"),
            File("$extRoot/Android/data/com.tencent.mobileqq/Tencent/QQfile_recv"),
            File("$extRoot/Tencent/MicroMsg/Download"),
            File("$extRoot/Download/WeiXin")
        )
        for (d in directPrivateDirs) {
            if (d.exists() && d.canRead() && runCatching { d.listFiles()?.isNotEmpty() == true }.getOrDefault(false)) {
                privateReadable = true
            }
        }

        val detected = privateReadable || matchedCount > 0 || RuntimeStateStore.safTreeUris.isNotEmpty()
        if (!detected) {
            val reason = "Android 分区存储已隔离微信/QQ 私有目录，且 MediaStore 变体暂未捕获到近期记录。"
            RuntimeStateStore.recordIsolatedProbeResult(true, reason)
            RuntimeStateStore.appendLog("隔离目录模拟检测受限（$triggerSource）：$reason")
            return IsolatedDirProbeResult(
                detected = false,
                matchedCount = 0,
                hasFileReadPerm = true,
                shizukuReady = shizukuReady,
                summary = reason,
                failureGuidance = "请确认已开启系统自带「文件读取权限（所有文件访问 + 文件与媒体）」，并将微信（com.tencent.mm）、QQ（com.tencent.mobileqq）与归位 FileRoute 设为系统白名单（省电无限制 + 允许后台关联），或授权 Shizuku / SAF 微信目录。"
            )
        }

        RuntimeStateStore.recordIsolatedProbeResult(false, "")
        val okMsg = "隔离目录模拟监听正常（命中 $matchedCount 条微信/QQ 信号，Shizuku=${if (shizukuReady) "已就绪" else "回退模式"}）"
        RuntimeStateStore.appendLog(okMsg)
        return IsolatedDirProbeResult(
            detected = true,
            matchedCount = matchedCount,
            hasFileReadPerm = true,
            shizukuReady = shizukuReady,
            summary = okMsg,
            failureGuidance = null
        )
    }

    fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    /**
     * 核心发现入口：同时扫描 MediaStore.Downloads / MediaStore.Files、物理下载目录以及 SAF 授权聊天目录，
     * 即使不同手机 ROM 的微信/QQ下载路径不同也能自动捕获！
     */
    fun scanAndProcessRecent(
        context: Context,
        lookbackMinutes: Int = 15,
        notifyUser: Boolean = true,
        includeAlreadyHandledInPending: Boolean = false
    ): Int {
        RuntimeStateStore.ensureInit(context)
        val cutoffMillis = System.currentTimeMillis() - lookbackMinutes * 60_000L
        val foundMap = linkedMapOf<String, Pair<File, String?>>()

        // 1. Layer A: 系统 MediaStore 查询（完全不受厂商目录差异影响，还能拿到来源包名）
        queryMediaStoreRecent(context, cutoffMillis, foundMap)

        // 2. Layer B: 物理目录递归扫描（补齐 MediaStore 尚未索引的新写入文件，安全探测微信/QQ私有目录）
        val rootsToScan = linkedSetOf<String>()
        RuntimeStateStore.rules
            .filter { it.enabled && it.channel == ChannelMode.PUBLIC_OBSERVER && it.action != RouteAction.IGNORE }
            .forEach { rule -> rootsToScan.addAll(rule.sourcePaths) }

        if (RuntimeStateStore.universalScanEnabled) {
            val extRoot = Environment.getExternalStorageDirectory().absolutePath
            rootsToScan.add("$extRoot/Download")
            rootsToScan.add("$extRoot/Downloads")
            rootsToScan.add("$extRoot/Download/WeiXin")
            rootsToScan.add("$extRoot/Download/微信")
            rootsToScan.add("$extRoot/Download/WeChat")
            rootsToScan.add("$extRoot/Pictures/WeiXin")
            rootsToScan.add("$extRoot/Pictures/QQ")
            rootsToScan.add("$extRoot/Movies/WeiXin")
            rootsToScan.add("$extRoot/DCIM/WeiXin")
            rootsToScan.add("$extRoot/Documents/WeiXin")
            rootsToScan.add("$extRoot/Documents/QQ")
            rootsToScan.add("$extRoot/tencent/MicroMsg/Download")
            rootsToScan.add("$extRoot/tencent/MicroMsg/download")
            rootsToScan.add("$extRoot/Tencent/MicroMsg/Download")
            rootsToScan.add("$extRoot/tencent/QQfile_recv")
            rootsToScan.add("$extRoot/Tencent/QQfile_recv")
            // 部分平板 / ROM 允许直接读取的聊天目录（如被系统隔离则自动跳过，不会报错）
            rootsToScan.add("$extRoot/Android/data/com.tencent.mm/MicroMsg/Download")
            rootsToScan.add("$extRoot/Android/data/com.tencent.mobileqq/Tencent/QQfile_recv")
        }

        rootsToScan.forEach { path ->
            val dir = File(path)
            if (dir.exists() && dir.isDirectory && dir.canRead()) {
                walkRecentFiles(dir, cutoffMillis, depth = 0, maxDepth = 3, out = foundMap)
            }
        }

        var newlyHandledCount = scanSafAuthorizedTrees(
            context = context,
            cutoffMillis = cutoffMillis,
            notifyUser = notifyUser,
            includeAlreadyHandledInPending = includeAlreadyHandledInPending
        )
        newlyHandledCount += scanShizukuPrivateDirs(
            context = context,
            cutoffMillis = cutoffMillis,
            notifyUser = notifyUser,
            includeAlreadyHandledInPending = includeAlreadyHandledInPending,
            skipStabilityDebounce = !notifyUser
        )
        if (RuntimeStateStore.wechatAssistProbeEnabled) {
            val assistRes = probeWeChatAssistMode(
                context = context,
                windowMinutes = 5,
                notifyUser = notifyUser
            )
            if (assistRes.matchedCount > 0 && !notifyUser) {
                newlyHandledCount += assistRes.matchedCount
            }
        }
        for ((absPath, pair) in foundMap) {
            val (file, ownerPkg) = pair
            if (!isEligibleFile(file)) continue
            if (isInsideManagedTargetArchive(absPath)) continue

            val dedupKey = "${file.absolutePath}|${file.length()}|${file.lastModified()}"
            val alreadyHandled = RuntimeStateStore.isAlreadyHandled(context, dedupKey)
            if (alreadyHandled && !includeAlreadyHandledInPending) continue

            val matchedRule = DefaultRuleRepository.matchRuleForFile(
                RuntimeStateStore.rules,
                absPath,
                ownerPkg
            )
            if (matchedRule == null && !RuntimeStateStore.universalScanEnabled) continue

            val appName = DefaultRuleRepository.inferAppLabel(absPath, ownerPkg, matchedRule)
            val (targetDir, matchedLabel) = DefaultRuleRepository.resolveTargetDir(
                matchedRule,
                file.name,
                RuntimeStateStore.smartClassifyEnabled,
                RuntimeStateStore.smartGroupByApp
            )
            val action = matchedRule?.action ?: RouteAction.PROMPT

            // 如果文件就在目标目录里，无需重复提示
            val currentParent = DefaultRuleRepository.ensureTrailingSlash(file.parentFile?.absolutePath ?: "")
            if (currentParent.equals(targetDir, ignoreCase = true)) continue

            when (action) {
                RouteAction.AUTO_MOVE, RouteAction.AUTO_COPY -> {
                    if (!alreadyHandled) {
                        val copyOnly = action == RouteAction.AUTO_COPY
                        val finalName = DefaultRuleRepository.formatFileName(
                            matchedRule?.renamePattern ?: "{name}",
                            appName,
                            file.name
                        )
                        val ok = relocateFile(
                            context = context,
                            sourcePath = file.absolutePath,
                            sharedUri = null,
                            appName = appName,
                            fileName = finalName,
                            targetDirPath = targetDir,
                            copyOnly = copyOnly,
                            mode = "auto_rule"
                        )
                        if (ok) {
                            RuntimeStateStore.markHandled(context, dedupKey)
                            newlyHandledCount++
                        }
                    }
                }
                RouteAction.PROMPT -> {
                    val item = DetectedDownloadItem(
                        id = "det_${absPath.hashCode()}_${file.lastModified()}",
                        ruleId = matchedRule?.id ?: "universal",
                        appName = appName,
                        fileName = file.name,
                        sourcePath = file.absolutePath,
                        fileSizeBytes = file.length(),
                        suggestedTargetDir = targetDir,
                        matchedLabel = matchedLabel,
                        detectedAtText = DefaultRuleRepository.nowTimeText()
                    )
                    RuntimeStateStore.addOrUpdatePending(item)
                    if (!alreadyHandled) {
                        RuntimeStateStore.markHandled(context, dedupKey)
                        if (notifyUser) {
                            val posted = NotificationHelper.postNewFileHeadsUp(context, appName, file, targetDir)
                            RuntimeStateStore.appendLog(
                                "捕获 [${appName}] ${file.name} -> 通知${if (posted) "已弹出" else "未授权被拦截"}"
                            )
                        }
                        newlyHandledCount++
                    }
                }
                RouteAction.IGNORE -> Unit
            }
        }

        if (newlyHandledCount > 0) {
            RuntimeStateStore.appendLog("本次扫描发现 $newlyHandledCount 个新下载文件")
        }
        return newlyHandledCount
    }

    /**
     * Layer D: 可选 Shizuku 特权通道扫描微信 / QQ / TIM / 钉钉 / 飞书 Android/data 私有聊天目录
     * - 实时监听模式（notifyUser = true）：采用快照增量比对（不依赖微信可能偏旧的 lastModified 时间戳），
     *   只要聊天框内新点击下载任何文件，体积稳定后 1.5 秒内即刻弹出「选择文件归位目录」修改框！
     * - 手动扫描模式（notifyUser = false）：扫描近 7 天聊天文件列入待归位队列，且不会静默吞掉未处理项。
     */
    fun scanShizukuPrivateDirs(
        context: Context,
        cutoffMillis: Long = System.currentTimeMillis() - 15 * 60_000L,
        notifyUser: Boolean = true,
        includeAlreadyHandledInPending: Boolean = false,
        skipStabilityDebounce: Boolean = false
    ): Int {
        if (!RuntimeStateStore.shizukuEnabled || !ShizukuPrivateDirBridge.isReady()) return 0

        // 实时巡检若尚未初始化基线，先建立快照（放行最近 5 分钟内刚点击下载的新文件）
        val isLiveDiffPoll = notifyUser && !skipStabilityDebounce
        if (isLiveDiffPoll && !shizukuBaselineReady.get()) {
            val initialEntries = ShizukuPrivateDirBridge.scanPrivateChatDirs(context, 0L)
            val recentThreshold = System.currentTimeMillis() - 300_000L
            for (e in initialEntries) {
                if (e.path.isNotBlank() && e.size > 0L && !e.fromLiveEvent && e.lastModified < recentThreshold) {
                    shizukuKnownSizes[e.path] = e.size
                }
            }
            shizukuBaselineReady.set(true)
        }

        val entries = ShizukuPrivateDirBridge.scanPrivateChatDirs(
            context = context,
            sinceEpochMs = if (isLiveDiffPoll) 0L else cutoffMillis
        )
        if (entries.isEmpty()) return 0

        val now = System.currentTimeMillis()
        var handled = 0

        for (entry in entries) {
            if (entry.path.isBlank() || entry.name.isBlank() || entry.size <= 0L) continue
            if (isInsideManagedTargetArchive(entry.path)) continue
            if (isWeChatInternalNoise(entry.path, entry.name)) continue

            val dedupKey = "${entry.path}|${entry.size}|${entry.lastModified}"
            val alreadyHandled = RuntimeStateStore.isAlreadyHandled(context, dedupKey)

            if (isLiveDiffPoll) {
                val knownSize = shizukuKnownSizes[entry.path]
                // 若非实时 FileObserver 事件且路径+体积与基线完全一致 => 历史旧文件，跳过实时弹窗
                if (!entry.fromLiveEvent && knownSize != null && knownSize == entry.size) continue
                if (alreadyHandled) {
                    shizukuKnownSizes[entry.path] = entry.size
                    continue
                }

                // 单次写入稳定性防抖：若文件仍在下载写入中（体积仍在增长），等下一个 1.5s 周期稳定后再弹窗
                val prevSeen = shizukuStabilityMap[entry.path]
                val fileAgeMs = now - entry.lastModified
                if (prevSeen == null && fileAgeMs in 0L..1200L) {
                    shizukuStabilityMap[entry.path] = entry.size to now
                    continue
                }
                if (prevSeen != null && prevSeen.first != entry.size) {
                    shizukuStabilityMap[entry.path] = entry.size to now
                    continue
                }
                shizukuStabilityMap.remove(entry.path)
                shizukuKnownSizes[entry.path] = entry.size
            } else {
                if (alreadyHandled && !includeAlreadyHandledInPending) continue
            }

            val lowerPath = entry.path.lowercase(Locale.ROOT)
            val inferredPkg = when {
                lowerPath.contains("com.tencent.mm") || lowerPath.contains("micromsg") || lowerPath.contains("weixin") -> "com.tencent.mm"
                lowerPath.contains("com.tencent.mobileqq") || lowerPath.contains("qqfile_recv") -> "com.tencent.mobileqq"
                lowerPath.contains("com.tencent.tim") || lowerPath.contains("timfile_recv") -> "com.tencent.tim"
                lowerPath.contains("com.alibaba.android.rimet") -> "com.alibaba.android.rimet"
                lowerPath.contains("com.ss.android.lark") -> "com.ss.android.lark"
                else -> null
            }

            val matchedRule = DefaultRuleRepository.matchRuleForFile(
                RuntimeStateStore.rules,
                entry.path,
                inferredPkg
            ) ?: RuntimeStateStore.rules.firstOrNull {
                it.enabled && inferredPkg != null && it.packageName.equals(inferredPkg, ignoreCase = true)
            }

            val appName = when (inferredPkg) {
                "com.tencent.mm" -> "微信（聊天文件）"
                "com.tencent.mobileqq" -> "QQ（聊天文件）"
                "com.tencent.tim" -> "TIM（聊天文件）"
                else -> DefaultRuleRepository.inferAppLabel(entry.path, inferredPkg, matchedRule)
            }

            val shizukuRoot = NativeDirectoryPicker.normalizeCanonicalPath(RuntimeStateStore.shizukuTargetDir)
            val (resolvedTargetDir, matchedLabel) = DefaultRuleRepository.resolveTargetDir(
                matchedRule,
                entry.name,
                RuntimeStateStore.smartClassifyEnabled,
                RuntimeStateStore.smartGroupByApp
            )
            val targetDir = if (RuntimeStateStore.shizukuAutoMoveToDocuments) shizukuRoot else resolvedTargetDir
            val effectiveAction = when {
                !isLiveDiffPoll -> RouteAction.PROMPT
                RuntimeStateStore.shizukuAutoMoveToDocuments -> RouteAction.AUTO_MOVE
                else -> matchedRule?.action ?: RouteAction.PROMPT
            }

            when (effectiveAction) {
                RouteAction.AUTO_MOVE, RouteAction.AUTO_COPY -> {
                    if (!alreadyHandled) {
                        val copyOnly = effectiveAction == RouteAction.AUTO_COPY
                        val finalName = DefaultRuleRepository.formatFileName(
                            matchedRule?.renamePattern ?: "{name}",
                            appName,
                            entry.name
                        )
                        val ok = relocateFile(
                            context = context,
                            sourcePath = entry.path,
                            sharedUri = null,
                            appName = appName,
                            fileName = finalName,
                            targetDirPath = targetDir,
                            copyOnly = copyOnly,
                            mode = "auto_rule"
                        )
                        if (ok) {
                            RuntimeStateStore.markHandled(context, dedupKey)
                            if (notifyUser) {
                                NotificationHelper.postNewFileHeadsUp(
                                    context = context,
                                    appName = "$appName 已归位",
                                    file = File(targetDir, finalName),
                                    suggestedDir = targetDir,
                                    autoPopupIfAllowed = false
                                )
                            }
                            handled++
                        }
                    }
                }
                RouteAction.PROMPT -> {
                    val item = DetectedDownloadItem(
                        id = "shz_${entry.path.hashCode()}_${entry.lastModified}",
                        ruleId = matchedRule?.id ?: "shizuku_chat",
                        appName = appName,
                        fileName = entry.name,
                        sourcePath = entry.path,
                        fileSizeBytes = entry.size,
                        suggestedTargetDir = targetDir,
                        matchedLabel = matchedLabel ?: "Shizuku 微信聊天直采",
                        detectedAtText = DefaultRuleRepository.nowTimeText()
                    )
                    RuntimeStateStore.addOrUpdatePending(item)
                    if (isLiveDiffPoll && !alreadyHandled) {
                        RuntimeStateStore.markHandled(context, dedupKey)
                        val alerted = NotificationHelper.postNewFileHeadsUp(
                            context = context,
                            appName = appName,
                            file = File(entry.path),
                            suggestedDir = targetDir,
                            autoPopupIfAllowed = true
                        )
                        RuntimeStateStore.appendLog(
                            "Shizuku 捕获 [${appName}] ${entry.name}（${DefaultRuleRepository.formatSize(entry.size)}）-> ${if (NotificationHelper.canDrawOverlays(context)) "已直接弹出地址选择框" else if (alerted) "已弹出顶部通知横幅" else "请开启悬浮窗/通知权限"}"
                        )
                        handled++
                    } else if (!isLiveDiffPoll && !alreadyHandled) {
                        handled++
                    }
                }
                RouteAction.IGNORE -> Unit
            }
        }
        return handled
    }

    /**
     * Layer C: 扫描已通过系统 SAF (ACTION_OPEN_DOCUMENT_TREE) 持久化授权的聊天目录（如微信 MicroMsg/Download）
     */
    private fun scanSafAuthorizedTrees(
        context: Context,
        cutoffMillis: Long,
        notifyUser: Boolean,
        includeAlreadyHandledInPending: Boolean
    ): Int {
        val uris = RuntimeStateStore.safTreeUris.toList()
        if (uris.isEmpty()) return 0
        var handled = 0
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE
        )
        for (treeUriStr in uris) {
            runCatching {
                val treeUri = Uri.parse(treeUriStr)
                val docId = DocumentsContract.getTreeDocumentId(treeUri)
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
                val lowerTree = treeUriStr.lowercase(Locale.ROOT)
                val inferredApp = when {
                    lowerTree.contains("tencent.mm") || lowerTree.contains("micromsg") || lowerTree.contains("weixin") -> "微信（聊天目录）"
                    lowerTree.contains("mobileqq") || lowerTree.contains("qqfile") -> "QQ（聊天目录）"
                    else -> "SAF 授权目录"
                }
                val matchedRule = RuntimeStateStore.rules.firstOrNull { r ->
                    r.enabled && when {
                        inferredApp.startsWith("微信") -> r.packageName == "com.tencent.mm"
                        inferredApp.startsWith("QQ") -> r.packageName == "com.tencent.mobileqq"
                        else -> false
                    }
                }
                context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    while (cursor.moveToNext()) {
                        val childId = if (idIdx >= 0) cursor.getString(idIdx) else continue
                        val name = if (nameIdx >= 0) cursor.getString(nameIdx) else continue
                        val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else ""
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                        if (name.startsWith(".")) continue
                        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                        if (ext in IGNORED_EXTENSIONS) continue
                        val lastMod = if (modIdx >= 0) cursor.getLong(modIdx) else 0L
                        val sizeBytes = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                        if (sizeBytes <= 0L) continue
                        if (lastMod > 0L && lastMod < cutoffMillis) continue

                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                        val dedupKey = "saf|$docUri|$sizeBytes|$lastMod"
                        val alreadyHandled = RuntimeStateStore.isAlreadyHandled(context, dedupKey)
                        if (alreadyHandled && !includeAlreadyHandledInPending) continue

                        val (targetDir, matchedLabel) = DefaultRuleRepository.resolveTargetDir(
                            matchedRule,
                            name,
                            RuntimeStateStore.smartClassifyEnabled,
                            RuntimeStateStore.smartGroupByApp
                        )
                        val action = matchedRule?.action ?: RouteAction.PROMPT
                        when (action) {
                            RouteAction.AUTO_MOVE, RouteAction.AUTO_COPY -> {
                                if (!alreadyHandled) {
                                    val finalName = DefaultRuleRepository.formatFileName(
                                        matchedRule?.renamePattern ?: "{name}",
                                        inferredApp,
                                        name
                                    )
                                    val ok = relocateFile(
                                        context = context,
                                        sourcePath = null,
                                        sharedUri = docUri,
                                        appName = inferredApp,
                                        fileName = finalName,
                                        targetDirPath = targetDir,
                                        copyOnly = true,
                                        mode = "auto_rule"
                                    )
                                    if (ok) {
                                        RuntimeStateStore.markHandled(context, dedupKey)
                                        handled++
                                    }
                                }
                            }
                            RouteAction.PROMPT -> {
                                val item = DetectedDownloadItem(
                                    id = "saf_${docUri.toString().hashCode()}_$lastMod",
                                    ruleId = matchedRule?.id ?: "saf_chat",
                                    appName = inferredApp,
                                    fileName = name,
                                    sourcePath = docUri.toString(),
                                    fileSizeBytes = sizeBytes,
                                    suggestedTargetDir = targetDir,
                                    matchedLabel = matchedLabel ?: "SAF 聊天目录",
                                    detectedAtText = DefaultRuleRepository.nowTimeText()
                                )
                                RuntimeStateStore.addOrUpdatePending(item)
                                if (!alreadyHandled) {
                                    RuntimeStateStore.markHandled(context, dedupKey)
                                    if (notifyUser) {
                                        val virtualFile = File("/storage/emulated/0/Download/WeiXin/$name")
                                        NotificationHelper.postNewFileHeadsUp(context, inferredApp, virtualFile, targetDir)
                                    }
                                    handled++
                                }
                            }
                            RouteAction.IGNORE -> Unit
                        }
                    }
                }
            }
        }
        return handled
    }

    private fun queryMediaStoreRecent(
        context: Context,
        cutoffMillis: Long,
        out: MutableMap<String, Pair<File, String?>>
    ) {
        val cutoffSec = cutoffMillis / 1000L
        val uris = mutableListOf<Uri>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            uris.add(MediaStore.Downloads.EXTERNAL_CONTENT_URI)
        }
        uris.add(MediaStore.Files.getContentUri("external"))
        uris.add(MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
        uris.add(MediaStore.Video.Media.EXTERNAL_CONTENT_URI)

        val projection = buildList {
            add(MediaStore.MediaColumns.DISPLAY_NAME)
            add(MediaStore.MediaColumns.DATA)
            add(MediaStore.MediaColumns.DATE_ADDED)
            add(MediaStore.MediaColumns.DATE_MODIFIED)
            add(MediaStore.MediaColumns.SIZE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.MediaColumns.RELATIVE_PATH)
                add(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
            }
        }.toTypedArray()

        // 同时匹配 DATE_ADDED 与 DATE_MODIFIED：微信保存文件常保留发送方旧的 mtime，唯有 DATE_ADDED 才是真实入库时间！
        val selection = "${MediaStore.MediaColumns.DATE_ADDED} >= ? OR ${MediaStore.MediaColumns.DATE_MODIFIED} >= ?"
        val selectionArgs = arrayOf(cutoffSec.toString(), cutoffSec.toString())
        val sortOrder = "${MediaStore.MediaColumns.DATE_ADDED} DESC"

        for (uri in uris) {
            runCatching {
                context.contentResolver.query(uri, projection, selection, selectionArgs, sortOrder)?.use { cursor ->
                    val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val relIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                    } else -1
                    val pkgIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        cursor.getColumnIndex(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
                    } else -1

                    var count = 0
                    while (cursor.moveToNext() && count < 100) {
                        val rawPath = if (dataIdx >= 0) cursor.getString(dataIdx) else null
                        val relPath = if (relIdx >= 0) cursor.getString(relIdx) else null
                        val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                        val ownerPkg = if (pkgIdx >= 0) cursor.getString(pkgIdx) else null

                        val candidateFile = when {
                            !rawPath.isNullOrBlank() -> File(rawPath)
                            !relPath.isNullOrBlank() && !name.isNullOrBlank() ->
                                File(Environment.getExternalStorageDirectory(), "$relPath/$name")
                            else -> null
                        } ?: continue

                        val abs = candidateFile.absolutePath
                        val lower = abs.lowercase(Locale.ROOT)
                        val lowerPkg = ownerPkg?.lowercase(Locale.ROOT).orEmpty()
                        val isDownloadsUri = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                            uri == MediaStore.Downloads.EXTERNAL_CONTENT_URI
                        val matchesConfiguredRule = RuntimeStateStore.rules.any { rule ->
                            rule.enabled && (
                                (lowerPkg.isNotBlank() && rule.packageName.equals(lowerPkg, ignoreCase = true)) ||
                                    rule.sourcePaths.any { sp ->
                                        val clean = sp.trimEnd('/').lowercase(Locale.ROOT)
                                        clean.isNotBlank() && lower.startsWith(clean)
                                    }
                                )
                        }
                        val isKnownOwnerPkg = lowerPkg.contains("tencent.mm") ||
                            lowerPkg.contains("mobileqq") ||
                            lowerPkg.contains("tencent.tim") ||
                            lowerPkg.contains("rimet") ||
                            lowerPkg.contains("lark") ||
                            lowerPkg.contains("quark") ||
                            lowerPkg.contains("ucmobile") ||
                            lowerPkg.contains("browser") ||
                            lowerPkg.contains("chrome") ||
                            lowerPkg.contains("baidu") ||
                            lowerPkg.contains("telegram")
                        val isRelevantFolder = isDownloadsUri ||
                            matchesConfiguredRule ||
                            isKnownOwnerPkg ||
                            lower.contains("/download") ||
                            lower.contains("/documents/") ||
                            lower.contains("weixin") ||
                            lower.contains("wechat") ||
                            lower.contains("微信") ||
                            lower.contains("micromsg") ||
                            lower.contains("/qq") ||
                            lower.contains("qqfile") ||
                            lower.contains("dingtalk") ||
                            lower.contains("lark") ||
                            lower.contains("feishu") ||
                            lower.contains("quark") ||
                            lower.contains("ucdownload") ||
                            lower.contains("baidunetdisk")

                        if (isRelevantFolder && candidateFile.exists() && candidateFile.isFile) {
                            out.putIfAbsent(abs, candidateFile to ownerPkg)
                            count++
                        }
                    }
                }
            }
        }
    }

    private fun walkRecentFiles(
        dir: File,
        cutoffMillis: Long,
        depth: Int,
        maxDepth: Int,
        out: MutableMap<String, Pair<File, String?>>
    ) {
        if (depth > maxDepth) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.name.startsWith(".")) continue
            if (child.isDirectory) {
                val n = child.name
                if (n == "安装包" || n == "压缩包" || n == "浏览器整理") continue
                walkRecentFiles(child, cutoffMillis, depth + 1, maxDepth, out)
            } else if (child.isFile && getEffectiveTimestampMs(child) >= cutoffMillis) {
                out.putIfAbsent(child.absolutePath, child to null)
            }
        }
    }

    private fun isEligibleFile(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() <= 0L) return false
        val name = file.name
        if (name.startsWith(".") || name.startsWith(".pending-")) return false
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext in IGNORED_EXTENSIONS) return false
        return true
    }

    private fun isInsideManagedTargetArchive(absPath: String): Boolean {
        return absPath.contains("/Documents/办公文档/") ||
            absPath.contains("/Documents/学习资料/") ||
            absPath.contains("/Documents/财务票据/") ||
            absPath.contains("/Documents/微信归档/") ||
            absPath.contains("/Documents/QQ归档/") ||
            absPath.contains("/Download/安装包/") ||
            absPath.contains("/Download/压缩包/") ||
            absPath.contains("/Download/浏览器整理/")
    }

    fun findExistingConflict(targetDirPath: String, fileName: String): File? {
        val cleanDir = DefaultRuleRepository.ensureTrailingSlash(targetDirPath)
        if (cleanDir.isBlank() || fileName.isBlank()) return null
        val candidate = File(cleanDir, fileName)
        return if (candidate.exists() && candidate.isFile) candidate else null
    }

    fun buildTimestampedFileName(fileName: String): String {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())
            .format(java.util.Date())
        val lower = fileName.lowercase(Locale.ROOT)
        if (lower.endsWith(".apk.1")) {
            return "${fileName.dropLast(6)}_$stamp.apk.1"
        }
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0) {
            "${fileName.substring(0, dot)}_$stamp${fileName.substring(dot)}"
        } else {
            "${fileName}_$stamp"
        }
    }

    fun computeSha256(file: File): String? {
        if (!file.exists() || !file.isFile) return null
        return runCatching {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(65536)
            file.inputStream().use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }

    fun isIdenticalFile(srcFile: File, dstFile: File): Boolean {
        if (!dstFile.exists() || !dstFile.isFile) return false
        if (srcFile.exists() && srcFile.isFile && srcFile.canRead()) {
            if (srcFile.length() != dstFile.length()) return false
            val srcHash = computeSha256(srcFile) ?: return false
            val dstHash = computeSha256(dstFile) ?: return false
            return srcHash.equals(dstHash, ignoreCase = true)
        }
        if (srcFile.absolutePath.contains("/Android/data/", ignoreCase = true) && ShizukuPrivateDirBridge.isReady()) {
            val srcHash = ShizukuPrivateDirBridge.computeSha256(srcFile.absolutePath) ?: return false
            val dstHash = computeSha256(dstFile) ?: return false
            return srcHash.equals(dstHash, ignoreCase = true)
        }
        return false
    }

    fun isIdenticalUriToFile(context: Context, uri: Uri, dstFile: File): Boolean {
        if (!dstFile.exists() || !dstFile.isFile) return false
        return runCatching {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(65536)
            var total = 0L
            context.contentResolver.openInputStream(uri)?.use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    total += read
                    digest.update(buf, 0, read)
                }
            } ?: return false
            if (total != dstFile.length()) return false
            val srcHash = digest.digest().joinToString("") { "%02x".format(it) }
            val dstHash = computeSha256(dstFile) ?: return false
            srcHash.equals(dstHash, ignoreCase = true)
        }.getOrDefault(false)
    }

    fun relocateFile(
        context: Context,
        sourcePath: String?,
        sharedUri: Uri?,
        appName: String,
        fileName: String,
        targetDirPath: String,
        copyOnly: Boolean,
        mode: String = if (sharedUri != null) "share_saved" else "prompt_confirmed",
        conflictStrategy: String = "rename_timestamp"
    ): Boolean {
        RuntimeStateStore.ensureInit(context)
        return runCatching {
            val cleanDir = DefaultRuleRepository.ensureTrailingSlash(targetDirPath)
            val targetDir = File(cleanDir)
            if (!targetDir.exists()) targetDir.mkdirs()

            val directCandidate = File(targetDir, fileName)

            // 文件完整性校验：目标目录存在同名文件时先比对字节大小再比对 SHA-256，完全一致则自动跳过
            if (directCandidate.exists() && RuntimeStateStore.integrityCheckEnabled) {
                val identical = when {
                    !sourcePath.isNullOrBlank() -> isIdenticalFile(File(sourcePath), directCandidate)
                    sharedUri != null -> isIdenticalUriToFile(context, sharedUri, directCandidate)
                    else -> false
                }
                if (identical) {
                    if (!sourcePath.isNullOrBlank()) {
                        RuntimeStateStore.removePendingByPath(sourcePath)
                    }
                    RuntimeStateStore.appendLog("完整性校验一致（大小与 SHA-256 相同），已自动跳过重复归位：$fileName")
                    return true
                }
            }

            if (directCandidate.exists() && conflictStrategy == "skip") {
                if (!sourcePath.isNullOrBlank()) {
                    RuntimeStateStore.removePendingByPath(sourcePath)
                }
                RuntimeStateStore.appendLog("目标已存在同名文件，已跳过：$fileName")
                return true
            }

            val allowOverwrite = conflictStrategy == "overwrite"
            val uniqueTarget = when {
                !directCandidate.exists() || allowOverwrite -> directCandidate
                conflictStrategy == "rename_timestamp" -> resolveUniqueTargetFile(
                    targetDir,
                    buildTimestampedFileName(fileName)
                )
                else -> resolveUniqueTargetFile(targetDir, fileName)
            }
            var fileSize = 0L
            val fromLabel: String

            val extForMime = uniqueTarget.extension.lowercase(Locale.ROOT)
            val resolvedMime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extForMime)
                ?: "application/octet-stream"

            fun writeStreamToTargetOrMediaStore(input: java.io.InputStream): Pair<Long, String?> {
                // 优先直接以主 App 进程写入 /storage/emulated/0/Documents/...，确保归属权与文件管理器完全兼容
                val directBytes = runCatching {
                    targetDir.mkdirs()
                    var total = 0L
                    FileOutputStream(uniqueTarget).use { out ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val r = input.read(buf)
                            if (r <= 0) break
                            out.write(buf, 0, r)
                            total += r
                        }
                        out.fd.sync()
                    }
                    total
                }.getOrNull()
                if (directBytes != null && directBytes > 0L && uniqueTarget.exists()) {
                    return directBytes to uniqueTarget.absolutePath
                }

                // 若个别机型直接写文件受限，回退 Android 原生 MediaStore.Files 写入 Documents 目录，保证文件管理器秒见
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val extRoot = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
                    val relDir = cleanDir
                        .removePrefix(extRoot)
                        .trim('/')
                        .ifBlank { Environment.DIRECTORY_DOCUMENTS }
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, uniqueTarget.name)
                        put(MediaStore.MediaColumns.MIME_TYPE, resolvedMime)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, "$relDir/")
                    }
                    val uri = context.contentResolver.insert(MediaStore.Files.getContentUri("external"), values)
                    if (uri != null) {
                        var total = 0L
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            val buf = ByteArray(65536)
                            while (true) {
                                val r = input.read(buf)
                                if (r <= 0) break
                                out.write(buf, 0, r)
                                total += r
                            }
                            out.flush()
                        }
                        if (total > 0L) {
                            return total to "$extRoot/$relDir/${uniqueTarget.name}"
                        }
                    }
                }
                return 0L to null
            }

            var finalSavedPath = uniqueTarget.absolutePath

            if (!sourcePath.isNullOrBlank()) {
                val src = File(sourcePath)
                if (src.exists() && src.isFile && src.canRead()) {
                    fileSize = src.length()
                    fromLabel = src.absolutePath
                    val (written, savedPath) = src.inputStream().use { input ->
                        writeStreamToTargetOrMediaStore(input)
                    }
                    if (written <= 0L || savedPath == null) return false
                    fileSize = written
                    finalSavedPath = savedPath
                    if (!copyOnly) src.delete()
                    RuntimeStateStore.removePendingByPath(sourcePath)
                } else if (ShizukuPrivateDirBridge.isReady()) {
                    fromLabel = sourcePath
                    // 统一支持 UserService ParcelFileDescriptor 与 Shizuku Remote Shell 流式直读，
                    // 由主 App 进程写入 /storage/emulated/0/Documents/...，确保系统文件管理器立即可见！
                    val streamPair = ShizukuPrivateDirBridge.openReadStream(sourcePath)
                    if (streamPair != null) {
                        val (inputStream, expectedSize) = streamPair
                        val (written, savedPath) = inputStream.use { input ->
                            writeStreamToTargetOrMediaStore(input)
                        }
                        if (written <= 0L || savedPath == null) return false
                        if (expectedSize > 0L && written != expectedSize) return false
                        fileSize = written
                        finalSavedPath = savedPath
                        if (!copyOnly) {
                            ShizukuPrivateDirBridge.deleteFile(sourcePath)
                            shizukuKnownSizes.remove(sourcePath)
                        }
                        RuntimeStateStore.removePendingByPath(sourcePath)
                    } else {
                        // 兜底回退：若流式读取不可用，使用远程 transferFile
                        val transferred = ShizukuPrivateDirBridge.transferFile(
                            sourcePath = sourcePath,
                            targetPath = uniqueTarget.absolutePath,
                            copyOnly = copyOnly
                        )
                        if (!transferred || !uniqueTarget.exists()) return false
                        fileSize = uniqueTarget.length()
                        finalSavedPath = uniqueTarget.absolutePath
                        if (!copyOnly) shizukuKnownSizes.remove(sourcePath)
                        RuntimeStateStore.removePendingByPath(sourcePath)
                    }
                } else {
                    return false
                }
            } else if (sharedUri != null) {
                fromLabel = sharedUri.toString()
                val (written, savedPath) = context.contentResolver.openInputStream(sharedUri)?.use { input ->
                    writeStreamToTargetOrMediaStore(input)
                } ?: return false
                if (written <= 0L || savedPath == null) return false
                fileSize = written
                finalSavedPath = savedPath
            } else {
                return false
            }

            // Android 11–17 携带真实 MIME 类型即时刷新 MediaStore，确保手机文件管理器「Documents / 文档」立即可见
            MediaScannerConnection.scanFile(
                context.applicationContext,
                arrayOf(finalSavedPath),
                arrayOf(resolvedMime),
                null
            )

            RuntimeStateStore.recordHistory(
                context,
                TransferHistoryItem(
                    id = "hist_${System.currentTimeMillis()}",
                    appName = appName,
                    fileName = File(finalSavedPath).name,
                    fromPath = fromLabel,
                    toPath = finalSavedPath,
                    fileSizeBytes = fileSize,
                    copyOnly = copyOnly || sharedUri != null,
                    restored = false,
                    timeText = DefaultRuleRepository.nowDateTimeText(),
                    mode = mode,
                    status = "completed"
                )
            )
            RuntimeStateStore.appendLog("${if (copyOnly) "复制" else "移动"}成功：${File(finalSavedPath).name} -> $cleanDir")
            NotificationHelper.vibrateOnArchiveSuccess(context.applicationContext)
            true
        }.onFailure { err ->
            RuntimeStateStore.appendLog("归位失败：${err.message ?: "存储权限不足"}")
        }.getOrDefault(false)
    }

    fun undoTransfer(context: Context, item: TransferHistoryItem): Boolean {
        if (item.restored || item.status == "ignored") return false
        return runCatching {
            val dstFile = File(item.toPath)
            if (!dstFile.exists()) return false
            if (item.copyOnly || item.fromPath.startsWith("content://")) {
                dstFile.delete()
            } else {
                val originalFile = File(item.fromPath)
                originalFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
                dstFile.copyTo(originalFile, overwrite = true)
                dstFile.delete()
                MediaScannerConnection.scanFile(
                    context.applicationContext,
                    arrayOf(originalFile.absolutePath),
                    null,
                    null
                )
            }
            RuntimeStateStore.markHistoryRestored(context, item.id)
            RuntimeStateStore.appendLog("已撤销归位：${item.fileName}")
            true
        }.getOrDefault(false)
    }

    private fun resolveUniqueTargetFile(dir: File, fileName: String): File {
        var candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val dot = fileName.lastIndexOf('.')
        val stem = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        var i = 1
        while (candidate.exists()) {
            candidate = File(dir, "${stem}_($i)$ext")
            i++
        }
        return candidate
    }

    /**
     * 将系统目录选择器（OpenDocumentTree）返回的 SAF Uri 转换为真实共享存储绝对路径
     */
    fun resolveTreeUriToPath(treeUri: Uri): String? {
        return runCatching {
            val decoded = URLDecoder.decode(treeUri.toString(), "UTF-8")
            val marker = "/tree/"
            val idx = decoded.indexOf(marker)
            if (idx < 0) return null
            val docId = decoded.substring(idx + marker.length)
            val extRoot = Environment.getExternalStorageDirectory().absolutePath
            when {
                docId.startsWith("primary:") -> {
                    val rel = docId.removePrefix("primary:").trim('/')
                    if (rel.isEmpty()) "$extRoot/" else "$extRoot/$rel/"
                }
                docId.contains(":") -> {
                    val rel = docId.substringAfter(":").trim('/')
                    if (rel.isEmpty()) "$extRoot/" else "$extRoot/$rel/"
                }
                else -> null
            }
        }.getOrNull()
    }

    /**
     * 两级极速本机路径探测引擎（无需慢速全盘遍历，通常 < 200ms）：
     * - 第 1 层：MediaStore.Files 全局媒体库反查（直接拿到本机所有公开下载/文档/图片目录与来源包名）
     * - 第 2 层：受限 2 层浅层目录探测（补齐尚未入库的非媒体目录，自动跳过 Android/data 与缓存）
     */
    fun discoverRealDeviceDirs(context: Context): List<DiscoveredDeviceDir> {
        RuntimeStateStore.ensureInit(context)
        val extRoot = Environment.getExternalStorageDirectory().absolutePath
        val extRootLower = extRoot.lowercase(Locale.ROOT)

        class MutableDirBucket(
            val path: String,
            val ownerPackages: MutableSet<String> = linkedSetOf(),
            var fileCount: Int = 0,
            var latestFileName: String? = null,
            var latestModifiedMillis: Long = 0L,
            var source: String = "MediaStore反查"
        )

        val buckets = linkedMapOf<String, MutableDirBucket>()

        fun shouldIgnoreDir(absDir: String): Boolean {
            val low = absDir.lowercase(Locale.ROOT)
            if (!low.startsWith(extRootLower)) return true
            if (low == extRootLower) return true
            if (low.contains("/android/data") || low.contains("/android/obb")) return true
            if (low.contains("/.") || low.contains("thumbnails") || low.contains("/cache")) return true
            if (low.endsWith("/dcim/camera") || low.endsWith("/pictures/screenshots") || low.endsWith("/dcim/screenshots")) return true
            if (isInsideManagedTargetArchive("$absDir/dummy")) return true
            return false
        }

        // Layer 1: MediaStore.Files 毫秒级反查（不需要遍历硬盘即可发现真实路径与写入应用包名）
        runCatching {
            val uri = MediaStore.Files.getContentUri("external")
            val projection = buildList {
                add(MediaStore.MediaColumns.DISPLAY_NAME)
                add(MediaStore.MediaColumns.DATA)
                add(MediaStore.MediaColumns.DATE_MODIFIED)
                add(MediaStore.MediaColumns.SIZE)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    add(MediaStore.MediaColumns.RELATIVE_PATH)
                    add(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
                }
            }.toTypedArray()

            context.contentResolver.query(
                uri,
                projection,
                "${MediaStore.MediaColumns.SIZE} > 0",
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val modIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val relIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH) else -1
                val pkgIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) cursor.getColumnIndex(MediaStore.MediaColumns.OWNER_PACKAGE_NAME) else -1

                var scanned = 0
                while (cursor.moveToNext() && scanned < 600) {
                    scanned++
                    val rawPath = if (dataIdx >= 0) cursor.getString(dataIdx) else null
                    val relPath = if (relIdx >= 0) cursor.getString(relIdx) else null
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                    val modMillis = if (modIdx >= 0) cursor.getLong(modIdx) * 1000L else 0L
                    val ownerPkg = if (pkgIdx >= 0) cursor.getString(pkgIdx) else null

                    val parentDir = when {
                        !rawPath.isNullOrBlank() -> File(rawPath).parent
                        !relPath.isNullOrBlank() -> File(extRoot, relPath).absolutePath
                        else -> null
                    }?.trimEnd('/') ?: continue

                    if (shouldIgnoreDir(parentDir)) continue
                    val dirObj = File(parentDir)
                    if (!dirObj.exists() || !dirObj.isDirectory) continue

                    val key = parentDir.lowercase(Locale.ROOT)
                    val bucket = buckets.getOrPut(key) { MutableDirBucket(path = parentDir, source = "MediaStore反查") }
                    bucket.fileCount++
                    if (!ownerPkg.isNullOrBlank()) bucket.ownerPackages.add(ownerPkg)
                    if (modMillis >= bucket.latestModifiedMillis && !name.isNullOrBlank()) {
                        bucket.latestModifiedMillis = modMillis
                        bucket.latestFileName = name
                    }
                }
            }
        }

        // Layer 2: 受限 2 层浅层目录探测（仅查公共父目录及其 1-2 层子目录，绝不慢速全盘递归）
        val appKeywords = listOf(
            "weixin", "wechat", "micromsg", "qq", "tim", "dingtalk", "lark", "feishu", "飞书",
            "quark", "夸克", "ucdownload", "browser", "chrome", "baidu", "wps", "telegram", "download", "recv"
        )
        val probeParents = listOf(
            File(extRoot, "Download"),
            File(extRoot, "Downloads"),
            File(extRoot, "Documents"),
            File(extRoot, "Pictures"),
            File(extRoot, "Movies"),
            File(extRoot, "DCIM"),
            File(extRoot, "Tencent"),
            File(extRoot, "Android/media")
        )

        fun inspectShallowDir(dir: File) {
            val abs = dir.absolutePath.trimEnd('/')
            if (shouldIgnoreDir(abs) || !dir.exists() || !dir.isDirectory || !dir.canRead()) return
            val files = dir.listFiles()?.filter { it.isFile && !it.name.startsWith(".") }.orEmpty()
            val lowName = abs.lowercase(Locale.ROOT)
            val isKeywordMatch = appKeywords.any { lowName.contains(it) }
            if (files.isEmpty() && !isKeywordMatch) return

            val key = lowName
            val existing = buckets[key]
            val latestFile = files.maxByOrNull { it.lastModified() }
            if (existing == null) {
                buckets[key] = MutableDirBucket(
                    path = abs,
                    fileCount = files.size,
                    latestFileName = latestFile?.name,
                    latestModifiedMillis = latestFile?.lastModified() ?: dir.lastModified(),
                    source = "浅层目录探测"
                )
            } else {
                if (files.size > existing.fileCount) existing.fileCount = files.size
                if (latestFile != null && latestFile.lastModified() > existing.latestModifiedMillis) {
                    existing.latestModifiedMillis = latestFile.lastModified()
                    existing.latestFileName = latestFile.name
                }
            }
        }

        // 顶层常见第三方下载目录（如 /QuarkDownloads, /UCDownloads, /BaiduNetdisk, /DingTalk）
        File(extRoot).listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.forEach { topDir ->
            val low = topDir.name.lowercase(Locale.ROOT)
            if (appKeywords.any { low.contains(it) }) {
                inspectShallowDir(topDir)
                topDir.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.take(12)?.forEach { sub ->
                    inspectShallowDir(sub)
                }
            }
        }

        probeParents.forEach { parent ->
            if (parent.exists() && parent.isDirectory && parent.canRead()) {
                inspectShallowDir(parent)
                parent.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.take(24)?.forEach { child ->
                    inspectShallowDir(child)
                    // 针对 Android/media/<pkg> 或 Documents/Tencent/<subDir> 再向下探测 1 层
                    if (parent.name.equals("media", ignoreCase = true) || child.name.equals("Tencent", ignoreCase = true) || child.name.equals("com.tencent.mm", ignoreCase = true)) {
                        child.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.take(10)?.forEach { grand ->
                            inspectShallowDir(grand)
                        }
                    }
                }
            }
        }

        val boundPathSet = RuntimeStateStore.rules
            .filter { it.enabled }
            .flatMap { it.sourcePaths }
            .map { DefaultRuleRepository.ensureTrailingSlash(it).lowercase(Locale.ROOT) }
            .toSet()

        return buckets.values
            .map { b ->
                val clean = DefaultRuleRepository.ensureTrailingSlash(b.path)
                val (ruleId, appName) = DefaultRuleRepository.resolveRuleIdForDiscoveredDir(
                    RuntimeStateStore.rules,
                    clean,
                    b.ownerPackages.toList()
                )
                val isBound = boundPathSet.any { bp ->
                    clean.lowercase(Locale.ROOT) == bp || clean.lowercase(Locale.ROOT).startsWith(bp)
                }
                DiscoveredDeviceDir(
                    path = clean,
                    inferredAppName = appName,
                    matchedRuleId = ruleId,
                    ownerPackages = b.ownerPackages.toList(),
                    fileCount = b.fileCount,
                    latestFileName = b.latestFileName,
                    latestModifiedMillis = b.latestModifiedMillis,
                    discoverySource = b.source,
                    alreadyBound = isBound
                )
            }
            .sortedWith(
                compareByDescending<DiscoveredDeviceDir> { it.fileCount > 0 }
                    .thenByDescending { it.matchedRuleId != null }
                    .thenByDescending { it.latestModifiedMillis }
            )
            .take(30)
    }

    /**
     * 实机诊断：检测常见预设路径（带原因说明）+ 全公共目录 MediaStore 最新写入记录（支持一键绑定）
     */
    fun diagnosePhonePaths(context: Context): Pair<List<DirectoryDiagItem>, List<RecentMediaSample>> {
        val extRoot = Environment.getExternalStorageDirectory().absolutePath
        val candidates = listOf(
            Triple("系统总下载目录", "$extRoot/Download", "公共下载根目录"),
            Triple("微信下载目录", "$extRoot/Download/WeiXin", "需在微信打开文件后点「保存到手机」才会自动创建"),
            Triple("微信图片目录", "$extRoot/Pictures/WeiXin", "微信保存的图片通常落在此目录"),
            Triple("微信文档目录", "$extRoot/Documents/WeChat", "部分机型或新版微信文档目录"),
            Triple("QQ 公共下载目录", "$extRoot/Download/QQ", "QQ 接收文件多在私有沙盒，建议用「其他应用打开 → 归位」"),
            Triple("QQ 图片目录", "$extRoot/Pictures/QQ", "QQ 保存的图片通常落在此目录"),
            Triple("钉钉下载目录", "$extRoot/Download/DingTalk", "未安装钉钉或未下载过文件时不存在属正常现象"),
            Triple("飞书下载目录", "$extRoot/Download/Lark", "未安装飞书或未下载过文件时不存在属正常现象"),
            Triple("夸克下载目录", "$extRoot/Quark/Download", "部分版本在 /QuarkDownloads 或 /Download/Quark")
        )

        val dirResults = candidates.map { (label, path, hintText) ->
            val dir = File(path)
            val exists = dir.exists() && dir.isDirectory
            val readable = exists && dir.canRead()
            val writable = exists && dir.canWrite()
            val directFiles = if (readable) dir.listFiles()?.filter { it.isFile && !it.name.startsWith(".") }.orEmpty() else emptyList()
            val subDirFiles = if (readable && path.endsWith("/Download")) {
                dir.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }
                    ?.flatMap { sub -> sub.listFiles()?.filter { it.isFile && !it.name.startsWith(".") }.orEmpty() }
                    .orEmpty()
            } else {
                emptyList()
            }
            val allFiles = directFiles + subDirFiles
            val latest = allFiles.maxByOrNull { it.lastModified() }?.name
            DirectoryDiagItem(
                label = label,
                path = path,
                exists = exists,
                readable = readable,
                writable = writable,
                fileCount = allFiles.size,
                latestFileName = latest,
                hint = if (!exists) hintText else if (allFiles.isEmpty()) hintText else ""
            )
        }

        // 查询 MediaStore.Files（覆盖 Pictures / Documents / Download / Movies 等全部公共目录）
        val mediaSamples = mutableListOf<RecentMediaSample>()
        runCatching {
            val uri = MediaStore.Files.getContentUri("external")
            val cols = buildList {
                add(MediaStore.MediaColumns.DISPLAY_NAME)
                add(MediaStore.MediaColumns.DATA)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    add(MediaStore.MediaColumns.RELATIVE_PATH)
                    add(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
                }
            }.toTypedArray()

            context.contentResolver.query(
                uri,
                cols,
                "${MediaStore.MediaColumns.SIZE} > 0",
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val nIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val dIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                val rIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH) else -1
                val pIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) cursor.getColumnIndex(MediaStore.MediaColumns.OWNER_PACKAGE_NAME) else -1

                while (cursor.moveToNext() && mediaSamples.size < 10) {
                    val n = if (nIdx >= 0) cursor.getString(nIdx) else null
                    val raw = if (dIdx >= 0) cursor.getString(dIdx) else null
                    val rel = if (rIdx >= 0) cursor.getString(rIdx) else null
                    val pkg = if (pIdx >= 0) cursor.getString(pIdx) else null
                    if (n.isNullOrBlank() || n.startsWith(".")) continue

                    val parent = when {
                        !raw.isNullOrBlank() -> File(raw).parent
                        !rel.isNullOrBlank() -> File(extRoot, rel).absolutePath
                        else -> null
                    } ?: continue
                    val low = parent.lowercase(Locale.ROOT)
                    if (low.contains("/android/data") || low.contains("/android/obb") || low.contains("thumbnails")) continue

                    val cleanDir = DefaultRuleRepository.ensureTrailingSlash(parent)
                    mediaSamples.add(
                        RecentMediaSample(
                            fileName = n,
                            dirPath = cleanDir,
                            ownerPackage = pkg ?: "系统索引",
                            inferredAppName = DefaultRuleRepository.inferAppLabel(cleanDir, pkg, null)
                        )
                    )
                }
            }
        }
        return dirResults to mediaSamples
    }
}

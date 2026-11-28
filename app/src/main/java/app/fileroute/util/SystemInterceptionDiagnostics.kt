package app.fileroute.util

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import java.util.Locale

data class InterceptionCheckItem(
    val id: String,
    val apiTag: String,
    val title: String,
    val passed: Boolean,
    val detail: String,
    val actionLabel: String,
    val actionType: String
)

data class SystemInterceptionReport(
    val romLabel: String,
    val isMiuiOrHyperOs: Boolean,
    val usageStatsGranted: Boolean,
    val accessibilityActive: Boolean,
    val batteryUnrestricted: Boolean,
    val backgroundRestricted: Boolean,
    val standbyBucketLabel: String,
    val standbyThrottled: Boolean,
    val riskLevel: String,
    val summary: String,
    val items: List<InterceptionCheckItem>
)

object SystemInterceptionDiagnostics {

    const val ACTION_USAGE_STATS = "usage_stats"
    const val ACTION_ACCESSIBILITY = "accessibility"
    const val ACTION_MIUI_POWER = "miui_power"
    const val ACTION_MIUI_AUTOSTART = "miui_autostart"
    const val ACTION_MIUI_BG_POPUP = "miui_bg_popup"
    const val ACTION_OVERLAY = "overlay"

    private fun readSystemProperty(key: String): String {
        return runCatching {
            val clazz = Class.forName("android.os.SystemProperties")
            val method = clazz.getMethod("get", String::class.java, String::class.java)
            (method.invoke(null, key, "") as? String).orEmpty().trim()
        }.getOrDefault("")
    }

    fun isMiuiOrHyperOs(): Boolean {
        val brand = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase(Locale.ROOT)
        if (brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco")) return true
        val miuiVer = readSystemProperty("ro.miui.ui.version.name")
        val hyperVer = readSystemProperty("ro.mi.os.version.name")
        return miuiVer.isNotEmpty() || hyperVer.isNotEmpty()
    }

    fun detectRomLabel(): String {
        val hyperVer = readSystemProperty("ro.mi.os.version.name")
        val miuiVer = readSystemProperty("ro.miui.ui.version.name")
        if (hyperVer.isNotEmpty()) return "小米 HyperOS ($hyperVer)"
        if (miuiVer.isNotEmpty()) return "小米 MIUI ($miuiVer)"
        val brand = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase(Locale.ROOT)
        return when {
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") -> "小米 HyperOS / MIUI"
            brand.contains("oppo") || brand.contains("oneplus") || brand.contains("realme") -> "OPPO / 一加 ColorOS"
            brand.contains("huawei") || brand.contains("honor") -> "华为 HarmonyOS / MagicOS"
            brand.contains("vivo") || brand.contains("iqoo") -> "vivo OriginOS"
            brand.contains("samsung") -> "三星 One UI"
            else -> "Android ${Build.VERSION.RELEASE} (${Build.MANUFACTURER})"
        }
    }

    fun hasUsageStatsPermission(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            }.getOrDefault(AppOpsManager.MODE_ERRORED)
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            }.getOrDefault(AppOpsManager.MODE_ERRORED)
        }
        if (mode == AppOpsManager.MODE_ALLOWED) return true
        if (mode == AppOpsManager.MODE_DEFAULT) {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return false
            val now = System.currentTimeMillis()
            val stats = runCatching {
                usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 24L * 3600_000L, now)
            }.getOrNull()
            return !stats.isNullOrEmpty()
        }
        return false
    }

    fun getStandbyBucketStatus(context: Context): Pair<String, Boolean> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return "Android 8 无需待机分组豁免" to false
        }
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return "无法读取待机分组" to false
        val bucket = runCatching { usm.appStandbyBucket }.getOrDefault(UsageStatsManager.STANDBY_BUCKET_ACTIVE)
        return when {
            bucket <= 5 -> "EXEMPTED（最高豁免组）" to false
            bucket <= UsageStatsManager.STANDBY_BUCKET_ACTIVE -> "ACTIVE（活跃组，后台扫描正常）" to false
            bucket <= UsageStatsManager.STANDBY_BUCKET_WORKING_SET -> "WORKING_SET（工作集，轻度延迟）" to false
            bucket <= UsageStatsManager.STANDBY_BUCKET_FREQUENT -> "FREQUENT（低频组，存在延迟风险）" to true
            bucket <= UsageStatsManager.STANDBY_BUCKET_RARE -> "RARE（稀有组，已被系统省电节流）" to true
            else -> "RESTRICTED（受限组，已被静默冻结）" to true
        }
    }

    fun isAccessibilityListeningEnabled(context: Context): Boolean {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        val serviceActive = runCatching {
            val list = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).orEmpty()
            list.any { it.resolveInfo?.serviceInfo?.packageName == context.packageName }
        }.getOrDefault(false)
        if (serviceActive) return true
        val rawSetting = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull().orEmpty()
        val accessibilityGlobalOn = runCatching {
            Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
        }.getOrDefault(false)
        return accessibilityGlobalOn && (rawSetting.contains(context.packageName, ignoreCase = true) || am?.isEnabled == true)
    }

    fun isBatteryUnrestricted(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
    }

    fun isBackgroundRestricted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        return runCatching { am.isBackgroundRestricted }.getOrDefault(false)
    }

    fun runDiagnostics(context: Context): SystemInterceptionReport {
        val romLabel = detectRomLabel()
        val miui = isMiuiOrHyperOs()
        val usageOk = hasUsageStatsPermission(context)
        val a11yOk = isAccessibilityListeningEnabled(context)
        val batteryOk = isBatteryUnrestricted(context)
        val bgRestricted = isBackgroundRestricted(context)
        val overlayOk = NotificationHelper.canDrawOverlays(context)
        val (bucketLabel, standbyThrottled) = getStandbyBucketStatus(context)

        val items = listOf(
            InterceptionCheckItem(
                id = "usage_stats",
                apiTag = "UsageStatsManager",
                title = "使用情况访问权限 & 待机分组",
                passed = usageOk && !standbyThrottled,
                detail = if (usageOk) {
                    "已授予使用情况访问权限 · 当前分组：$bucketLabel"
                } else {
                    "未授予 UsageStats 权限（当前分组：$bucketLabel），无法实时感知微信前台下载切换或待机降级"
                },
                actionLabel = if (usageOk) "复查权限" else "去授权",
                actionType = ACTION_USAGE_STATS
            ),
            InterceptionCheckItem(
                id = "accessibility",
                apiTag = "AccessibilityService",
                title = "无障碍服务与系统拦截器检查",
                passed = a11yOk,
                detail = if (a11yOk) {
                    "系统无障碍通道处于活动状态，未被安全中心静默切断"
                } else {
                    "系统无障碍通道未开启或被省电策略拦截（可选增强项，可在无障碍页检查是否被限制）"
                },
                actionLabel = "打开无障碍",
                actionType = ACTION_ACCESSIBILITY
            ),
            InterceptionCheckItem(
                id = "battery_policy",
                apiTag = if (miui) "MIUI / HyperOS 省电策略" else "PowerManager",
                title = if (miui) "神隐模式 / 省电策略「无限制」" else "电池优化白名单",
                passed = batteryOk && !bgRestricted,
                detail = when {
                    bgRestricted -> "检测到 ActivityManager.isBackgroundRestricted = true！系统已明确禁止后台运行，请立即取消限制"
                    !batteryOk -> "尚未加入忽略电池优化白名单，切回微信后 MIUI/HyperOS 会静默冻结监听进程"
                    else -> "已忽略电池优化且未受系统后台限制（请确认小米省电策略已选「无限制」）"
                },
                actionLabel = if (miui) "设省电无限制" else "设不受限制",
                actionType = ACTION_MIUI_POWER
            ),
            InterceptionCheckItem(
                id = "miui_popup_autostart",
                apiTag = if (miui) "SecurityCenter" else "Overlay",
                title = if (miui) "应用自启动 & 后台弹出界面豁免" else "悬浮窗与后台弹窗放行",
                passed = overlayOk,
                detail = if (overlayOk) {
                    "已允许悬浮窗显示；若在小米平板/手机上下载文件仍不弹窗，请点击右侧放行「自启动」与「后台弹出界面」"
                } else {
                    "未授予悬浮窗/后台弹出界面权限，微信下载文件后选择目录弹窗会被系统静默吞掉"
                },
                actionLabel = if (miui) "去放行弹窗" else "开悬浮窗",
                actionType = if (miui) ACTION_MIUI_BG_POPUP else ACTION_OVERLAY
            )
        )

        val criticalIssues = (if (!batteryOk || bgRestricted) 1 else 0) +
            (if (!usageOk || standbyThrottled) 1 else 0) +
            (if (!overlayOk) 1 else 0)

        val riskLevel = when {
            bgRestricted || (!batteryOk && !usageOk) -> "HIGH"
            criticalIssues > 0 -> "MEDIUM"
            else -> "LOW"
        }

        val summary = when (riskLevel) {
            "HIGH" -> "检测到高风险静默拦截（$romLabel）：后台监听可能正被省电策略或待机分组屏蔽，请立即打开「豁免指导」逐项放行。"
            "MEDIUM" -> "检测到 $criticalIssues 项待豁免权限（$romLabel · 分组：$bucketLabel），建议完成豁免以确保切回微信时秒级触发弹窗。"
            else -> "核心豁免项已通过（$romLabel · 分组：$bucketLabel），后台扫描与弹窗监听处于放行状态。"
        }

        return SystemInterceptionReport(
            romLabel = romLabel,
            isMiuiOrHyperOs = miui,
            usageStatsGranted = usageOk,
            accessibilityActive = a11yOk,
            batteryUnrestricted = batteryOk,
            backgroundRestricted = bgRestricted,
            standbyBucketLabel = bucketLabel,
            standbyThrottled = standbyThrottled,
            riskLevel = riskLevel,
            summary = summary,
            items = items
        )
    }

    private fun tryLaunch(context: Context, intent: Intent): Boolean {
        return runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun openAppDetails(context: Context): Boolean {
        return tryLaunch(
            context,
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
        )
    }

    fun openUsageAccessSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (tryLaunch(context, Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:${context.packageName}")))) {
                return true
            }
        }
        return tryLaunch(context, Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) || openAppDetails(context)
    }

    fun openAccessibilitySettings(context: Context): Boolean {
        return tryLaunch(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) || openAppDetails(context)
    }

    fun openMiuiHyperOsPowerExemption(context: Context): Boolean {
        if (isMiuiOrHyperOs()) {
            val hiddenAppConfig = Intent().apply {
                component = ComponentName(
                    "com.miui.powerkeeper",
                    "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
                )
                putExtra("package_name", context.packageName)
                putExtra("package_label", "归位 FileRoute")
            }
            if (tryLaunch(context, hiddenAppConfig)) return true

            val powerList = Intent().apply {
                component = ComponentName(
                    "com.miui.powerkeeper",
                    "com.miui.powerkeeper.ui.HiddenAppsContainerManagementActivity"
                )
            }
            if (tryLaunch(context, powerList)) return true
        }
        val reqIgnore = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        )
        if (tryLaunch(context, reqIgnore)) return true
        if (tryLaunch(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) return true
        return openAppDetails(context)
    }

    fun openMiuiAutoStartExemption(context: Context): Boolean {
        if (isMiuiOrHyperOs()) {
            val autoStart = Intent().apply {
                component = ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity"
                )
            }
            if (tryLaunch(context, autoStart)) return true

            val opAutoStart = Intent("miui.intent.action.OP_AUTO_START").apply {
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            if (tryLaunch(context, opAutoStart)) return true
        }
        return openAppDetails(context)
    }

    fun openMiuiBackgroundPopupExemption(context: Context): Boolean {
        if (isMiuiOrHyperOs()) {
            val permEditor = Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                setClassName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.permissions.PermissionsEditorActivity"
                )
                putExtra("extra_pkgname", context.packageName)
            }
            if (tryLaunch(context, permEditor)) return true

            val permEditorAlt = Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                putExtra("extra_pkgname", context.packageName)
            }
            if (tryLaunch(context, permEditorAlt)) return true
        }
        return openOverlayPermission(context)
    }

    fun openOverlayPermission(context: Context): Boolean {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        )
        return tryLaunch(context, intent) || openAppDetails(context)
    }

    fun openExemptionAction(context: Context, actionType: String): Boolean {
        return when (actionType) {
            ACTION_USAGE_STATS -> openUsageAccessSettings(context)
            ACTION_ACCESSIBILITY -> openAccessibilitySettings(context)
            ACTION_MIUI_POWER -> openMiuiHyperOsPowerExemption(context)
            ACTION_MIUI_AUTOSTART -> openMiuiAutoStartExemption(context)
            ACTION_MIUI_BG_POPUP -> openMiuiBackgroundPopupExemption(context)
            ACTION_OVERLAY -> openOverlayPermission(context)
            else -> openAppDetails(context)
        }
    }
}

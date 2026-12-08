package com.knotyup.android.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * 后台保活设置页跳转（两项独立入口）：
 * - [openHighUsage]：允许后台高耗电 —— 标准电池优化白名单页。
 * - [openAutoStart]：允许自启动 —— 各厂商自启动管理页。
 *
 * 国产 ROM 的这些入口多为私有 Component，按厂商匹配、逐个 resolveActivity 检测，
 * 第一个能解析的才启动，全部失败兜底应用详情页。
 */
object BatteryOptimizationGuide {

    /** 后台高耗电：跳转「忽略电池优化」页。 */
    fun openHighUsage(context: Context): Boolean {
        val m = manufacturer(); val b = brand()
        val isFlyme = m.contains("meizu") || b.contains("meizu")
        // Flyme 的标准 ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS 会「假成功」
        // （Activity 进栈但不显示），跳过它直接跳厂商耗电页。
        if (!isFlyme) {
            val standard = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (tryStart(context, standard)) return true
        }
        for (intent in batteryIntents(context)) {
            if (tryStart(context, intent)) return true
        }
        return tryStart(context, appDetailsIntent(context))
    }

    /** 自启动：跳转各厂商自启动管理页。 */
    fun openAutoStart(context: Context): Boolean {
        for (intent in autoStartIntents(context)) {
            if (tryStart(context, intent)) return true
        }
        return tryStart(context, appDetailsIntent(context))
    }

    private fun appDetailsIntent(context: Context) = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** resolveActivity 能解析才启动，避免 ActivityNotFound 或空白页。 */
    private fun tryStart(context: Context, intent: Intent): Boolean {
        return try {
            if (context.packageManager.resolveActivity(intent, 0) == null) return false
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun component(pkg: String, cls: String): Intent =
        Intent().setComponent(ComponentName(pkg, cls)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun manufacturer(): String = (Build.MANUFACTURER ?: "").lowercase()
    private fun brand(): String = (Build.BRAND ?: "").lowercase()

    /** 电池页候选（后台高耗电兜底）。 */
    private fun batteryIntents(context: Context): List<Intent> {
        val m = manufacturer(); val b = brand()
        val list = mutableListOf<Intent>()
        when {
            m.contains("xiaomi") || b in setOf("xiaomi", "redmi", "poco") ->
                list += component("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
            m.contains("meizu") || b.contains("meizu") -> {
                // Flyme「耗电和后台」页：ACTION + pkg extra（系统自身调用方式）
                list += Intent("android.intent.action.POWER_USAGE_DETAIL")
                    .putExtra("pkg", context.packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                // Component 兜底（不同 Flyme 版本类名可能变）
                list += component("com.meizu.battery", "com.meizu.battery.app.detail.BatteryUsageDetailPreferenceActivity")
                    .putExtra("pkg", context.packageName)
                list += component("com.meizu.safe", "com.meizu.safe.permission.SmartBGActivity")
            }
            m.contains("oppo") || m.contains("oneplus") || m.contains("realme") ||
                b in setOf("oppo", "oneplus", "realme") ->
                list += component("com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity")
            m.contains("vivo") || b in setOf("vivo", "iqoo") ->
                list += component("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")
        }
        return list
    }

    /** 自启动页候选。 */
    private fun autoStartIntents(context: Context): List<Intent> {
        val m = manufacturer(); val b = brand()
        val list = mutableListOf<Intent>()
        when {
            m.contains("xiaomi") || b in setOf("xiaomi", "redmi", "poco") ->
                list += component("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
            m.contains("meizu") || b.contains("meizu") -> {
                list += component("com.meizu.safe", "com.meizu.safe.permission.AutoStartActivity")
                list += component("com.meizu.safe", "com.meizu.safe.permission.SmartBGActivity")
            }
            m.contains("oppo") || m.contains("oneplus") || m.contains("realme") ||
                b in setOf("oppo", "oneplus", "realme") ->
                list += component("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")
            m.contains("vivo") || b in setOf("vivo", "iqoo") ->
                list += component("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")
            m.contains("zte") || m.contains("nubia") || b in setOf("zte", "nubia", "redmagic") ->
                list += component("com.zte.heartyservice", "com.zte.heartyservice.autorun.AppAutoRunManager")
            m.contains("huawei") || m.contains("honor") ->
                list += component("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
            m.contains("samsung") ->
                list += component("com.samsung.android.sm", "com.samsung.android.sm.app.dashboard.SmartManagerDashBoardActivity")
        }
        return list
    }
}

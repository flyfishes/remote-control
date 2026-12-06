package com.s20.remote.modules

import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.provider.Settings
import com.s20.remote.core.Capabilities
import com.s20.remote.core.CommandRouter
import com.s20.remote.core.Logger
import com.s20.remote.core.RootShell
import org.json.JSONArray
import org.json.JSONObject

/**
 * 无障碍服务管理：列出已安装且声明 AccessibilityService 的应用，开启/关闭指定服务。
 *
 * 兼容性（API 23-36）：
 *  - 枚举主用 PackageManager.queryIntentServices（API 1+，33+ 走 ResolveInfoFlags 重载），
 *    shell `cmd package query-services` 仅在 sdk>=26 作补充，失败不影响主结果；
 *  - 开启统一写 Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES + ACCESSIBILITY_ENABLED，
 *    两个键自 API 23 起命令一致，无版本分支；
 *  - Android 13+ 旁加载应用受 ACCESS_RESTRICTED_SETTINGS AppOps 限制：写入后等待并回读，
 *    若被系统回滚，自动放行该 AppOps 后重试一次；仍失败则回滚到操作前快照；
 *  - 无 root 时 list/get 仍可用（Secure.getString 是公开读 API），set 返回 NEED_ROOT。
 *
 * 安全：component 严格白名单校验后才拼进 shell，格式仅允许 pkg/Cls（可含 . _ $）。
 */
object AccessibilityModule {
    private const val TAG = "A11y"
    private const val ACTION = "android.accessibilityservice.AccessibilityService"
    private const val KEY_ENABLED = "accessibility_enabled"
    private const val KEY_SERVICES = "enabled_accessibility_services"
    private val COMPONENT_RE = Regex("^[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+$")

    private val sdk get() = android.os.Build.VERSION.SDK_INT

    fun register(ctx: Context) {
        CommandRouter.register("a11y.list") { list(ctx) }
        CommandRouter.register("a11y.get") { get(ctx) }
        CommandRouter.register("a11y.set") { p -> set(ctx, p) }
    }

    /** 规范化 component：pkg/.Cls 与 pkg/pkg.Cls 视为同一个服务 */
    private fun key(c: String): String {
        val cn = ComponentName.unflattenFromString(c) ?: return c
        return cn.packageName + "/" + cn.className
    }

    /** getApplicationInfo 在 API 33+ 有 Flags 重载，避免 deprecation 且保持全版本可用 */
    private fun appInfo(pm: PackageManager, pkg: String): ApplicationInfo? = try {
        if (sdk >= 33) pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L))
        else @Suppress("DEPRECATION") pm.getApplicationInfo(pkg, 0)
    } catch (_: Throwable) { null }

    /** 当前已开启列表（App 侧公共 API，无需 root） */
    private fun enabledSet(cr: ContentResolver): LinkedHashMap<String, String> {
        val raw = try { Settings.Secure.getString(cr, KEY_SERVICES) } catch (_: Throwable) { null }
        val map = LinkedHashMap<String, String>()
        if (raw.isNullOrBlank() || raw == "null") return map
        for (c in raw.split(":")) {
            val t = c.trim()
            if (t.isNotEmpty() && COMPONENT_RE.matches(t)) map[key(t)] = t
        }
        return map
    }

    private fun enabledFlag(cr: ContentResolver): Int = try {
        Settings.Secure.getInt(cr, KEY_ENABLED, 0)
    } catch (_: Throwable) { 0 }

    /** a11y.list：候选服务数组 + 当前已开启状态 */
    fun list(ctx: Context): JSONObject {
        val pm = ctx.packageManager
        val enabled = enabledSet(ctx.contentResolver)
        val found = LinkedHashMap<String, JSONObject>()

        fun add(compRaw: String, si: ServiceInfo?) {
            if (!COMPONENT_RE.matches(compRaw)) return
            val k = key(compRaw)
            if (found.containsKey(k)) return
            val pkg = compRaw.substringBefore("/")
            val ai = si?.applicationInfo ?: appInfo(pm, pkg)
            val appLabel = try { ai?.loadLabel(pm)?.toString()?.trim() ?: "" } catch (_: Throwable) { "" }
            val svcLabel = try { si?.loadLabel(pm)?.toString()?.trim() ?: "" } catch (_: Throwable) { "" }
            val isSystem = ai?.let { (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0 } ?: false
            val comp = ComponentName(pkg, compRaw.substringAfter("/")).flattenToShortString()
            found[k] = JSONObject()
                .put("component", comp)
                .put("pkg", pkg)
                .put("label", if (appLabel.isNotEmpty()) appLabel else pkg)
                .put("serviceLabel", svcLabel)
                .put("system", isSystem)
                .put("enabled", enabled.containsKey(k))
        }

        // 1) 主路径：PackageManager.queryIntentServices（全版本）
        try {
            val intent = Intent(ACTION)
            val services: List<ResolveInfo> = if (sdk >= 33)
                pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0L))
            else @Suppress("DEPRECATION") pm.queryIntentServices(intent, 0)
            for (ri in services) {
                val si = ri.serviceInfo ?: continue
                add(ComponentName(si.packageName, si.name).flattenToShortString(), si)
            }
        } catch (e: Throwable) {
            Logger.w(TAG, "queryIntentServices failed: ${e.message}")
        }

        // 2) 补充路径：shell 枚举（sdk>=26），补齐 PM 可见性受限的包
        if (sdk >= 26 && RootShell.available()) {
            val r = RootShell.execSoft(
                "cmd package query-services --brief -a $ACTION 2>/dev/null", 15_000)
            for (line in r.stdout.lines()) {
                val t = line.trim()
                if (COMPONENT_RE.matches(t)) add(t, null)
            }
        }

        val arr = JSONArray()
        found.values.sortedBy { it.optString("label").lowercase() }.forEach { arr.put(it) }
        val en = JSONArray()
        enabled.values.forEach { en.put(it) }
        return JSONObject()
            .put("count", arr.length())
            .put("services", arr)
            .put("enabled", en)
            .put("accessibilityEnabled", enabledFlag(ctx.contentResolver) == 1)
            .put("sdk", sdk)
            .put("root", RootShell.available())
            .put("mode", if (sdk >= 26 && RootShell.available()) "pm+shell" else "packagemanager")
    }

    /** a11y.get：仅当前状态 */
    fun get(ctx: Context): JSONObject {
        val enabled = enabledSet(ctx.contentResolver)
        val arr = JSONArray()
        enabled.values.forEach { arr.put(it) }
        return JSONObject()
            .put("enabled", arr)
            .put("count", enabled.size)
            .put("accessibilityEnabled", enabledFlag(ctx.contentResolver) == 1)
            .put("sdk", sdk)
            .put("root", RootShell.available())
    }

    /** a11y.set：追加/移除 + 回读校验 + 失败回滚 */
    fun set(ctx: Context, p: JSONObject): JSONObject {
        val comp = p.optString("component", "").trim()
        val on = p.optBoolean("on", true)
        val feat = "a11y.set"
        if (!COMPONENT_RE.matches(comp))
            return JSONObject().put("ok", false).put("errCode", "BAD_PARAM").put("feature", feat)
                .put("hint", "component 格式非法，应为 pkg/.ServiceClass 或 pkg/full.ServiceClass")
        if (!RootShell.available()) {
            return Capabilities.needRoot(feat).put("ok", false)
        }

        val cr = ctx.contentResolver
        val before = enabledSet(cr)
        val snapshot = before.values.joinToString(":")
        val flagBefore = enabledFlag(cr)
        val targetKey = key(comp)
        val compShort = ComponentName(
            comp.substringBefore("/"), comp.substringAfter("/")).flattenToShortString()

        val next = LinkedHashMap(before)
        if (on) next[targetKey] = compShort else next.remove(targetKey)
        val value = next.values.joinToString(":")

        fun write() {
            RootShell.exec("settings put secure $KEY_SERVICES '$value'", 10_000)
            RootShell.exec("settings put secure $KEY_ENABLED ${if (next.isEmpty()) 0 else 1}", 10_000)
            // SettingsObserver 是异步的：Android 13+ 受限设置会把值回滚，等一小段时间再回读
            Thread.sleep(800)
        }

        var restrictedAllowed = false
        write()
        var after = enabledSet(cr)
        var verified = if (on) after.containsKey(targetKey) else !after.containsKey(targetKey)

        // 回读不一致（写入被拒 / Android 13+ 被系统回滚）：放行受限设置后重试一次
        if (!verified && on && sdk >= 33) {
            if (allowRestricted(comp.substringBefore("/"))) restrictedAllowed = true
            write()
            after = enabledSet(cr)
            verified = after.containsKey(targetKey)
        }

        if (!verified) {
            RootShell.exec("settings put secure $KEY_SERVICES '$snapshot'", 10_000)
            RootShell.exec("settings put secure $KEY_ENABLED $flagBefore", 10_000)
            Logger.w(TAG, "set failed, rolled back: $comp on=$on")
            return JSONObject().put("ok", false).put("errCode", "WRITE_FAILED").put("feature", feat)
                .put("component", comp).put("on", on)
                .put("hint", "写入后回读校验失败（ROM 限制或受限设置未放行），已回滚；请在系统设置里手动开启")
        }

        val arr = JSONArray()
        after.values.forEach { arr.put(it) }
        return JSONObject().put("ok", true).put("component", comp).put("on", on)
            .put("enabled", arr).put("count", after.size)
            .put("accessibilityEnabled", enabledFlag(cr) == 1)
            .put("restrictedAllowed", restrictedAllowed)
            .put("mode", "root-settings")
    }

    /** Android 13+ 受限设置 AppOps 放行；返回是否执行了放行 */
    private fun allowRestricted(pkg: String): Boolean {
        if (!COMPONENT_RE.matches("$pkg/.X")) return false
        val cur = RootShell.exec("cmd appops get $pkg 2>/dev/null | grep ACCESS_RESTRICTED_SETTINGS", 10_000)
        if (cur.stdout.contains("allow")) return false
        val r = RootShell.exec("cmd appops set $pkg ACCESS_RESTRICTED_SETTINGS allow", 10_000)
        Logger.i(TAG, "allowRestricted($pkg): ${if (r.ok) "ok" else "failed"}")
        return r.ok
    }
}

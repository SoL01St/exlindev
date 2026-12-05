package io.github.sol01st.nobrowser.data

import android.content.Context
import android.content.pm.PackageManager
import io.github.sol01st.nobrowser.core.LinkRule
import io.github.sol01st.nobrowser.core.TargetApp

/**
 * 规则自检：拿规则里登记的类名，去宿主 APK 真实的 Activity 清单里核对。
 *
 * 内置规则的类名是从具体版本的应用包里抓出来的。应用一次大版本更新把 Activity 改名、
 * 或把某个页面挪进插件（不在 manifest 里），规则就静默失效：要么链接不再被拦，
 * 要么「目标容器不匹配」直接放行 —— 表现是「又不行了」，没有任何报错。
 *
 * 这里只做只读比对，不联网、不改规则：给用户（和自己）一个「哪一条断了」的现场。
 * 注意三种结论要分清：
 * - [AuditRule.found] = true：清单里有，规则有效；
 * - false：清单里没有，这条现在一定匹配不到，等于失效；
 * - null：宿主没装，无从判断（未安装应用不参与计分）。
 */
object RuleAudit {

    /** 单条规则的核对结果。 */
    data class AuditRule(
        val activityName: String,
        val scope: String,
        val extrasKey: String,
        /** true 有 / false 没有 / null 判断不了（未安装）。 */
        val found: Boolean?,
        /** 是否带通配符（这类规则本身就是模糊匹配，失效概率低一些）。 */
        val wildcard: Boolean,
        /** 规则自身的开关，关掉的不参与计分但仍列出来。 */
        val ruleEnabled: Boolean,
    )

    /** 一个应用的核对结果。 */
    data class AuditApp(
        val packageName: String,
        val appName: String,
        val installed: Boolean,
        val takeOver: Boolean,
        val versionName: String?,
        val rules: List<AuditRule>,
    ) {
        /** 参与计分的规则（已安装 + 规则自身开着）。 */
        private val scored get() = rules.filter { it.found != null && it.ruleEnabled }

        val total: Int get() = scored.size

        val valid: Int get() = scored.count { it.found == true }

        /** 已经确认断掉的规则。 */
        val broken: List<AuditRule> get() = scored.filter { it.found == false }

        /** 全部有效（含「没有可核对的规则」这种空情况，避免显示成错误）。 */
        val ok: Boolean get() = broken.isEmpty()
    }

    fun audit(context: Context, apps: List<TargetApp>): List<AuditApp> {
        val pm = context.packageManager
        return apps.map { app -> auditOne(pm, app) }
    }

    private fun auditOne(pm: PackageManager, app: TargetApp): AuditApp {
        // GET_ACTIVITIES：只要 Activity 名字与版本号，不加载资源，几百 KB 的包也很快
        val info = runCatching {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(app.packageName, PackageManager.GET_ACTIVITIES)
        }.getOrNull()

        val activities = info?.activities
            ?.mapNotNull { it.name }
            ?.map { normalize(app.packageName, it) }
            ?.toHashSet()
            ?: emptySet()

        val rules = app.rules.map { rule ->
            AuditRule(
                activityName = rule.activityName,
                scope = rule.scope,
                extrasKey = rule.extrasKey,
                found = if (info == null) null else matchesAny(rule, activities),
                wildcard = rule.activityName.any { it == '*' || it == '?' },
                ruleEnabled = rule.enabled,
            )
        }

        return AuditApp(
            packageName = app.packageName,
            appName = app.appName,
            installed = info != null,
            takeOver = app.enabled,
            versionName = info?.versionName,
            rules = rules,
        )
    }

    /** 至少有一个真实 Activity 能被这条规则匹配到，才算有效。 */
    private fun matchesAny(rule: LinkRule, activities: Set<String>): Boolean {
        if (activities.isEmpty()) return false
        if (!rule.activityName.contains('*') && !rule.activityName.contains('?')) {
            // 精确类名：直接查表，避免每个应用都编一次正则
            return activities.any { it.equals(rule.activityName, ignoreCase = true) }
        }
        return activities.any { rule.matches(it) }
    }

    /**
     * manifest 里的 Activity 名有两种缩写写法：`.FooActivity`（相对包名）、
     * 以及极少数只写短名的（`FooActivity`）。统一展开成全类名再比对。
     */
    private fun normalize(pkg: String, name: String): String = when {
        name.startsWith(".") -> pkg + name
        !name.contains('.') -> "$pkg.$name"
        else -> name
    }
}

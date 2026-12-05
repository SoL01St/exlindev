package io.github.sol01st.nobrowser.core

import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * 「只能在应用客户端里打开」的页面判定。
 *
 * 微信服务通知（医保码、缴费、账单）、QQ 会员、QQ 钱包这类页面拿到浏览器里打开，要么提示
 * 「请在微信客户端打开」，要么直接跳微信网页授权。它们不是用户要拦的外部链接，
 * 但光看域名枚举不完，所以拦下之后再用**浏览器的身份**探一次：
 *
 * - 重定向链里出现 `open.weixin.qq.com/connect/oauth2/…`（微信网页授权）→ 客户端专用；
 * - 最终地址带 `#wechat_redirect` → 客户端专用；
 * - 正文里出现「请在微信客户端打开」「请在QQ内打开」这类文案 → 客户端专用。
 *
 * 探测**不阻塞点击**：命中与否都不影响胶囊弹出的速度。判定为客户端专用时回调宿主
 * 自动放行（胶囊自己关掉、页面在原应用里打开），用户感知是「胶囊闪一下」。
 * 结果按 host 缓存，同一个域只探一次。
 */
object EmbedPage {

    private const val TAG = "ExLinkNoBrowser"

    /** 参与探测的宿主：只有它们才有「必须客户端打开」的页面。 */
    private val PROBE_PKGS = setOf(
        "com.tencent.mm",
        "com.tencent.mobileqq",
        "com.tencent.tim",
    )

    private const val CONNECT_TIMEOUT = 3000
    private const val READ_TIMEOUT = 3000
    private const val MAX_BODY = 24 * 1024
    private const val MAX_HOPS = 5

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    /** 一看地址就知道只能客户端打开的：微信网页授权入口。 */
    private val CLIENT_URL_MARKS = listOf(
        "open.weixin.qq.com/connect/oauth2",
        "open.weixin.qq.com/connect/qrconnect",
        "open.weixin.qq.com/connect/confirm",
        "#wechat_redirect",
    )

    /** 浏览器打开后服务端直接吐出来的提示页文案。 */
    private val CLIENT_BODY_MARKS = listOf(
        "请在微信客户端打开",
        "请在微信中打开",
        "请在微信里打开",
        "请在微信打开",
        "请使用微信客户端",
        "请使用微信打开",
        "open in wechat",
        "wechat client",
        "请在qq内打开",
        "请在手机qq打开",
        "请在qq客户端打开",
        "请在qq中打开",
        "请用手机qq打开",
        "请在客户端中打开",
        "请在手机客户端打开",
    )

    /** host -> 是否客户端专用。只增不删，超过上限整体清空（很少发生）。 */
    private val cache = ConcurrentHashMap<String, Boolean>()

    /** host -> 正在探测，避免同一域名被并发探多次。 */
    private val probing = ConcurrentHashMap<String, Boolean>()

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * 已经确定的结论：这条链接该不该原样交给应用。
     *
     * 只查缓存和地址特征，**不联网、不等待**，所以可以放在点击主路径上。
     */
    fun bypass(pkg: String, url: String): Boolean {
        if (pkg !in PROBE_PKGS) return false
        if (!url.startsWith("http", ignoreCase = true)) return false
        val host = UrlUtil.hostOf(url) ?: return false
        cache[host]?.let { return it }
        val lower = url.lowercase()
        if (CLIENT_URL_MARKS.any { lower.contains(it) }) {
            cache[host] = true
            return true
        }
        return false
    }

    /**
     * 后台探一次；判定为客户端专用时在主线程回调 [onClientOnly]。
     *
     * 同一 host 已有结论（无论真假）都不再探测。回调时机取决于网络，宿主必须自己确认
     * 「现在放行还合不合适」（比如胶囊是不是还开着）。
     */
    fun probeAsync(pkg: String, url: String, onClientOnly: () -> Unit) {
        if (pkg !in PROBE_PKGS) return
        if (!url.startsWith("http", ignoreCase = true)) return
        val host = UrlUtil.hostOf(url) ?: return
        cache[host]?.let { known ->
            if (known) mainHandler.post { runCatching { onClientOnly() } }
            return
        }
        if (probing.putIfAbsent(host, true) != null) return
        Thread({
            var result = false
            try {
                result = lookClientOnly(url)
            } catch (t: Throwable) {
                Log.w(TAG, "embed probe failed: $url", t)
            }
            if (cache.size > 512) cache.clear()
            cache[host] = result
            probing.remove(host)
            if (result) mainHandler.post { runCatching { onClientOnly() } }
        }, "ExLink-embed-probe").apply { isDaemon = true }.start()
    }

    // ---------- 探测实现 ----------

    /** 跟最多 [MAX_HOPS] 跳重定向，任一跳命中客户端特征就返回 true。 */
    private fun lookClientOnly(url: String): Boolean {
        var current = url
        var hops = 0
        while (hops < MAX_HOPS) {
            if (looksClientUrl(current)) return true
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT
                readTimeout = READ_TIMEOUT
                requestMethod = "GET"
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.6")
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location") ?: return false
                    current = runCatching { URL(URL(current), location).toString() }.getOrNull()
                        ?: return false
                    hops++
                    continue
                }
                if (code !in 200..299) return false
                return looksClientBody(readBody(conn.inputStream))
            } finally {
                runCatching { conn.disconnect() }
            }
        }
        return looksClientUrl(current)
    }

    private fun looksClientUrl(url: String): Boolean {
        val lower = url.lowercase()
        return CLIENT_URL_MARKS.any { lower.contains(it) }
    }

    private fun looksClientBody(body: String): Boolean {
        if (body.isEmpty()) return false
        val lower = body.lowercase()
        return CLIENT_BODY_MARKS.any { lower.contains(it) }
    }

    private fun readBody(input: InputStream): String {
        val buf = ByteArray(8 * 1024)
        val out = java.io.ByteArrayOutputStream()
        try {
            while (out.size() < MAX_BODY) {
                val n = input.read(buf)
                if (n <= 0) break
                out.write(buf, 0, minOf(n, MAX_BODY - out.size()))
            }
        } finally {
            runCatching { input.close() }
        }
        // 页面可能是 GBK，这里按 UTF-8 解，解不开的字节替换掉；关键字都是中文，够用
        return String(out.toByteArray(), Charsets.UTF_8)
    }
}

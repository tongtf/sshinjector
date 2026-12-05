package cn.srv0.sshinjector.data.local

import java.io.IOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL

/** 清单下载公共上限: gfwlist/广告列表正常 ~500KB, 20MB 足够; 防远端/中间人返回巨型响应 OOM。 */
private const val MAX_DOWNLOAD_BYTES = 20 * 1024 * 1024

private const val CONNECT_TIMEOUT_MILLIS = 10_000
private const val READ_TIMEOUT_MILLIS = 15_000

/**
 * 下载远端清单文本 (gfwlist / adblock hosts)。
 * DomainListManager 与 AdBlockManager 共用 — 两处曾是逐字节相同的复制。
 * - 只接受 http/https: `file:`/`ftp:`/自定义 scheme 打开的不是 `HttpURLConnection`,
 *   直接强转会抛 `ClassCastException` (不是 `IOException`) → 调用方的 IOException 兜底全部失效。
 *   显式校验后抛 `IOException`, 让"清单下载失败"统一走既有的失败/回退链路。
 * - 大小上限 20MB: 超限抛 IOException, 拒绝把任意长度响应读进内存 (OOM 风险)。
 * - finally disconnect: 输入流读尽后 HttpURLConnection 会复用连接, 但读失败/超限
 *   路径不 disconnect 会占住底层 socket 直到 GC。
 */
@Suppress("ThrowsCount") // 每个拒绝分支都必须抛 IOException 让调用方走统一回退
internal fun fetchListText(url: String): String {
    val parsed =
        try {
            URL(url)
        } catch (e: MalformedURLException) {
            throw IOException("manifest url 非法: $url", e)
        }
    val scheme = parsed.protocol?.lowercase()
    if (scheme != "http" && scheme != "https") {
        throw IOException("manifest url 只支持 http/https: $url (实际 ${parsed.protocol})")
    }
    val connection =
        parsed.openConnection() as? HttpURLConnection
            ?: throw IOException("manifest url 不是 HTTP 连接: $url (实际 ${parsed.protocol})")
    try {
        connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
        connection.readTimeout = READ_TIMEOUT_MILLIS
        connection.setRequestProperty("User-Agent", "SSHInjector/1.0")
        return connection.inputStream.bufferedReader(Charsets.ISO_8859_1).use { reader ->
            val sb = StringBuilder()
            val buf = CharArray(8192)
            while (true) {
                val n = reader.read(buf)
                if (n < 0) break
                if (sb.length + n > MAX_DOWNLOAD_BYTES) {
                    throw java.io.IOException("manifest too large: >${MAX_DOWNLOAD_BYTES / (1024 * 1024)}MB")
                }
                sb.append(buf, 0, n)
            }
            sb.toString()
        }
    } finally {
        connection.disconnect()
    }
}

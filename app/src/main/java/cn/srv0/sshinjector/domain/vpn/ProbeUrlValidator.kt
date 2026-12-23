package cn.srv0.sshinjector.domain.vpn

import java.net.URI
import java.net.URISyntaxException

/**
 * 探测端点 URL 的纯校验规则 (http/https + 非空 host)。
 *
 * 这是原先 `SettingsSections` 里私有 Compose helper 的**唯一实现**, 输入框与
 * `SettingsViewModel` 共用同一份规则, 避免两处各自演化后对同一个 URL 给出相反结论。
 *
 * 规则:
 * - scheme 必须是 `http` 或 `https`, **大小写不敏感** (`URI.scheme` 保留原始大小写,
 *   所以按 [String.equals] 的 `ignoreCase` 比较; 与 [ConnectivityProber.parseEndpoint]
 *   的 `lowercase()` 判据一致, `HTTP://host` / `Https://host/path` 均合法);
 * - host 必须非空 (`http://` / `https://` / `http://:8080/` / `http://host:abc/` 都非法);
 * - 空格与控制字符由 [URI] 的语法解析拒绝 ([URISyntaxException])。
 *
 * 端口与路径**允许** (`http://host:8080/health?q=1` 合法); 端口范围不在这里校验,
 * 真正连接时由 socket 层报错。调用方负责先 trim (输入框与 ViewModel 都是先 trim 再校验),
 * 所以首尾空白本身不属于合法 URL。
 */
object ProbeUrlValidator {
    /** true = 可交给 [ConnectivityProber] 解析的 http(s) URL。 */
    fun isValid(raw: String): Boolean =
        try {
            val uri = URI(raw)
            val scheme = uri.scheme
            (scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)) &&
                !uri.host.isNullOrBlank()
        } catch (_: URISyntaxException) {
            false
        }
}

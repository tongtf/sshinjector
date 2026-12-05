package cn.srv0.sshinjector.data.remote.config

import java.security.MessageDigest

/** 从 `sha256sum` 输出中提取 64 位十六进制哈希（忽略文件名部分） */
internal fun extractSha256(stdout: String): String? =
    stdout.trim().split(Regex("\\s+")).firstOrNull()?.takeIf {
        it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' }
    }

/** 校验 OpenSSH 公钥格式：允许 ssh-ed25519 / ssh-rsa / ecdsa-sha2-*，格式 "<algo> <base64> [comment]" */
internal fun isValidPublicKey(key: String): Boolean {
    // 单行约束: key 被写进 authorized_keys 的一行, 含 \n/\r 的输入可夹带第二行(甚至
    // command=... 前缀) — 公钥由本机 Keystore 生成/导入, 但上传路径不假设输入可信
    if (key.any { it == '\n' || it == '\r' || it.isISOControl() }) return false
    // comment 允许任意非换行文本 (包括空格): 生成器用的是 `android-generated@<millis>`,
    // 但用户也可能粘贴带空格 comment 的公钥。前两个 token 必须严格 (算法白名单 + base64)。
    val parts = key.trim().split(Regex("\\s+"), limit = 3)
    if (parts.size < 2) return false
    val algo = parts[0]
    if (algo !in setOf("ssh-ed25519", "ssh-rsa", "ecdsa-sha2-nistp256", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521")) {
        return false
    }
    val b64 = parts[1]
    if (b64.length < 32) return false
    return isBase64Body(b64)
}

/**
 * 严格 ASCII base64 (RFC 4648 §4): `A-Z a-z 0-9 + /`, `=` 只能出现在**末尾**且最多 2 个。
 *
 * 旧实现用 `Char.isLetterOrDigit()` —— 那是 Unicode 语义, 会放过 `é` / `٣` 这类非 ASCII
 * 字母数字; 它们拼进 authorized_keys 后 sshd 必然拒钥 (且错误在远端、本机看不到)。
 */
private fun isBase64Body(value: String): Boolean {
    var padding = 0
    for (c in value) {
        when {
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/' -> if (padding > 0) return false
            c == '=' -> padding++
            else -> return false
        }
        if (padding > 2) return false
    }
    return padding == 0 || value.length % 4 == 0
}

/** 计算 SHA-256 十六进制摘要 */
internal fun sha256(data: ByteArray): String {
    val md = MessageDigest.getInstance("SHA-256")
    return md.digest(data).joinToString("") { "%02x".format(it) }
}

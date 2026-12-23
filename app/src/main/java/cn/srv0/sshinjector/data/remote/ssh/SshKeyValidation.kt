package cn.srv0.sshinjector.data.remote.ssh

import java.nio.charset.StandardCharsets
import java.security.PrivateKey
import java.security.PublicKey
import java.security.interfaces.ECKey
import java.security.interfaces.RSAPublicKey
import java.util.UUID

internal fun requireGeneratableKeyAlgorithm(algorithm: Int) {
    when (algorithm) {
        SshKeyManager.ALG_ECDSA_P384,
        SshKeyManager.ALG_RSA4096,
        SshKeyManager.ALG_ED25519,
        -> Unit
        SshKeyManager.ALG_ECDSA_P256 ->
            error("ECDSA P-256 已停止提供生成, 请选择 ECDSA P-384 / RSA 4096 / Ed25519")
        else -> error("不支持生成未知密钥算法: $algorithm")
    }
}

/**
 * Keystore 条目的**人话算法标签**。Keystore 的 `getAlgorithm()` 对 P-256/P-384 都是 "EC",
 * 直接展示会让新生成的 P-384 看起来和旧 P-256 一样。曲线信息只能从 [ECKey.params] 取。
 * 只用于 UI 展示/缓存, 不参与签名或协议协商。
 */
internal fun describeKeystoreKeyAlgorithm(
    publicKey: PublicKey?,
    privateKey: PrivateKey?,
): String? {
    val ecKey = publicKey as? ECKey ?: privateKey as? ECKey
    if (ecKey != null) {
        return when {
            ecKey.params.order.bitLength() > 512 -> "ECDSA P-521"
            ecKey.params.order.bitLength() > ECDSA_P384_MIN_BITS -> "ECDSA P-384"
            else -> "ECDSA P-256"
        }
    }
    val rsaKey = publicKey as? RSAPublicKey
    if (rsaKey != null) return "RSA ${rsaKey.modulus.bitLength()}"
    val algorithm = publicKey?.algorithm ?: privateKey?.algorithm ?: return null
    return when {
        algorithm.equals("Ed25519", ignoreCase = true) -> "Ed25519"
        else -> algorithm
    }
}

/**
 * 导入私钥落盘载荷上限 (4B 口令长度 + 口令 + PEM 字节), 读取端 [SshKeyManager] 的 loadImportedPem
 * 与写入端共用这一口径。64KB: 4096 装不下 8k RSA / OpenSSH 格式的合法 PEM。
 */
internal const val MAX_IMPORTED_KEY_SIZE = 64 * 1024

/** 载荷布局里的口令长度字段 (4 字节大端)。 */
private const val IMPORT_PAYLOAD_LENGTH_BYTES = 4

/**
 * 导入私钥落盘载荷大小 (与 persistImportedKey 的 [口令长度][口令][PEM] 布局一致)。
 * 纯函数, 便于单测边界; 写端必须先用它与 [MAX_IMPORTED_KEY_SIZE] 比对再落盘。
 */
internal fun importedKeyPayloadSize(
    pem: String,
    passphrase: String?,
): Int =
    IMPORT_PAYLOAD_LENGTH_BYTES +
        (passphrase?.toByteArray(StandardCharsets.UTF_8)?.size ?: 0) +
        pem.toByteArray(StandardCharsets.UTF_8).size

/**
 * 写端大小闸门: 在**落盘/解析之前**挡住超限私钥。
 *
 * 只在读取端 (loadImportedPem) 限是不够的 —— 超限 PEM 会先成功落盘, 之后每次认证都
 * "解不开"(超限被拒) 且没有任何导入期提示。错误沿用导入路径的可见约定 (抛异常 → ViewModel
 * 显示"导入失败: …")。
 */
internal fun requireImportableKeySize(
    pem: String,
    passphrase: String?,
) {
    requirePayloadSize(importedKeyPayloadSize(pem, passphrase))
}

/** 与 [requireImportableKeySize] 共用的单点判据 (persistImportedKey 落盘前也复用它)。 */
internal fun requirePayloadSize(payloadSize: Int) {
    require(payloadSize <= MAX_IMPORTED_KEY_SIZE) {
        "导入私钥过大: ${payloadSize}B 超过上限 ${MAX_IMPORTED_KEY_SIZE / 1024}KB"
    }
}

/** 生成密钥别名的总长度上限 (含前缀)。Keystore 不限制, 但 UI/日志/二维码都按短名更好读。 */
const val GENERATED_KEY_ALIAS_MAX_LENGTH = 24

/**
 * 生成短且唯一的密钥别名: `key_<19 hex>` / `server_key_<12 hex>`。
 *
 * 用 UUID 而不是毫秒时间戳: 同一毫秒连续生成会撞别名, 后一次覆盖前一条 Keystore 记录。
 * 截断只影响可读性, 12 hex = 48 bit 随机后缀, 足以避免本项目量级下的碰撞。
 */
internal fun newGeneratedKeyAlias(prefix: String): String {
    require(prefix.length <= GENERATED_KEY_ALIAS_MAX_LENGTH - 8) {
        "密钥别名前缀过长: $prefix"
    }
    val suffix = UUID.randomUUID().toString().replace("-", "")
    return (prefix + suffix).take(GENERATED_KEY_ALIAS_MAX_LENGTH)
}

/**
 * 生成公钥 comment (顶层, 便于纯 JVM 单测)。
 *
 * 格式: `sshinjector-<算法>`，例如 `sshinjector-p384`。必须是**单 token**:
 * 旧格式 `android-generated@<13 位毫秒>` 又长又不说明算法, `Date().toString()` 含空格
 * 还会把 `authorized_keys` 行切成多段 (2026-11-25 复核)。
 * comment 不参与身份识别 —— 公钥 blob 本身唯一, 重复 comment 不影响 authorized_keys。
 */
internal fun generatedKeyComment(publicKey: PublicKey): String {
    val ec = publicKey as? ECKey
    if (ec != null) {
        return if (ec.params.order.bitLength() > ECDSA_P384_MIN_BITS) {
            "sshinjector-p384"
        } else {
            "sshinjector-p256"
        }
    }
    val rsa = publicKey as? RSAPublicKey
    if (rsa != null) return "sshinjector-rsa${rsa.modulus.bitLength()}"
    return if (publicKey.algorithm.equals("Ed25519", ignoreCase = true)) {
        "sshinjector-ed25519"
    } else {
        "sshinjector-key"
    }
}

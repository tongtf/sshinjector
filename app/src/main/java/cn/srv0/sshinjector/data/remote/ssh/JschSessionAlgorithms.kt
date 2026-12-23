package cn.srv0.sshinjector.data.remote.ssh

import android.util.Log
import com.jcraft.jsch.Session

private const val TAG = "JschSshClient"

/**
 * JSch 会话的算法白名单 (KEX / 主机密钥 / 公钥 / Cipher / MAC) 与提案排序。
 *
 * 从 `JschSshClient.companion` 原样搬出: 只是"建会话时该提议什么算法"的静态知识,
 * 与池/通道生命周期无关。对外仍经 `JschSshClient.KEX_ALGORITHMS` 等常量与
 * `JschSshClient.applyAlgorithmWhitelist/hostKeyAlgorithms` 暴露 (单测与既有调用点不变)。
 */
internal object JschSessionAlgorithms {
    // S7 算法白名单。注意 JSch 0.2.x 的 session 配置键是 kex/server_host_key/cipher.c2s/mac.c2s,
    // 写 KexAlgorithms/HostKeyAlgorithms/Cipher/MAC 不会被 Session 读取 (静默 no-op)。
    //
    // 2026-12 对齐 OpenSSH master 的默认算法 (myproposal.h: 首选 kex = mlkem768x25519-sha256,
    // 主机密钥顺序 = mldsa44-ed25519/ecdsa-nistp384/ed25519/..., ssh-keygen 默认 = ecdsa/nistp384,
    // RSA 默认位数 3072)。JSch 2.28.7 没有 ML-DSA 签名, 所以「PQ 签名」这一步只能等库升级 ——
    // **PQ 混合 KEX 已经可用** (mlkem768x25519-sha256) 。
    //
    // Android 运行时前提: D8 不处理 jsch 的 MR-JAR (`META-INF/versions/*`), 所以
    // `JavaVersion.getVersion()` 恒为 8 → JSch 把 xdh/ssh-ed25519/keypairgen.eddsa
    // 映射到 `com.jcraft.jsch.bc.*`, 这些实现依赖 BouncyCastle (bcprov, 见 app/build.gradle.kts)。
    // **bcprov 是这些算法的运行前提**: 去掉它, CheckKexes/CheckSignatures 会把
    // mlkem/curve25519/ssh-ed25519 静默过滤 (退回 ECDH/ECDSA/RSA, 与旧版行为一致),
    // 名单里的名字不能因此删 —— 删了就只能吃默认提案。
    //
    // 顺序 = 强度/意愿: PQ 混合 → X25519 → ECDH(P-384/P-521/P-256) → PQ 备选 → 有限域 DH 兜底。
    const val KEX_ALGORITHMS =
        "mlkem768x25519-sha256," + // X25519 + ML-KEM-768, OpenSSH 9.9+ 的默认首选 (抗 harvest-now)
            "curve25519-sha256,curve25519-sha256@libssh.org," + // 经典 256-bit ECDH, OpenSSH 9.x 默认
            "ecdh-sha2-nistp384,ecdh-sha2-nistp521,ecdh-sha2-nistp256," + // P-256 降到最后: 128-bit 安全级
            "sntrup761x25519-sha512@openssh.com,sntrup761x25519-sha512," + // OpenSSH 9.0~9.8 的 PQ 混合
            "diffie-hellman-group-exchange-sha256," +
            "diffie-hellman-group18-sha512," + // 8192-bit, 强但慢, 只作兜底
            "diffie-hellman-group16-sha512," + // 4096-bit
            "diffie-hellman-group14-sha256" // 2048-bit: 仅老服务器 (group14 是旧默认)

    /**
     * 主机密钥算法偏好 (无已固定指纹的新主机): 顺序对齐 OpenSSH master 的 KEX_DEFAULT_PK_ALG
     * (它首位的 ssh-mldsa44-ed25519 本栈暂不支持 —— JSch 2.28.7 没有 ML-DSA 签名;
     * 证书类型也不进白名单)。
     */
    val MODERN_HOST_KEY_ALGORITHMS =
        listOf(
            "ssh-ed25519", // 256-bit 安全级, OpenSSH 默认主机密钥
            "ecdsa-sha2-nistp384", // OpenSSH 新默认 (ecdsa/nistp384)
            "ecdsa-sha2-nistp521",
            "ecdsa-sha2-nistp256", // 兼容: 仍有只在 P-256 上生成 ecdsa 主机密钥的服务器
            "rsa-sha2-512",
            "rsa-sha2-256",
        )

    /**
     * 「已固定指纹但拿不到类型」时的保守顺序 —— **必须复现旧版实际协商结果**
     * (旧版 ssh-ed25519 被滤镜过滤掉 → 首选是 ecdsa-sha2-nistp256)。
     * 主机密钥类型一变, 同一台服务器的指纹必然失配 → StrictHostKeyChecking=yes 直接中止。
     */
    val PINNED_FALLBACK_HOST_KEY_ALGORITHMS =
        listOf(
            "ecdsa-sha2-nistp256",
            "ecdsa-sha2-nistp384",
            "ecdsa-sha2-nistp521",
            "rsa-sha2-512",
            "rsa-sha2-256",
            "ssh-ed25519",
        )

    /**
     * 公钥认证算法 (our client key)。这里的顺序不影响主机指纹 —— 只是告诉服务器
     * 「我这把钥匙能用哪些签名算法」, 所以可以放心把 Ed25519 放第一位。
     */
    const val PUBKEY_ACCEPTED_ALGORITHMS =
        "ssh-ed25519,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,ecdsa-sha2-nistp256," +
            "rsa-sha2-512,rsa-sha2-256"

    /**
     * AEAD 优先: `aes256-gcm` 走 ARMv8 硬件指令 (Conscrypt), 是手机上唯一“快且常数时间”的 AEAD。
     * **不放 chacha20-poly1305**: 本栈服务器都提供 aes256-gcm (实测), 而 chacha 在 Android 上是
     * 纯 Java/BC 实现 —— 更慢、且多开一条无硬件保障的密码学代码路径 = 负收益。
     * CTR 仅在没有 AEAD 时才会被选中 (配 ETM MAC); 不含 CBC (无认证加密) 与 3des/arcfour/blowfish。
     */
    const val CIPHER_ALGORITHMS =
        "aes256-gcm@openssh.com,aes128-gcm@openssh.com,aes256-ctr,aes128-ctr"

    /** ETM (encrypt-then-MAC) 优先; 只作用于 CTR 类 cipher (AEAD 自带完整性)。 */
    const val MAC_ALGORITHMS =
        "hmac-sha2-512-etm@openssh.com,hmac-sha2-256-etm@openssh.com,hmac-sha2-512,hmac-sha2-256"

    /**
     * 按已固定的主机密钥类型排 `server_host_key` 提案。
     *
     * 主机密钥是**按类型固定指纹**的 (known_hosts 一行一种类型), 协商类型一变, 同一台服务器
     * 的指纹必然失配 → `StrictHostKeyChecking=yes` 直接中止。所以:
     * ① 已知历史类型 (known_hosts 里那行) 必须排第一, 保证存量服务器继续协商出同一个类型;
     * ② 只有「没有历史记录」的新主机才用 [MODERN_HOST_KEY_ALGORITHMS] (Ed25519/P-384 优先);
     * ③ 指纹已入库但类型未知 (known_hosts 与类型旁路表都不可用) 时保守回退到旧版实际顺序。
     */
    fun hostKeyAlgorithms(
        pinnedType: String?,
        hasPinnedFingerprint: Boolean,
    ): String {
        val normalized = normalizeHostKeyType(pinnedType)
        if (normalized != null) {
            val order = listOf(normalized) + MODERN_HOST_KEY_ALGORITHMS.filter { it != normalized }
            return order.joinToString(",")
        }
        val order =
            if (hasPinnedFingerprint) {
                PINNED_FALLBACK_HOST_KEY_ALGORITHMS
            } else {
                MODERN_HOST_KEY_ALGORITHMS
            }
        return order.joinToString(",")
    }

    /**
     * known_hosts 里的类型是**密钥**类型: RSA 主机密钥恒记成 `ssh-rsa` (rsa-sha2-* 只是签名算法),
     * 所以固定过 RSA 主机的服务器要映射回 `rsa-sha2-512` 提案, 不能把 SHA-1 的 `ssh-rsa` 放回名单。
     * 证书/未知类型返回 null (交给默认顺序)。
     */
    private fun normalizeHostKeyType(type: String?): String? =
        when (type) {
            "ssh-rsa", "rsa-sha2-256", "rsa-sha2-512" -> "rsa-sha2-512"
            "ssh-ed25519", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521", "ecdsa-sha2-nistp256" -> type
            else -> null
        }

    /**
     * KEX/主机密钥/公钥/Cipher/MAC 白名单 (createSession 与 execSingleShot 共用)。
     *
     * @param pinnedHostKeyType known_hosts 里已存的密钥类型 (`HostKey.getType()`); null = 新主机
     * @param hasPinnedFingerprint 是否已有固定指纹 (DB / known_hosts), 决定未知类型时是否保守排序
     */
    fun applyAlgorithmWhitelist(
        s: Session,
        pinnedHostKeyType: String? = null,
        hasPinnedFingerprint: Boolean = false,
    ) {
        s.setConfig("kex", KEX_ALGORITHMS)
        s.setConfig("server_host_key", hostKeyAlgorithms(pinnedHostKeyType, hasPinnedFingerprint))
        s.setConfig("PubkeyAcceptedAlgorithms", PUBKEY_ACCEPTED_ALGORITHMS)
        // GCM(AEAD)优先, 兼容旧服务器用 CTR; 不含 CBC (无认证加密, BEAST 类攻击面)
        s.setConfig("cipher.c2s", CIPHER_ALGORITHMS)
        s.setConfig("cipher.s2c", CIPHER_ALGORITHMS)
        s.setConfig("mac.c2s", MAC_ALGORITHMS)
        s.setConfig("mac.s2c", MAC_ALGORITHMS)
    }

    /**
     * 读取已存主机密钥类型 (供 [applyAlgorithmWhitelist] 保持协商类型不变)。
     * 读失败 (I/O) 返回 null = 未知, 由调用方按保守顺序处理; 真正的读取错误仍会在
     * `KnownHostsHostKeyRepository.check` 里原样抛出并中止 KEX。
     */
    fun storedHostKeyType(
        manager: KnownHostsManager,
        host: String,
        port: Int,
    ): String? =
        try {
            manager.getStoredHostKeyType(host, port)
        } catch (e: Exception) {
            Log.d(TAG, "read stored host key type failed: ${e.message}")
            null
        }
}

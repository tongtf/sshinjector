package cn.srv0.sshinjector.data.remote.ssh

import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S7: 算法白名单键名与算法名双重校验。
 *
 * 键名错误 (KexAlgorithms/HostKeyAlgorithms/Cipher/MAC) 是静默 no-op——
 * Session 只读 kex/server_host_key/cipher.c2s/cipher.s2c/mac.c2s/mac.s2c/PubkeyAcceptedAlgorithms,
 * 所以必须断言白名单真的落进了 session config, 而不是只断言字符串拼对了。
 *
 * 2026-12 升级 (对齐 OpenSSH master 默认算法) 的四条硬约束, 全部在此钉住:
 * ① PQ 混合 KEX 在首位 (服务器已不提供 ECDH / group14, 实测只剩 gex256 一个交集);
 * ② 主机密钥顺序按「已固定的类型」排, 否则存量指纹必然 CHANGED;
 * ③ 弱算法 (ssh-rsa / CBC / hmac-sha1 / group1 / 3des) 永不出现在名单里;
 * ④ jsch 的 bc.* 实现与 BouncyCastle 必须真的可加载 —— 缺 bcprov 时 JSch 只会**静默过滤**,
 *    表现为「悄悄退回旧算法」而不是崩溃, 所以只能靠这条用例拦住。
 */
class JschAlgorithmWhitelistTest {
    private val session: Session = JSch().getSession("user", "127.0.0.1", 22)

    init {
        JschSshClient.applyAlgorithmWhitelist(session)
    }

    @Test
    fun `whitelist lands in session config under keys jsch actually reads`() {
        assertEqualsToWhitelist("kex", JschSshClient.KEX_ALGORITHMS)
        assertEqualsToWhitelist(
            "server_host_key",
            JschSshClient.hostKeyAlgorithms(pinnedType = null, hasPinnedFingerprint = false),
        )
        assertEqualsToWhitelist("PubkeyAcceptedAlgorithms", JschSshClient.PUBKEY_ACCEPTED_ALGORITHMS)
        assertEqualsToWhitelist("cipher.c2s", JschSshClient.CIPHER_ALGORITHMS)
        assertEqualsToWhitelist("cipher.s2c", JschSshClient.CIPHER_ALGORITHMS)
        assertEqualsToWhitelist("mac.c2s", JschSshClient.MAC_ALGORITHMS)
        assertEqualsToWhitelist("mac.s2c", JschSshClient.MAC_ALGORITHMS)
    }

    @Test
    fun `pq hybrid kex is offered first`() {
        // OpenSSH master 的 myproposal.h 首选就是它; 自有服务器实测只提供
        // mlkem768x25519-sha256 / sntrup761x25519-sha512 / curve25519-sha256 / gex256
        // 这一类的 PQ + 现代 KEX, 经典 DH 正在被移除。
        assertEquals(
            "mlkem768x25519-sha256",
            JschSshClient.KEX_ALGORITHMS.split(",").first(),
        )
    }

    @Test
    fun `kex whitelist keeps ECDH for Android (MR-JAR stubs strip curve25519)`() {
        // D8 不处理 jsch 的 META-INF/versions/*, 所以 curve25519/ML-KEM 走 `com.jcraft.jsch.bc.*`;
        // 即便 BC 万一不可用, 白名单里也必须还有纯 JCA 的 ECDH 可回落。
        listOf("ecdh-sha2-nistp384", "ecdh-sha2-nistp521", "ecdh-sha2-nistp256").forEach {
            assertTrue("$it must stay in the KEX whitelist", JschSshClient.KEX_ALGORITHMS.contains(it))
        }
    }

    @Test
    fun `legacy and weak algorithms are never offered`() {
        val forbidden =
            listOf(
                "ssh-rsa", // SHA-1 签名
                "ssh-dss",
                "arcfour",
                "3des-cbc",
                "aes128-cbc", // 无认证加密
                "hmac-sha1",
                "hmac-md5",
                "diffie-hellman-group1-sha1",
                "diffie-hellman-group14-sha1",
                "chacha20-poly1305@openssh.com", // 纯 Java 实现, 不比硬件 AES-GCM 好, 只多一条攻击面
            )
        val all =
            listOf(
                JschSshClient.KEX_ALGORITHMS,
                JschSshClient.CIPHER_ALGORITHMS,
                JschSshClient.MAC_ALGORITHMS,
                JschSshClient.PUBKEY_ACCEPTED_ALGORITHMS,
                JschSshClient.hostKeyAlgorithms(null, false),
            ).flatMap { it.split(",") }
        forbidden.forEach { weak ->
            assertFalse("$weak 不得出现在任何白名单里", all.contains(weak))
        }
    }

    @Test
    fun `new host prefers ed25519 then ecdsa p384`() {
        val order = JschSshClient.hostKeyAlgorithms(pinnedType = null, hasPinnedFingerprint = false).split(",")
        assertEquals("ssh-ed25519", order.first())
        assertEquals("ecdsa-sha2-nistp384", order[1])
    }

    @Test
    fun `pinned host key type stays first so existing fingerprints keep matching`() {
        // 旧版的 ssh-ed25519 一直被滤镜过滤掉 → 存量服务器实际固定的是 ecdsa-sha2-nistp256。
        // 一装 bcprov 就会真的协商出 ed25519, 类型一变指纹必然失配 → 线上全部连不上。
        val pinnedEcdsa =
            JschSshClient
                .hostKeyAlgorithms(pinnedType = "ecdsa-sha2-nistp256", hasPinnedFingerprint = true)
                .split(",")
        assertEquals("ecdsa-sha2-nistp256", pinnedEcdsa.first())

        val pinnedEd25519 =
            JschSshClient
                .hostKeyAlgorithms(pinnedType = "ssh-ed25519", hasPinnedFingerprint = true)
                .split(",")
        assertEquals("ssh-ed25519", pinnedEd25519.first())
        assertEquals(pinnedEd25519.size, pinnedEd25519.distinct().size)
    }

    @Test
    fun `pinned rsa host type maps to rsa-sha2-512 without reintroducing ssh-rsa`() {
        // known_hosts 里 RSA 主机密钥的类型恒为 ssh-rsa (rsa-sha2-* 只是签名算法)
        val order =
            JschSshClient.hostKeyAlgorithms(pinnedType = "ssh-rsa", hasPinnedFingerprint = true).split(",")
        assertEquals("rsa-sha2-512", order.first())
        assertFalse("ssh-rsa (SHA-1) 不得回到名单", order.contains("ssh-rsa"))
    }

    @Test
    fun `pinned fingerprint of unknown type falls back to the legacy negotiated order`() {
        // 指纹已入库但 known_hosts 类型读不到: 必须复现旧版实际协商结果 (p256 优先), 不能冒进
        val order =
            JschSshClient.hostKeyAlgorithms(pinnedType = null, hasPinnedFingerprint = true).split(",")
        assertEquals("ecdsa-sha2-nistp256", order.first())
    }

    @Test
    fun `every whitelisted algorithm name is known to JSch`() {
        assertNamesKnown("kex", JschSshClient.KEX_ALGORITHMS)
        assertNamesKnown(
            "server_host_key",
            JschSshClient.hostKeyAlgorithms(null, false),
        )
        assertNamesKnown("PubkeyAcceptedAlgorithms", JschSshClient.PUBKEY_ACCEPTED_ALGORITHMS)
        assertNamesKnown("cipher.c2s", JschSshClient.CIPHER_ALGORITHMS)
        assertNamesKnown("mac.c2s", JschSshClient.MAC_ALGORITHMS)
    }

    /**
     * Android 上 JSch 把 xdh/ssh-ed25519/keypairgen.eddsa 映射到 `com.jcraft.jsch.bc.*`
     * (MR-JAR 的 JavaVersion 变体被 D8 丢弃, 恒为 8)。这些实现依赖 BouncyCastle ——
     * 依赖被删/被 R8 裁掉时 JSch 不会抛错, 只会把算法从提案里**静默过滤**,
     * 于是线上悄悄退回 gex256/ecdsa, 没有任何可见信号。所以这里直接钉住可加载性。
     */
    @Test
    fun `bc backed implementations and bouncycastle are loadable`() {
        listOf(
            "com.jcraft.jsch.bc.XDH", // curve25519 / mlkem768x25519 的 x25519 腿
            "com.jcraft.jsch.bc.SignatureEd25519", // 主机密钥校验 + Ed25519 客户端密钥
            "com.jcraft.jsch.bc.MLKEM768", // PQ 混合 KEX 的 ML-KEM 腿
            "com.jcraft.jsch.bc.KeyPairGenEdDSA", // 导入的 Ed25519 私钥解析
            "org.bouncycastle.crypto.signers.Ed25519Signer",
            // jsch 2.28.7 的 bc.MLKEM 用的是 BC 新 API (crypto.params/generators/kems);
            // 这些类在 bcprov 的**根目录** (非 META-INF/versions/*), 所以 D8 能吃下。
            "org.bouncycastle.crypto.params.MLKEMParameters",
            "org.bouncycastle.crypto.generators.MLKEMKeyPairGenerator",
            "org.bouncycastle.crypto.kems.MLKEMExtractor",
            "org.bouncycastle.crypto.params.X25519PrivateKeyParameters",
        ).forEach { name ->
            Class.forName(name)
        }
    }

    @Test
    fun `kex whitelist survives both client and server capability losses`() {
        val ours = JschSshClient.KEX_ALGORITHMS.split(",")
        // 实测 (OpenSSH 10.0p2 / Debian 13): 服务器只给 PQ + curve25519 + gex256, 没有 ECDH。
        // 不加 bcprov 时本栈只剩 gex256 一个交集 —— 所以要能命中 PQ/curve25519 才能算升级。
        val serverModern =
            setOf(
                "mlkem768x25519-sha256",
                "sntrup761x25519-sha512",
                "sntrup761x25519-sha512@openssh.com",
                "curve25519-sha256",
                "diffie-hellman-group-exchange-sha256",
            )
        assertTrue(
            "服务器不提供 ECDH 时必须有 PQ/curve25519 可命中",
            ours.any { it in serverModern },
        )
        // 反向: BC 万一不可用 → 所有 X25519/ML-KEM/SNTRUP 被 JSch 静默过滤, 仍必须能协商。
        val bcUnavailable =
            ours.filterNot { it.contains("x25519") || it.startsWith("mlkem") || it.startsWith("sntrup") }
        val serverWithoutPq = setOf("ecdh-sha2-nistp256", "ecdh-sha2-nistp384", "ecdh-sha2-nistp521")
        assertTrue(
            "BC 不可用时必须还有 ECDH 可回落, 实际: $bcUnavailable",
            bcUnavailable.any { it in serverWithoutPq },
        )
    }

    private fun assertEqualsToWhitelist(
        key: String,
        expected: String,
    ) {
        val actual = session.getConfig(key)
        assertEquals("session config[$key]", expected, actual)
    }

    private fun assertNamesKnown(
        key: String,
        ours: String,
    ) {
        // 对照 JSch 的算法→实现类注册表 (config Hashtable 的 key 集), 而非默认提案列表:
        // ssh-rsa 有意不在 server_host_key 默认提案中但已注册 (SignatureRSA), 显式启用仍可用。
        val field = JSch::class.java.getDeclaredField("config")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val registry = field.get(null) as java.util.Hashtable<String, String>
        for (alg in ours.split(",")) {
            assertTrue(
                "algorithm '$alg' not registered under '$key' — kex 时会被过滤掉",
                registry.containsKey(alg),
            )
        }
    }
}

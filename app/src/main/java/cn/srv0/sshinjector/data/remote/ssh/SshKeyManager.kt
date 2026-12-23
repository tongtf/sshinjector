package cn.srv0.sshinjector.data.remote.ssh

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import com.jcraft.jsch.JSch
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/** 密钥来源类型: 本地生成 / 导入私钥 / 仅导入公钥 */
enum class KeyKind { GENERATED, IMPORTED_PRIVATE, IMPORTED_PUBLIC }

@Singleton
class SshKeyManager
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) {
        internal val keyStore: KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        internal val aliasPrefix = "ssh_key_"
        internal val importWrapperAlias = "ssh_import_wrapper_aes"
        internal val importedKeysDir: File = File(context.filesDir, "imported_keys").apply { mkdirs() }
        internal val generatedKeysDir: File = File(context.filesDir, "generated_keys").apply { mkdirs() }

        internal val publicKeyCache = ConcurrentHashMap<String, String>()
        internal val algorithmCache = ConcurrentHashMap<String, String>()
        internal val creationDateCache = ConcurrentHashMap<String, String>()

        // Legacy ECDSA 格式支持 (部分服务器使用非标准格式)
        var useLegacyEcdsaFormat: Boolean = false // 使用标准 RFC 5656 格式
            set(value) {
                field = value
                AndroidKeyStoreIdentity.setLegacyEcdsaFormat(value)
                publicKeyCache.clear() // 清除缓存以重新生成
            }

        fun generateKeyPair(
            alias: String,
            algorithm: Int = DEFAULT_ALGORITHM,
            requireBiometric: Boolean = false,
        ): String {
            requireGeneratableKeyAlgorithm(algorithm)
            val fullAlias = "$aliasPrefix$alias"
            val safeName = fullAlias.replace("/", "_")
            // 查全三处 (与 importPrivateKey/importPublicKey 同口径): 只查 Keystore 会让同名的
            // 导入私钥/公钥被生成密钥静默遮蔽 —— 同一个 alias 出现两套身份, 实际认证用哪一套
            // 取决于读取来源, 用户看到的是"导入的密钥失效了"。
            if (keyStore.containsAlias(fullAlias) ||
                File(importedKeysDir, safeName).exists() ||
                File(importedKeysDir, "$safeName.pub").exists()
            ) {
                Log.w("SshKeyManager", "Key already exists: $fullAlias")
                error("密钥别名已存在: $fullAlias")
            }

            val keyPair =
                if (algorithm == ALG_ED25519) {
                    // Ed25519: 强制使用 AndroidKeyStore (API 31+)，禁用软件密钥降级以保护私钥
                    val kg =
                        try {
                            KeyPairGenerator.getInstance("Ed25519", "AndroidKeyStore")
                        } catch (e: Exception) {
                            error("设备不支持 Ed25519 硬件密钥, 请改用 ECDSA P-384")
                        }
                    kg.initialize(
                        KeyGenParameterSpec
                            .Builder(
                                fullAlias,
                                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
                            ).apply {
                                setDigests(
                                    KeyProperties.DIGEST_SHA256,
                                    KeyProperties.DIGEST_SHA384,
                                    KeyProperties.DIGEST_SHA512,
                                )
                                if (requireBiometric) {
                                    setUserAuthenticationRequired(true)
                                    setUserAuthenticationParameters(300, KeyProperties.AUTH_BIOMETRIC_STRONG)
                                    // T-23: 录入新指纹会使旧密钥失效 (与门禁 key 的安全语义一致)
                                    setInvalidatedByBiometricEnrollment(true)
                                }
                            }.build(),
                    )
                    kg.generateKeyPair()
                } else {
                    val (algoName, curveSpec) =
                        when (algorithm) {
                            ALG_RSA4096 -> "RSA" to null
                            ALG_ECDSA_P384 -> "EC" to ECGenParameterSpec("secp384r1")
                            // Ed25519 由外层分支处理, P-256/未知算法已被入口闸门拒绝;
                            // 这里只留防御性 else, 不重复一套错误文案 (OCR 2026-12-09)
                            else -> error("不支持生成未知密钥算法: $algorithm")
                        }

                    val kg = KeyPairGenerator.getInstance(algoName, "AndroidKeyStore")
                    val specBuilder =
                        KeyGenParameterSpec
                            .Builder(
                                fullAlias,
                                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
                            ).apply {
                                curveSpec?.let { setAlgorithmParameterSpec(it) }
                                if (algorithm == ALG_RSA4096) setKeySize(RSA_KEY_BITS)
                                setDigests(
                                    KeyProperties.DIGEST_SHA256,
                                    KeyProperties.DIGEST_SHA384,
                                    KeyProperties.DIGEST_SHA512,
                                )
                                if (requireBiometric) {
                                    setUserAuthenticationRequired(true)
                                    setUserAuthenticationParameters(300, KeyProperties.AUTH_BIOMETRIC_STRONG)
                                    // T-23: 录入新指纹会使旧密钥失效 (与门禁 key 的安全语义一致)
                                    setInvalidatedByBiometricEnrollment(true)
                                }
                            }
                    kg.initialize(specBuilder.build())
                    kg.generateKeyPair()
                }

            // Ed25519: 可能在 AndroidKeyStore 或文件中
            if (algorithm == ALG_ED25519) {
                if (!keyStore.containsAlias(fullAlias)) {
                    // 不在 AndroidKeyStore，使用 AES-GCM 加密后持久化到文件
                    val wrappingKey = getOrCreateImportWrapperKey()
                    val privKeyBytes = keyPair.private.encoded

                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
                    val ciphertext = cipher.doFinal(privKeyBytes)

                    File(generatedKeysDir, safeName).writeBytes(cipher.iv + ciphertext)
                    File(generatedKeysDir, "$safeName.pub").writeBytes(keyPair.public.encoded)
                }
            } else if (!keyStore.containsAlias(fullAlias)) {
                Log.e("SshKeyManager", "Key not stored after generation: $fullAlias")
                error("密钥存储失败")
            }

            val pubKeyStr = encodePublicKeyToOpenSSH(keyPair.public)
            publicKeyCache[fullAlias] = pubKeyStr
            algorithmCache[fullAlias] =
                when (algorithm) {
                    ALG_ECDSA_P384 -> "ECDSA P-384"
                    ALG_RSA4096 -> "RSA $RSA_KEY_BITS"
                    ALG_ED25519 -> "Ed25519"
                    else -> error("不支持生成未知密钥算法: $algorithm")
                }
            creationDateCache[fullAlias] = Date().toString().take(10)
            Log.d("SshKeyManager", "Key generated successfully: $fullAlias")
            return pubKeyStr
        }

        fun importPrivateKey(
            alias: String,
            privateKeyPem: String,
            passphrase: String? = null,
        ): String {
            val fullAlias = "$aliasPrefix$alias"
            val safeName = fullAlias.replace("/", "_")
            // 查全三处: 只查私钥文件会让同名 .pub / Keystore 生成密钥被静默遮蔽
            if (File(importedKeysDir, safeName).exists() ||
                File(importedKeysDir, "$safeName.pub").exists() ||
                keyStore.containsAlias(fullAlias)
            ) {
                error("密钥别名已存在: $fullAlias")
            }

            // 写端就限住大小: 只在读取端限制会让超限 PEM 先成功落盘, 之后每次认证都解不开。
            requireImportableKeySize(privateKeyPem, passphrase)

            // 用 JSch 解析私钥 (支持 OpenSSH/PKCS8), 并派生标准 SSH 公钥
            val (pubKeyStr, algorithm) = parsePrivateKeyViaJsch(privateKeyPem, passphrase)

            persistImportedKey(fullAlias, privateKeyPem, passphrase, pubKeyStr, algorithm)
            importedPemCache[fullAlias] =
                ImportedPem(
                    privateKeyPem,
                    passphrase?.toByteArray(StandardCharsets.UTF_8),
                    algorithm,
                )
            // 限制缓存大小，移除最早的条目
            while (importedPemCache.size > MAX_PEM_CACHE_SIZE) {
                importedPemCache.keys.firstOrNull()?.let { importedPemCache.remove(it) }
            }
            publicKeyCache[fullAlias] = pubKeyStr
            algorithmCache[fullAlias] = algorithm
            creationDateCache[fullAlias] = Date().toString().take(10)
            return pubKeyStr
        }

        /** 删除密钥的成员入口: 实现在 [SshKeyManager.deleteKeyImpl] (单测会 verify 本方法)。 */
        fun deleteKey(alias: String) = deleteKeyImpl(alias)

        /** 公钥读取的成员入口: 实现在 [SshKeyManager.getPublicKeyImpl] (单测会 mock 本方法)。 */
        fun getPublicKey(alias: String): String = getPublicKeyImpl(alias)

        /** JSch 身份注册的成员入口: 实现在 [SshKeyManager.createJSchIdentityImpl] (单测会 mock 本方法)。 */
        fun createJSchIdentity(
            jsch: JSch,
            alias: String,
        ): Boolean = createJSchIdentityImpl(jsch, alias)

        /**
         * 仅导入公钥 (无私钥), 用于服务器授权而不在本机保存私钥。
         */
        fun importPublicKey(
            alias: String,
            publicKeySsh: String,
        ): String {
            val fullAlias = "$aliasPrefix$alias"
            val safeName = fullAlias.replace("/", "_")
            if (File(importedKeysDir, safeName).exists() ||
                File(importedKeysDir, "$safeName.pub").exists() ||
                keyStore.containsAlias(fullAlias)
            ) {
                error("密钥别名已存在: $fullAlias")
            }

            val typeName = publicKeySsh.substringBefore(' ').trim()
            val algorithm =
                when (typeName) {
                    "ssh-rsa" -> "RSA"
                    "ssh-ed25519" -> "Ed25519"
                    else -> if (typeName.startsWith("ecdsa-")) "ECDSA" else typeName.ifEmpty { "未知" }
                }

            File(importedKeysDir, "$safeName.pub").writeText(publicKeySsh.trim() + "\n", StandardCharsets.UTF_8)
            File(importedKeysDir, "$safeName.pub.meta").writeText(
                "$algorithm\n${publicKeySsh.trim()}\n",
                StandardCharsets.UTF_8,
            )
            publicKeyCache[fullAlias] = publicKeySsh.trim()
            algorithmCache[fullAlias] = algorithm
            creationDateCache[fullAlias] = Date().toString().take(10)
            return publicKeySsh.trim()
        }

        fun getKeyKind(alias: String): KeyKind {
            val fullAlias = "$aliasPrefix$alias"
            val safeName = fullAlias.replace("/", "_")
            return when {
                File(importedKeysDir, safeName).exists() -> KeyKind.IMPORTED_PRIVATE
                File(importedKeysDir, "$safeName.pub").exists() -> KeyKind.IMPORTED_PUBLIC
                else -> KeyKind.GENERATED
            }
        }

        /**
         * 解析私钥 PEM (OpenSSH/PKCS8), 用 JSch 提取 SSH 公钥文本与算法名。
         * @return Pair<公钥SSH文本, 算法名>
         */
        internal fun parsePrivateKeyViaJsch(
            pem: String,
            passphrase: String?,
        ): Pair<String, String> {
            val jsch = JSch()
            val pass = passphrase?.toByteArray(StandardCharsets.UTF_8) ?: ByteArray(0)
            val keyPair =
                try {
                    com.jcraft.jsch.KeyPair
                        .load(jsch, pem.toByteArray(), pass)
                } catch (e: Exception) {
                    error("无法解析私钥: ${e.message}")
                }
            try {
                val blob = keyPair.getPublicKeyBlob() ?: error("无法提取公钥")
                val typeName = keyPair.getKeyTypeString()
                val pub = "$typeName ${Base64.encodeToString(blob, Base64.NO_WRAP)}"
                val algorithm =
                    when (typeName) {
                        "ssh-rsa" -> "RSA"
                        "ssh-ed25519" -> "Ed25519"
                        else -> {
                            if (typeName.startsWith("ecdsa-")) "ECDSA" else typeName
                        }
                    }
                return pub to algorithm
            } finally {
                runCatching { keyPair.dispose() }
            }
        }

        /** 用 Keystore AES 包装密钥加密导入的私钥 PEM 并落盘 */
        internal fun persistImportedKey(
            fullAlias: String,
            pem: String,
            passphrase: String?,
            pubKeyStr: String,
            algorithm: String,
        ) {
            val wrappingKey = getOrCreateImportWrapperKey()
            // 载荷: [passLen 4B][passBytes][pemBytes]
            val passBytes = passphrase?.toByteArray(StandardCharsets.UTF_8) ?: ByteArray(0)
            val pemBytes = pem.toByteArray(StandardCharsets.UTF_8)
            val payload =
                ByteArrayOutputStream()
                    .apply {
                        write(passBytes.size shr 24 and 0xFF)
                        write(passBytes.size shr 16 and 0xFF)
                        write(passBytes.size shr 8 and 0xFF)
                        write(passBytes.size and 0xFF)
                        write(passBytes)
                        write(pemBytes)
                    }.toByteArray()

            // 落盘前的最后一道闸门 (不依赖调用方): 超限载荷会被读取端判为解不开,
            // 一旦写下去就是"导入成功但永远认证失败"。
            requirePayloadSize(payload.size)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
            val ciphertext = cipher.doFinal(payload)

            val safeName = fullAlias.replace("/", "_")
            val file = File(importedKeysDir, safeName)
            file.writeBytes(cipher.iv + ciphertext)
            writeEncryptedMetaFile(File(importedKeysDir, "$safeName.meta"), "$algorithm\n$pubKeyStr\n")
        }

        /** AES-GCM 加密写 .meta 文件 */
        internal fun writeEncryptedMetaFile(
            file: File,
            content: String,
        ) {
            val wrappingKey = getOrCreateImportWrapperKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
            val ciphertext = cipher.doFinal(content.toByteArray(StandardCharsets.UTF_8))
            file.writeBytes(cipher.iv + ciphertext)
        }

        /** 读取 .meta 文件: 优先解密, 兼容旧版明文 */
        internal fun readEncryptedMetaFile(file: File): String? {
            if (!file.exists()) return null
            val data = file.readBytes()
            if (data.size < 12) return null
            // 旧版明文格式以可打印文本开头, 无 IV 前缀; 尝试解密, 失败则按明文处理
            return runCatching {
                val iv = data.copyOfRange(0, 12)
                val ciphertext = data.copyOfRange(12, data.size)
                val wrappingKey = getOrCreateImportWrapperKey()
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(128, iv))
                String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
            }.getOrElse {
                data.toString(StandardCharsets.UTF_8)
            }
        }

        // UI 导入与 SSH 线程加载会并发调用: containsAlias→generateKey 必须原子,
        // 否则并发 generate 会覆盖 Keystore 中的 wrapper key, 已导入私钥永久解不开。
        @Synchronized
        internal fun getOrCreateImportWrapperKey(): SecretKey {
            if (keyStore.containsAlias(importWrapperAlias)) {
                val entry =
                    keyStore.getEntry(importWrapperAlias, null) as? KeyStore.SecretKeyEntry
                        ?: error("无法读取导入密钥包装密钥")
                return entry.secretKey
            }
            val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            kg.init(
                KeyGenParameterSpec
                    .Builder(
                        importWrapperAlias,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            return kg.generateKey()
        }

        /** 导入的原始 PEM + 口令 + 算法 (内存缓存) */
        internal class ImportedPem(
            val pem: String,
            val passphrase: ByteArray?,
            val algorithm: String,
        )

        internal val importedPemCache = ConcurrentHashMap<String, ImportedPem>()

        /** 从磁盘解密并加载导入的私钥 PEM, 未找到返回 null */
        internal fun loadImportedPem(fullAlias: String): ImportedPem? {
            importedPemCache[fullAlias]?.let { return it }
            val safeName = fullAlias.replace("/", "_")
            val file = File(importedKeysDir, safeName)
            if (!file.exists()) return null
            return runCatching {
                // 长度闸门必须在 doFinal 之前: 旧实现先解密再 require, 既限不住解密分配,
                // 4096 的上限连 8k RSA / OpenSSH PEM 都装不下 (解出来就被判超限)
                require(file.length() <= GCM_IV_BYTES + MAX_IMPORTED_KEY_SIZE + GCM_TAG_BYTES) {
                    "imported key too large"
                }
                val data = file.readBytes()
                require(data.size >= GCM_IV_BYTES) { "data too short" }
                val iv = data.copyOfRange(0, GCM_IV_BYTES)
                val ciphertext = data.copyOfRange(GCM_IV_BYTES, data.size)
                require(ciphertext.size <= MAX_IMPORTED_KEY_SIZE + GCM_TAG_BYTES) { "imported key too large" }
                val wrappingKey = getOrCreateImportWrapperKey()
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(128, iv))
                val payload = cipher.doFinal(ciphertext)
                require(payload.size <= MAX_IMPORTED_KEY_SIZE) { "imported key too large" }
                val passLen =
                    ((payload[0].toInt() and 0xFF) shl 24) or
                        ((payload[1].toInt() and 0xFF) shl 16) or
                        ((payload[2].toInt() and 0xFF) shl 8) or
                        (payload[3].toInt() and 0xFF)
                var pos = 4
                require(passLen >= 0 && pos + passLen <= payload.size) { "invalid passphrase length" }
                val pass = payload.copyOfRange(pos, pos + passLen)
                pos += passLen
                val pem = String(payload.copyOfRange(pos, payload.size), StandardCharsets.UTF_8)
                val algorithm = readImportedAlgorithm(safeName)
                ImportedPem(pem, if (passLen > 0) pass else null, algorithm).also {
                    importedPemCache[fullAlias] = it
                }
            }.getOrNull()
        }

        internal fun readImportedAlgorithm(safeName: String): String {
            val metaFile = File(importedKeysDir, "$safeName.meta")
            return readEncryptedMetaFile(metaFile)?.lineSequence()?.firstOrNull() ?: "ECDSA"
        }

        /**
         * 生物识别录入变更会让 `setInvalidatedByBiometricEnrollment` 的 key 永久失效。
         * 只写 logcat 等于用户永远不知道为什么连不上 (无 adb 现场唯一可见面是应用内日志)。
         */
        internal fun reportInvalidatedKey(e: Exception) {
            VpnController.appLogThrottled(
                "SSH 密钥已失效 · 需在密钥管理重新生成或重新导入 — ${e.javaClass.simpleName}",
                level = LogLevel.WARNING,
                throttleKey = "SSH 密钥已失效",
            )
            Log.e("SshKeyManager", "SSH key invalidated: ${e.message}", e)
        }

        companion object {
            // 生成密钥的算法选择。**数值保持历史兼容** (0=P-256 已停用, 1=RSA, 2=P-384, 3=Ed25519):
            // 这些 Int 会经 ViewModel/旧 SavedState 传递, 重排会让“上次的选择”指向别的算法。
            // UI 不再列出 P-256, 生成入口也由 requireGeneratableKeyAlgorithm 显式拒绝它。
            const val ALG_ECDSA_P256 = 0
            const val ALG_RSA4096 = 1
            const val ALG_ECDSA_P384 = 2
            const val ALG_ED25519 = 3

            /**
             * 新建密钥的默认算法 = OpenSSH master `ssh-keygen` 的新默认 (ecdsa / nistp384)。
             * P-256 (128-bit 安全级) 不再提供生成; Ed25519 虽也好, 但 AndroidKeyStore 的
             * Ed25519 支持依赖设备/版本, 而 P-384 全平台可用。
             */
            const val DEFAULT_ALGORITHM = ALG_ECDSA_P384

            /** RSA 位数 (OpenSSH master 默认已是 3072; 这里取 4096, 兼顾寿命与生成耗时)。 */
            const val RSA_KEY_BITS = 4096

            // PEM 缓存最大条目数，防止内存泄漏
            internal const val MAX_PEM_CACHE_SIZE = 10

            // 落盘格式 = 12B IV + ciphertext, ciphertext = payload + 16B GCM tag
            private const val GCM_IV_BYTES = 12
            private const val GCM_TAG_BYTES = 16
        }
    }

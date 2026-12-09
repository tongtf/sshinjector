package cn.srv0.sshinjector.data.remote.ssh

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.ui.viewmodel.LogLevel
import com.jcraft.jsch.JSch
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.interfaces.ECKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.UUID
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
        private val keyStore: KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        private val aliasPrefix = "ssh_key_"
        private val importWrapperAlias = "ssh_import_wrapper_aes"
        private val importedKeysDir: File = File(context.filesDir, "imported_keys").apply { mkdirs() }
        private val generatedKeysDir: File = File(context.filesDir, "generated_keys").apply { mkdirs() }

        private val publicKeyCache = ConcurrentHashMap<String, String>()
        private val algorithmCache = ConcurrentHashMap<String, String>()
        private val creationDateCache = ConcurrentHashMap<String, String>()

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
        private fun parsePrivateKeyViaJsch(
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
        private fun persistImportedKey(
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
        private fun writeEncryptedMetaFile(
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
        private fun readEncryptedMetaFile(file: File): String? {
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
        private fun getOrCreateImportWrapperKey(): SecretKey {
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
        private class ImportedPem(
            val pem: String,
            val passphrase: ByteArray?,
            val algorithm: String,
        )

        private val importedPemCache = ConcurrentHashMap<String, ImportedPem>()

        /** 从磁盘解密并加载导入的私钥 PEM, 未找到返回 null */
        private fun loadImportedPem(fullAlias: String): ImportedPem? {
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

        private fun readImportedAlgorithm(safeName: String): String {
            val metaFile = File(importedKeysDir, "$safeName.meta")
            return readEncryptedMetaFile(metaFile)?.lineSequence()?.firstOrNull() ?: "ECDSA"
        }

        /**
         * 生物识别录入变更会让 `setInvalidatedByBiometricEnrollment` 的 key 永久失效。
         * 只写 logcat 等于用户永远不知道为什么连不上 (无 adb 现场唯一可见面是应用内日志)。
         */
        private fun reportInvalidatedKey(e: Exception) {
            VpnController.appLogThrottled(
                "SSH 密钥已失效 · 需在密钥管理重新生成或重新导入 — ${e.javaClass.simpleName}",
                level = LogLevel.WARNING,
                throttleKey = "SSH 密钥已失效",
            )
            Log.e("SshKeyManager", "SSH key invalidated: ${e.message}", e)
        }

        fun getPrivateKeyForAuth(alias: String): PrivateKey? {
            val fullAlias = "$aliasPrefix$alias"

            return try {
                // 导入密钥由 JSch 用 PEM 直接签名, 不走 JCA PrivateKey
                if (loadImportedPem(fullAlias) != null) {
                    return null
                }
                // Ed25519 密钥存储在文件中 (AES-GCM 加密, 需解密后还原 PKCS8)
                val safeName = fullAlias.replace("/", "_")
                val keyFile = File(generatedKeysDir, safeName)
                if (keyFile.exists()) {
                    Log.d("SshKeyManager", "Loading Ed25519 key from file")
                    val data = keyFile.readBytes()
                    val iv = data.copyOfRange(0, 12)
                    val ciphertext = data.copyOfRange(12, data.size)
                    val wrappingKey = getOrCreateImportWrapperKey()
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(128, iv))
                    val keyBytes = cipher.doFinal(ciphertext)
                    val kf = KeyFactory.getInstance("Ed25519")
                    return kf.generatePrivate(java.security.spec.PKCS8EncodedKeySpec(keyBytes))
                }
                if (keyStore.containsAlias(fullAlias)) {
                    Log.d("SshKeyManager", "Key exists in KeyStore, attempting to get entry")
                    val entry = keyStore.getEntry(fullAlias, null) as? KeyStore.PrivateKeyEntry
                    if (entry != null) {
                        Log.d("SshKeyManager", "Successfully got private key entry")
                        entry.privateKey
                    } else {
                        Log.e("SshKeyManager", "Failed to get PrivateKeyEntry")
                        null
                    }
                } else {
                    Log.e("SshKeyManager", "Key not found in KeyStore")
                    null
                }
            } catch (e: android.security.keystore.KeyPermanentlyInvalidatedException) {
                reportInvalidatedKey(e)
                null
            } catch (e: java.security.UnrecoverableKeyException) {
                reportInvalidatedKey(e)
                null
            } catch (e: Exception) {
                Log.e("SshKeyManager", "Failed to get private key: ${e.message}", e)
                null
            }
        }

        fun getPublicKey(alias: String): String {
            val fullAlias = "$aliasPrefix$alias"
            publicKeyCache[fullAlias]?.let { return it }

            // 导入私钥: 从 meta 文件恢复公钥
            val safeName = fullAlias.replace("/", "_")
            val metaFile = File(importedKeysDir, "$safeName.meta")
            val metaContent = readEncryptedMetaFile(metaFile)
            if (metaContent != null) {
                val lines = metaContent.lineSequence().toList()
                if (lines.size >= 2) {
                    val str = lines[1]
                    publicKeyCache[fullAlias] = str
                    return str
                }
            }

            // 仅公钥: 直接读 .pub 文件
            val pubFile = File(importedKeysDir, "$safeName.pub")
            if (pubFile.exists()) {
                val str = pubFile.readText(StandardCharsets.UTF_8).trim()
                publicKeyCache[fullAlias] = str
                return str
            }

            val entry =
                keyStore.getEntry(fullAlias, null) as? KeyStore.PrivateKeyEntry
                    ?: error("密钥不存在: $fullAlias")
            val pubKey =
                entry.certificate?.publicKey
                    ?: error("无法提取公钥 (请重新生成密钥)")
            val str = encodePublicKeyToOpenSSH(pubKey)
            publicKeyCache[fullAlias] = str
            return str
        }

        fun getKeyAlgorithm(alias: String): String {
            val fullAlias = "$aliasPrefix$alias"
            algorithmCache[fullAlias]?.let { return it }

            val safeName = fullAlias.replace("/", "_")
            val metaFile = File(importedKeysDir, "$safeName.meta")
            val pubMetaFile = File(importedKeysDir, "$safeName.pub.meta")
            val firstLine =
                when {
                    metaFile.exists() -> readEncryptedMetaFile(metaFile)?.lineSequence()?.firstOrNull()
                    pubMetaFile.exists() -> pubMetaFile.readText(StandardCharsets.UTF_8).lineSequence().firstOrNull()
                    else -> null
                }
            // 必须缓存: 读 .meta 每次都要 AES-GCM 解密 (还要取一次 Keystore wrapper key),
            // 不缓存等于每帧列表都重解一次密
            if (firstLine != null) {
                algorithmCache[fullAlias] = firstLine
                return firstLine
            }

            val entry = keyStore.getEntry(fullAlias, null) as? KeyStore.PrivateKeyEntry
            // Android Keystore 对 ECDSA P-256/P-384 的 getAlgorithm() 都只返回 "EC" —— 旧版直接
            // 把它缓存下来, 于是重启后 P-384 密钥在列表里显示成和旧 P-256 一样的 "EC"。
            // 实际曲线要看 ECKey.params.order.bitLength(), 不是 getAlgorithm()。
            val description =
                describeKeystoreKeyAlgorithm(entry?.certificate?.publicKey, entry?.privateKey)
            if (description != null) algorithmCache[fullAlias] = description
            return description ?: "未知"
        }

        fun getKeyCreationDate(alias: String): String {
            val fullAlias = "$aliasPrefix$alias"
            creationDateCache[fullAlias]?.let { return it }
            return keyStore.getCreationDate(fullAlias)?.toString()?.take(10) ?: "未知"
        }

        fun hasKey(alias: String): Boolean {
            val fullAlias = "$aliasPrefix$alias"
            if (keyStore.containsAlias(fullAlias)) return true
            val safeName = fullAlias.replace("/", "_")
            return File(importedKeysDir, safeName).exists() || File(importedKeysDir, "$safeName.pub").exists()
        }

        fun deleteKey(alias: String) {
            val fullAlias = "$aliasPrefix$alias"
            keyStore.deleteEntry(fullAlias)
            importedPemCache.remove(fullAlias)
            publicKeyCache.remove(fullAlias)
            algorithmCache.remove(fullAlias)
            creationDateCache.remove(fullAlias)
            val safeName = fullAlias.replace("/", "_")
            File(importedKeysDir, safeName).delete()
            File(importedKeysDir, "$safeName.meta").delete()
            File(importedKeysDir, "$safeName.pub").delete()
            File(importedKeysDir, "$safeName.pub.meta").delete()
            // 删除 Ed25519 密钥文件
            File(generatedKeysDir, safeName).delete()
            File(generatedKeysDir, "$safeName.pub").delete()
        }

        fun canAccessKey(alias: String): Boolean = getPrivateKeyForAuth(alias) != null

        /**
         * 查询密钥是否要求用户认证(生物识别/锁屏)才能签名。
         * KeyInfo 读取异常时**按受保护处理** (fail-closed): 误弹一次验证框是轻代价,
         * 反向误判 (异常→未保护) 会让生物识别门禁被静默跳过。
         */
        fun isBiometricProtected(alias: String): Boolean {
            val fullAlias = "$aliasPrefix$alias"
            return runCatching {
                val entry = keyStore.getEntry(fullAlias, null) as? KeyStore.PrivateKeyEntry ?: return false
                val kf = KeyFactory.getInstance(entry.privateKey.algorithm, "AndroidKeyStore")
                val keyInfo = kf.getKeySpec(entry.privateKey, android.security.keystore.KeyInfo::class.java)
                keyInfo.isUserAuthenticationRequired
            }.getOrElse { e ->
                Log.w("SshKeyManager", "isBiometricProtected failed for $fullAlias, assuming protected: $e")
                true
            }
        }

        fun deleteAllKeys() {
            val aliases = listKeyAliases()
            aliases.forEach { deleteKey(it) }
            Log.d("SshKeyManager", "Deleted ${aliases.size} keys")
        }

        fun listKeyAliases(): List<String> {
            val keystoreAliases =
                keyStore
                    .aliases()
                    .asSequence()
                    .filter { it.startsWith(aliasPrefix) }
                    .map { it.substring(aliasPrefix.length) }
            val importedFileAliases =
                importedKeysDir
                    .listFiles()
                    ?.asSequence()
                    ?.filter { it.isFile && !it.name.endsWith(".meta") }
                    ?.map {
                        val name = if (it.name.endsWith(".pub")) it.name.removeSuffix(".pub") else it.name
                        name.substring(aliasPrefix.length)
                    }
                    ?: emptySequence()
            return (keystoreAliases + importedFileAliases).distinct().toList()
        }

        fun sign(
            alias: String,
            data: ByteArray,
        ): ByteArray {
            val privateKey =
                getPrivateKeyForAuth(alias)
                    ?: error("无法访问私钥: $alias")
            val algorithm =
                when (privateKey.algorithm) {
                    "EC" -> "SHA256withECDSA"
                    "RSA" -> "SHA256withRSA"
                    "Ed25519" -> "Ed25519"
                    else -> "SHA256withECDSA"
                }
            val sig = java.security.Signature.getInstance(algorithm)
            sig.initSign(privateKey)
            sig.update(data)
            return sig.sign()
        }

        private fun encodePublicKeyToOpenSSH(publicKey: PublicKey): String {
            val (algorithm, keyBytes) =
                when (publicKey) {
                    is java.security.interfaces.ECPublicKey -> {
                        // 用曲线阶位数判断, 不用仿射 X 的 bitLength(): P-384 的 X 坐标理论上
                        // 可能高位为 0 而 <320, 那样会把真正的 P-384 误编码成 nistp256。
                        val keyBits = (publicKey as ECKey).params.order.bitLength()
                        val coordSize = if (keyBits > ECDSA_P384_MIN_BITS) 48 else 32
                        val algName = if (coordSize == 48) "ecdsa-sha2-nistp384" else "ecdsa-sha2-nistp256"
                        val curveName = if (coordSize == 48) "nistp384" else "nistp256"

                        val x =
                            publicKey.w.affineX
                                .toByteArray()
                                .let { AndroidKeyStoreIdentity.trimLeadingZero(it, coordSize) }
                        val y =
                            publicKey.w.affineY
                                .toByteArray()
                                .let { AndroidKeyStoreIdentity.trimLeadingZero(it, coordSize) }

                        val blob = ByteArrayOutputStream()
                        writeString(blob, algName.toByteArray())

                        if (useLegacyEcdsaFormat) {
                            val point =
                                ByteArray(coordSize * 2).also {
                                    System.arraycopy(x, 0, it, 0, coordSize)
                                    System.arraycopy(y, 0, it, coordSize, coordSize)
                                }
                            writeString(blob, point)
                        } else {
                            writeString(blob, curveName.toByteArray())
                            val point =
                                ByteArray(1 + coordSize * 2).also {
                                    it[0] = 0x04
                                    System.arraycopy(x, 0, it, 1, coordSize)
                                    System.arraycopy(y, 0, it, 1 + coordSize, coordSize)
                                }
                            writeString(blob, point)
                        }
                        algName to blob.toByteArray()
                    }
                    is java.security.interfaces.RSAPublicKey -> {
                        // RSA: SSH 格式是 [string 'ssh-rsa'] [mpint e] [mpint n]
                        // 注意: X.509 格式是 (n, e)，SSH 格式是 (e, n)
                        val blob = ByteArrayOutputStream()
                        writeString(blob, "ssh-rsa".toByteArray())
                        writeString(blob, publicKey.publicExponent.toByteArray())
                        writeString(blob, publicKey.modulus.toByteArray())
                        "ssh-rsa" to blob.toByteArray()
                    }
                    else -> {
                        // Ed25519 或其他未知算法
                        when (publicKey.algorithm) {
                            "Ed25519" -> {
                                // Ed25519: [string 'ssh-ed25519'] [string 32-byte key]
                                val encoded = publicKey.encoded
                                val ed25519KeyBytes =
                                    if (encoded.size >= 44) {
                                        encoded.takeLast(32).toByteArray()
                                    } else {
                                        encoded
                                    }
                                val blob = ByteArrayOutputStream()
                                writeString(blob, "ssh-ed25519".toByteArray())
                                writeString(blob, ed25519KeyBytes)
                                "ssh-ed25519" to blob.toByteArray()
                            }
                            else -> {
                                // 其他算法，尝试通用格式
                                val blob = ByteArrayOutputStream()
                                val algoBytes = publicKey.algorithm.toByteArray(StandardCharsets.US_ASCII)
                                writeString(blob, algoBytes)
                                writeString(blob, publicKey.encoded)
                                publicKey.algorithm to blob.toByteArray()
                            }
                        }
                    }
                }

            val encoded = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
            return "$algorithm $encoded ${generatedKeyComment(publicKey)}"
        }

        private fun writeString(
            out: ByteArrayOutputStream,
            data: ByteArray,
        ) {
            val len = data.size
            out.write(len shr 24 and 0xFF)
            out.write(len shr 16 and 0xFF)
            out.write(len shr 8 and 0xFF)
            out.write(len and 0xFF)
            out.write(data)
        }

        fun createJSchIdentity(
            jsch: JSch,
            alias: String,
        ): Boolean {
            val fullAlias = "$aliasPrefix$alias"

            // 导入密钥: 直接交 JSch 用原始 PEM 解析 (支持 OpenSSH/PKCS8/加密)
            loadImportedPem(fullAlias)?.let { imported ->
                return try {
                    jsch.addIdentity(
                        fullAlias,
                        imported.pem.toByteArray(StandardCharsets.UTF_8),
                        null,
                        imported.passphrase,
                    )
                    Log.d("SshKeyManager", "Added imported identity")
                    true
                } catch (e: Exception) {
                    Log.e("SshKeyManager", "Failed to add imported identity: ${e.message}", e)
                    false
                }
            }

            val privateKey = getPrivateKeyForAuth(alias)
            if (privateKey == null) {
                Log.e("SshKeyManager", "Private key is null")
                return false
            }

            try {
                logKeyAuthInfo(fullAlias, privateKey)

                // 尝试获取私钥编码
                val keyBytes = privateKey.encoded
                if (keyBytes != null) {
                    val pemPrivateKey = convertToPem("PRIVATE KEY", keyBytes)
                    jsch.addIdentity(fullAlias, pemPrivateKey.toByteArray(), null, null)
                    Log.d("SshKeyManager", "Added identity using PEM format")
                    return true
                }

                // Hardware-backed key: .encoded is null, use AndroidKeyStoreIdentity
                Log.d("SshKeyManager", "Private key.encoded is null, using AndroidKeyStoreIdentity")
                val entry =
                    keyStore.getEntry(fullAlias, null) as? KeyStore.PrivateKeyEntry
                        ?: error("KeyStore entry not found")
                val cert = entry.certificate ?: error("Certificate not found")
                val pubKey = cert.publicKey

                val publicKeyBytes =
                    when (pubKey) {
                        is java.security.interfaces.ECPublicKey ->
                            AndroidKeyStoreIdentity.buildEcdsaPublicKeyBlob(pubKey)
                        is java.security.interfaces.RSAPublicKey ->
                            AndroidKeyStoreIdentity.buildRsaPublicKeyBlob(pubKey)
                        is java.security.interfaces.EdECPublicKey ->
                            AndroidKeyStoreIdentity.buildEd25519PublicKeyBlob(pubKey)
                        else -> {
                            // 尝试通过算法名判断
                            when (pubKey.algorithm) {
                                "Ed25519" -> AndroidKeyStoreIdentity.buildEd25519PublicKeyBlob(pubKey)
                                else -> error("Unsupported key type")
                            }
                        }
                    }

                val identity = AndroidKeyStoreIdentity(fullAlias, privateKey, publicKeyBytes)
                jsch.addIdentity(identity, null)
                Log.d("SshKeyManager", "Added identity using AndroidKeyStoreIdentity")
                return true
            } catch (e: Exception) {
                Log.e("SshKeyManager", "Failed to add identity to JSch: ${e.message}", e)
                return false
            }
        }

        private fun logKeyAuthInfo(
            ignoredFullAlias: String,
            privateKey: PrivateKey,
        ) {
            try {
                val kf = KeyFactory.getInstance(privateKey.algorithm, "AndroidKeyStore")
                val keyInfo = kf.getKeySpec(privateKey, android.security.keystore.KeyInfo::class.java)
                if (keyInfo != null) {
                    Log.d(
                        "SshKeyManager",
                        "KeyInfo: authRequired=${keyInfo.isUserAuthenticationRequired}, " +
                            "authType=0x${keyInfo.userAuthenticationType.toString(16)}, " +
                            "authValidityForEncryption=${keyInfo.userAuthenticationValidityDurationSeconds}",
                    )
                }
            } catch (e: Exception) {
                Log.d("SshKeyManager", "KeyInfo unavailable: ${e.message}")
            }
        }

        private fun convertToPem(
            header: String,
            data: ByteArray,
        ): String {
            val encoded = Base64.encodeToString(data, Base64.NO_WRAP)
            return buildString {
                appendLine("-----BEGIN $header-----")
                encoded.chunked(64).forEach { line ->
                    appendLine(line)
                }
                appendLine("-----END $header-----")
            }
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
            private const val MAX_PEM_CACHE_SIZE = 10

            // 落盘格式 = 12B IV + ciphertext, ciphertext = payload + 16B GCM tag
            private const val GCM_IV_BYTES = 12
            private const val GCM_TAG_BYTES = 16
        }
    }

/**
 * 生成密钥的算法闸门: **P-256 不再提供生成** (128-bit 安全级), 也不允许未知算法静默回落到 P-256。
 *
 * 存量 P-256 密钥/导入的 P-256 私钥仍然可用 —— 这里只挡“新建”, 不动读取/签名路径。
 * 数值常量保持历史兼容 (0 仍是旧 P-256), 但 UI 不会列出它, 这里再挡一层, 防止绕过 UI 调用。
 */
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
private fun requirePayloadSize(payloadSize: Int) {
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

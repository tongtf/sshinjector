package cn.srv0.sshinjector.data.remote.ssh

import android.util.Log
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

internal fun SshKeyManager.getPrivateKeyForAuth(alias: String): PrivateKey? {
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

internal fun SshKeyManager.getPublicKeyImpl(alias: String): String {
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

internal fun SshKeyManager.getKeyAlgorithm(alias: String): String {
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

internal fun SshKeyManager.getKeyCreationDate(alias: String): String {
    val fullAlias = "$aliasPrefix$alias"
    creationDateCache[fullAlias]?.let { return it }
    return keyStore.getCreationDate(fullAlias)?.toString()?.take(10) ?: "未知"
}

internal fun SshKeyManager.hasKey(alias: String): Boolean {
    val fullAlias = "$aliasPrefix$alias"
    if (keyStore.containsAlias(fullAlias)) return true
    val safeName = fullAlias.replace("/", "_")
    return File(importedKeysDir, safeName).exists() || File(importedKeysDir, "$safeName.pub").exists()
}

internal fun SshKeyManager.deleteKeyImpl(alias: String) {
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

internal fun SshKeyManager.canAccessKey(alias: String): Boolean = getPrivateKeyForAuth(alias) != null

/**
 * 查询密钥是否要求用户认证(生物识别/锁屏)才能签名。
 * KeyInfo 读取异常时**按受保护处理** (fail-closed): 误弹一次验证框是轻代价,
 * 反向误判 (异常→未保护) 会让生物识别门禁被静默跳过。
 */
internal fun SshKeyManager.isBiometricProtected(alias: String): Boolean {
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

internal fun SshKeyManager.deleteAllKeys() {
    val aliases = listKeyAliases()
    aliases.forEach { deleteKey(it) }
    Log.d("SshKeyManager", "Deleted ${aliases.size} keys")
}

internal fun SshKeyManager.listKeyAliases(): List<String> {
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
            // 原子写先在同目录落 `<目标名>.<random>.tmp` 再 rename (JschKnownHosts.atomicWrite):
            // 在途写或崩溃残留的 .tmp 不是密钥, 列成别名会让 UI 出现幽灵条目, 且对它执行
            // 删除会与待执行的 rename 竞态 (源文件被删 → 那次写入必然失败)。
            // 合法别名只可能是 key_<hex> / imported_<millis> / server_key_<hex>, 不会以 .tmp 结尾。
            ?.filter { it.isFile && !it.name.endsWith(".meta") && !it.name.endsWith(".tmp") }
            ?.map {
                val name = if (it.name.endsWith(".pub")) it.name.removeSuffix(".pub") else it.name
                name.substring(aliasPrefix.length)
            }
            ?: emptySequence()
    return (keystoreAliases + importedFileAliases).distinct().toList()
}

internal fun SshKeyManager.sign(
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

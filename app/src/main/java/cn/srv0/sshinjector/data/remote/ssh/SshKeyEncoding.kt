package cn.srv0.sshinjector.data.remote.ssh

import android.util.Base64
import android.util.Log
import com.jcraft.jsch.JSch
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.interfaces.ECKey
import java.security.interfaces.RSAPublicKey

internal fun SshKeyManager.encodePublicKeyToOpenSSH(publicKey: PublicKey): String {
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

internal fun SshKeyManager.writeString(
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

internal fun SshKeyManager.createJSchIdentityImpl(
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

internal fun SshKeyManager.logKeyAuthInfo(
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

internal fun SshKeyManager.convertToPem(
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

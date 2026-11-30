package cn.srv0.sshinjector

import cn.srv0.sshinjector.data.remote.ssh.buildEcdsaSignatureBlob
import cn.srv0.sshinjector.data.remote.ssh.buildEd25519SignatureBlob
import cn.srv0.sshinjector.data.remote.ssh.buildRawSignatureBlob
import cn.srv0.sshinjector.data.remote.ssh.ecdsaDigestForCurveSize
import cn.srv0.sshinjector.data.remote.ssh.parseDerSignature
import cn.srv0.sshinjector.data.remote.ssh.rsaSignAlg
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * T-04: Android Keystore 硬件密钥必须产出符合 SSH 规范的签名 blob
 * (`string alg ‖ string rawSignature`), 而不是裸签名。
 * 只测抽出的纯函数 (不触 Keystore, 无法在 JVM 单测)。
 */
class AndroidKeyStoreSignatureBlobTest {
    @Test
    fun `rsa signature blob is string alg + string sig`() {
        val rawSig = byteArrayOf(0x0A, 0x0B, 0x0C, 0x0D)
        val alg = "rsa-sha2-256"
        val expected = sshString(alg.toByteArray(Charsets.UTF_8)) + sshString(rawSig)
        assertArrayEquals(expected, buildRawSignatureBlob(alg, rawSig))
    }

    @Test
    fun `rsa signature is not raw`() {
        val algs = listOf("rsa-sha2-256", "rsa-sha2-512", "ssh-rsa")
        val rawSig = ByteArray(256) { (it and 0xFF).toByte() }
        for (alg in algs) {
            val blob = buildRawSignatureBlob(alg, rawSig)
            // 长度必须大于裸签名, 且头 4 字节是 alg 的 big-endian 长度前缀
            assertTrue("blob must wrap the raw sig for $alg", blob.size > rawSig.size)
            assertEquals(alg.toByteArray(Charsets.UTF_8).size.toLong(), readU32BE(blob, 0))
            assertEquals(alg, firstSshString(blob))
            // 前 12 字节应等于 `len ‖ alg`（"rsa-sha2-256" 长度 = 0x0c）
            assertArrayEquals(sshString(alg.toByteArray(Charsets.UTF_8)), blob.copyOfRange(0, 4 + alg.length))
        }
    }

    @Test
    fun `ec blob outer string equals negotiated alg`() {
        // DER SEQUENCE { INTEGER 1, INTEGER 2 }
        val derSig = byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x02)
        val blob = buildEcdsaSignatureBlob("ecdsa-sha2-nistp384", derSig)
        assertEquals("ecdsa-sha2-nistp384", firstSshString(blob))
    }

    @Test
    fun `ec blob inner decodes to two mpints matching the der integers`() {
        // DER SEQUENCE { INTEGER 01, INTEGER 02 }
        val derSig = byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x02)
        val (alg, r, s) = parseEcdsaBlob(buildEcdsaSignatureBlob("ecdsa-sha2-nistp384", derSig))

        assertEquals("ecdsa-sha2-nistp384", alg)
        // 内层必须是 `mpint r ‖ mpint s`, 不是把整段 DER 塞进外层 string
        assertArrayEquals(unsigned(byteArrayOf(0x01)), unsigned(r))
        assertArrayEquals(unsigned(byteArrayOf(0x02)), unsigned(s))
        val (derR, derS) = parseDerSignature(derSig)
        assertArrayEquals("mpint r 必须等于 DER r", unsigned(derR), unsigned(r))
        assertArrayEquals("mpint s 必须等于 DER s", unsigned(derS), unsigned(s))
    }

    @Test
    fun `mpint keeps a leading zero when r has its high bit set`() {
        // DER INTEGER 用前导 0x00 表示正数: r = 0x008001, s = 0x05
        val derSig = byteArrayOf(0x30, 0x08, 0x02, 0x03, 0x00, 0x80.toByte(), 0x01, 0x02, 0x01, 0x05)
        val (_, r, s) = parseEcdsaBlob(buildEcdsaSignatureBlob("ecdsa-sha2-nistp384", derSig))

        // mpint 的符号要求: 最高位为 1 必须补前导 0x00, 否则对端按负数读
        assertEquals("mpint r 必须带符号前缀", 0x00, r[0].toInt())
        assertEquals(3, r.size)
        assertArrayEquals(byteArrayOf(0x00, 0x80.toByte(), 0x01), r)
        assertArrayEquals(unsigned(byteArrayOf(0x00, 0x80.toByte(), 0x01)), unsigned(r))
        assertArrayEquals(byteArrayOf(0x05), s)
    }

    @Test
    fun `multi byte der sequence length is honoured`() {
        val r = ByteArray(64) { (it + 1).toByte() } // 首字节 0x01, mpint 无需补前导 0x00
        val s = ByteArray(64) { (it + 1).toByte() }
        val derSig = derSequence(r, s)
        assertEquals("DSL: 必须走 0x81 多字节长度分支", 0x81, derSig[1].toInt() and 0xFF)

        val (_, parsedR, parsedS) = parseEcdsaBlob(buildEcdsaSignatureBlob("ecdsa-sha2-nistp384", derSig))
        assertArrayEquals(r, parsedR)
        assertArrayEquals(s, parsedS)
    }

    @Test
    fun `parseDerSignature returns the raw integer bytes including sign padding`() {
        val der = byteArrayOf(0x30, 0x08, 0x02, 0x03, 0x00, 0x80.toByte(), 0x01, 0x02, 0x01, 0x05)
        val (r, s) = parseDerSignature(der)

        assertArrayEquals(byteArrayOf(0x00, 0x80.toByte(), 0x01), r)
        assertArrayEquals(byteArrayOf(0x05), s)
    }

    @Test
    fun `parseDerSignature handles multi byte length`() {
        val r = ByteArray(64) { (it + 2).toByte() }
        val s = ByteArray(64) { (it + 3).toByte() }
        val (parsedR, parsedS) = parseDerSignature(derSequence(r, s))

        assertArrayEquals(r, parsedR)
        assertArrayEquals(s, parsedS)
    }

    @Test
    fun `ed25519 blob outer string is ssh-ed25519`() {
        val rawSig = ByteArray(64) { (it and 0xFF).toByte() }
        val blob = buildEd25519SignatureBlob("ssh-ed25519", rawSig)
        assertEquals("ssh-ed25519", firstSshString(blob))
        // 64 字节裸签名原样透传: 外层 string alg + 内层 string rawSig
        assertArrayEquals(sshString("ssh-ed25519".toByteArray(Charsets.UTF_8)) + sshString(rawSig), blob)
    }

    @Test
    fun `curve size selects digest matching declared curve`() {
        assertEquals("SHA256withECDSA", ecdsaDigestForCurveSize(256))
        assertEquals("SHA384withECDSA", ecdsaDigestForCurveSize(384))
        assertEquals("SHA384withECDSA", ecdsaDigestForCurveSize(521))
    }

    @Test
    fun `rsa negotiated alg maps to jca digest`() {
        assertEquals("SHA512withRSA", rsaSignAlg("rsa-sha2-512"))
        assertEquals("SHA256withRSA", rsaSignAlg("rsa-sha2-256"))
        assertEquals("SHA1withRSA", rsaSignAlg("ssh-rsa"))
    }

    /** Tiny SSH string encoder: big-endian u32 length prefix + data. */
    private fun sshString(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val len = data.size
        out.write(len ushr 24 and 0xFF)
        out.write(len ushr 16 and 0xFF)
        out.write(len ushr 8 and 0xFF)
        out.write(len and 0xFF)
        out.write(data)
        return out.toByteArray()
    }

    /** First SSH string of a blob, decoded as UTF-8. */
    private fun firstSshString(blob: ByteArray): String {
        val len = readU32BE(blob, 0).toInt()
        return String(blob, 4, len, Charsets.UTF_8)
    }

    /**
     * 把 ECDSA SSH 签名 blob (`string alg ‖ string (mpint r ‖ mpint s)`) 解成三段。
     *
     * 结构上的 `require` 就是断言本身: 若生产代码把整段 DER 直接塞进外层 string
     * (外层 string 长度 = DER 长度), 内层按 mpint 读会立刻长度越界 → 用例失败。
     */
    private fun parseEcdsaBlob(blob: ByteArray): Triple<String, ByteArray, ByteArray> {
        var pos = 0

        fun readString(): ByteArray {
            require(pos + 4 <= blob.size) { "truncated string length at $pos (blob ${blob.size})" }
            val len = ByteBuffer.wrap(blob, pos, 4).order(ByteOrder.BIG_ENDIAN).int
            pos += 4
            require(len >= 0 && pos + len <= blob.size) { "bad string length $len at $pos (blob ${blob.size})" }
            return blob.copyOfRange(pos, pos + len).also { pos += len }
        }

        val alg = String(readString(), Charsets.UTF_8)
        val inner = readString()
        require(pos == blob.size) { "trailing bytes after inner string ($pos/${blob.size})" }

        var ip = 0

        fun readMpInt(): ByteArray {
            require(ip + 4 <= inner.size) { "truncated mpint length at $ip (inner ${inner.size})" }
            val len = ByteBuffer.wrap(inner, ip, 4).order(ByteOrder.BIG_ENDIAN).int
            ip += 4
            require(len > 0 && ip + len <= inner.size) { "bad mpint length $len at $ip (inner ${inner.size})" }
            return inner.copyOfRange(ip, ip + len).also { ip += len }
        }

        val r = readMpInt()
        val s = readMpInt()
        require(ip == inner.size) { "trailing bytes after mpint s ($ip/${inner.size})" }
        return Triple(alg, r, s)
    }

    /** 去掉 DER 的符号补零, 让同一个正数的两种编码 (带/不带前导 0x00) 可比。 */
    private fun unsigned(bytes: ByteArray): ByteArray {
        var start = 0
        while (start < bytes.size - 1 && bytes[start].toInt() == 0) start++
        return bytes.copyOfRange(start, bytes.size)
    }

    /** DER `SEQUENCE { INTEGER r, INTEGER s }`; 内容 > 127 字节时用 0x81 多字节长度。 */
    private fun derSequence(
        r: ByteArray,
        s: ByteArray,
    ): ByteArray {
        val content = ByteArrayOutputStream()
        content.write(0x02)
        content.write(r.size)
        content.write(r)
        content.write(0x02)
        content.write(s.size)
        content.write(s)
        val body = content.toByteArray()
        val header =
            if (body.size < 0x80) {
                byteArrayOf(0x30, body.size.toByte())
            } else {
                byteArrayOf(0x30, 0x81.toByte(), body.size.toByte())
            }
        return header + body
    }

    /** Read a big-endian u32 at [offset] as an unsigned long. */
    private fun readU32BE(
        buf: ByteArray,
        offset: Int,
    ): Long =
        ByteBuffer
            .wrap(buf, offset, 4)
            .order(ByteOrder.BIG_ENDIAN)
            .int
            .toLong() and 0xFFFF_FFFFL
}

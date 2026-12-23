package cn.srv0.sshinjector.data.remote.ssh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Base64
import kotlin.random.Random

/**
 * [KnownHostsV2Codec] 的纯 JVM 测试: 规范化、fail-closed、原文保留与 v1 兼容边界。
 *
 * 测试里的 blob/指纹都是**独立实现** (不调用生产编码器), 否则编码和解码共用一个错公式
 * 会互相"验证通过"。
 */
class KnownHostsV2CodecTest {
    // ---- fixtures ----

    /** 合法 host key blob: 4 字节长度前缀 + "ssh-ed25519" + 32 字节载荷 (与 KnownHostsManagerTest 同形)。 */
    private fun ed25519Blob(tag: Int): ByteArray {
        val type = "ssh-ed25519".toByteArray()
        val blob = ByteArray(4 + type.size + 32)
        blob[3] = type.size.toByte()
        type.copyInto(blob, 4)
        blob.fill(tag.toByte(), 4 + type.size)
        return blob
    }

    /** 独立复现 OpenSSH 标准指纹: SHA-256 over raw blob, base64 无填充。 */
    private fun standardFingerprint(blob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(blob)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    /** 独立实现的 v2 条目 blob (大端), 用来构造生产编码器不会产出的畸形输入。 */
    private fun blobOf(
        host: String,
        port: Int,
        keyType: String = "ssh-ed25519",
        keyBlob: ByteArray = ed25519Blob(1),
        version: Int = 2,
    ): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeByte(version)
            val hostBytes = host.toByteArray(Charsets.UTF_8)
            out.writeShort(hostBytes.size)
            out.write(hostBytes)
            out.writeShort(port)
            val typeBytes = keyType.toByteArray(Charsets.UTF_8)
            out.writeShort(typeBytes.size)
            out.write(typeBytes)
            out.writeInt(keyBlob.size)
            out.write(keyBlob)
        }
        return buffer.toByteArray()
    }

    private fun entry(
        host: String,
        port: Int = 22,
        tag: Int = 1,
    ): V2Entry = V2Entry.of(host, port, "ssh-ed25519", ed25519Blob(tag))

    /** 生产编码器为单条记录写出的那一行 (不含版本头)。 */
    private fun lineOf(entry: V2Entry): String = KnownHostsV2Codec.encode(listOf(entry)).lines()[1]

    private fun line(
        hostPort: String = "h.example,2222",
        keyType: String = "ssh-ed25519",
        blob: ByteArray = blobOf("h.example", 2222),
        fingerprint: String = standardFingerprint(ed25519Blob(1)),
    ): String = "$hostPort $keyType ${Base64.getEncoder().encodeToString(blob)} $fingerprint"

    @Suppress("ktlint:standard:function-signature") // 单行签名 + 长表达式/单参数换行: 规则互斥
    private fun v2Text(vararg lines: String): String =
        (listOf(KnownHostsV2Codec.V2_HEADER) + lines).joinToString("\n", postfix = "\n")

    private fun parsed(text: String): V2DecodeResult.Parsed =
        when (val result = KnownHostsV2Codec.decode(text)) {
            is V2DecodeResult.Parsed -> result
            is V2DecodeResult.NotV2 -> throw AssertionError("期望 v2 解析结果, 实际 NotV2(${result.firstLine})")
        }

    private fun issue(text: String): V2Issue = parsed(text).issues.single()

    /** 恰好一条 issue 的断言 (失败时打印全部, 不吞掉多余条目)。 */
    private fun onlyIssue(result: V2DecodeResult.Parsed): V2Issue =
        result.issues.singleOrNull() ?: throw AssertionError("期望一条 issue, 实际 ${result.issues}")

    // ---- 正常路径 / 规范化 ----

    @Test
    fun `version marker is the first non blank line`() {
        assertTrue(KnownHostsV2Codec.isV2(v2Text(lineOf(entry("a.example")))))
        assertTrue(KnownHostsV2Codec.isV2("\n\n${KnownHostsV2Codec.V2_HEADER}\n"))
        assertFalse(KnownHostsV2Codec.isV2(""))
        assertFalse(KnownHostsV2Codec.isV2("junk\n${KnownHostsV2Codec.V2_HEADER}\n"))
    }

    @Test
    fun `single entry round trips with lookup and blob access`() {
        val entry = entry("h.example", 2222, 7)
        val result = parsed(KnownHostsV2Codec.encode(listOf(entry)))

        assertTrue(result.isClean)
        assertEquals(listOf(entry), result.entries)
        assertEquals(entry, result.entryFor("h.example", 2222))
        assertNull(result.entryFor("h.example", 22))
        assertArrayEquals(ed25519Blob(7), result.entries.single().keyBlob)
    }

    @Test
    fun `multiple entries are written in deterministic host then port order`() {
        val b = entry("b.example", 22, 2)
        val a2 = entry("a.example", 2222, 3)
        val a1 = entry("a.example", 22, 1)
        val text = KnownHostsV2Codec.encode(listOf(b, a2, a1))

        assertEquals(listOf(a1, a2, b), parsed(text).entries)
        assertEquals(text, KnownHostsV2Codec.encode(listOf(a1, b, a2)))
        assertEquals(
            listOf(KnownHostsV2Codec.V2_HEADER, lineOf(a1), lineOf(a2), lineOf(b)),
            text.trimEnd().lines(),
        )
    }

    @Test
    fun `empty entry list encodes to just the version header`() {
        val text = KnownHostsV2Codec.encode(emptyList())
        assertEquals(KnownHostsV2Codec.V2_HEADER + "\n", text)
        assertEquals(V2DecodeResult.Parsed(emptyList(), emptyList()), KnownHostsV2Codec.decode(text))
    }

    @Test
    fun `empty file is not v2`() {
        assertEquals(V2DecodeResult.NotV2(null), KnownHostsV2Codec.decode(""))
        assertEquals(V2DecodeResult.NotV2(null), KnownHostsV2Codec.decode("\n\n"))
    }

    @Test
    fun `legacy v1 text is reported as not v2 and never parsed`() {
        val v1 = "h.example,2222 ssh-ed25519 AAAA ${standardFingerprint(ed25519Blob(1))}\n"
        assertEquals(V2DecodeResult.NotV2(v1.trimEnd()), KnownHostsV2Codec.decode(v1))
    }

    @Test
    fun `ipv6 host round trips through the host,port prefix`() {
        val entry = entry("2001:db8::5", 33567, 4)
        val result = parsed(KnownHostsV2Codec.encode(listOf(entry)))
        assertEquals(listOf(entry), result.entries)
        assertTrue(result.isClean)
    }

    @Test
    fun `fingerprint uses the openssh formula over the raw key blob`() {
        val blob = ed25519Blob(9)
        assertEquals(standardFingerprint(blob), KnownHostsV2Codec.fingerprintOf(blob))
    }

    @Test
    fun `crlf line endings decode like lf`() {
        val text = KnownHostsV2Codec.encode(listOf(entry("h.example", 2222))).replace("\n", "\r\n")
        val result = parsed(text)
        assertEquals(listOf(entry("h.example", 2222)), result.entries)
        assertTrue(result.isClean)
    }

    // ---- 畸形行: 全部保留为 issue, 一条都不丢 ----

    @Test
    fun `malformed base64 blob is preserved as an issue`() {
        val bad = "h.example,2222 ssh-ed25519 !!!not-base64 SHA256:AAAA"
        val result = parsed(v2Text(bad))

        assertTrue(result.entries.isEmpty())
        val issue = result.issues.single()
        assertEquals(2, issue.lineNumber)
        assertEquals(bad, issue.line)
        assertEquals(V2IssueKind.MALFORMED, issue.kind)
        assertTrue(issue.reason, issue.reason.contains("base64"))
    }

    @Test
    fun `truncated blob is rejected with a clear reason`() {
        val truncated = blobOf("h.example", 2222).copyOf(5)
        val issue = issue(v2Text(line(blob = truncated)))
        assertEquals(V2IssueKind.MALFORMED, issue.kind)
        assertTrue(issue.reason, issue.reason.contains("截断"))
    }

    @Test
    fun `port zero in the blob is rejected`() {
        val issue = issue(v2Text(line(blob = blobOf("h.example", 0))))
        assertEquals(V2IssueKind.MALFORMED, issue.kind)
        assertTrue(issue.reason, issue.reason.contains("端口"))
    }

    @Test
    fun `port zero in the plaintext prefix is rejected`() {
        val issue = issue(v2Text(line(hostPort = "h.example,0")))
        assertEquals(V2IssueKind.MALFORMED, issue.kind)
        assertTrue(issue.reason, issue.reason.contains("host,port"))
    }

    @Test
    fun `stored fingerprint mismatch fails closed with its own kind`() {
        val result = parsed(v2Text(line(fingerprint = standardFingerprint(ed25519Blob(2)))))

        assertTrue(result.entries.isEmpty())
        val issue = result.issues.single()
        assertEquals(V2IssueKind.FINGERPRINT_MISMATCH, issue.kind)
        assertTrue(issue.reason, issue.reason.contains("指纹不匹配"))
    }

    @Test
    fun `missing fingerprint field is rejected`() {
        val blob = Base64.getEncoder().encodeToString(blobOf("h.example", 2222))
        val issue = issue(v2Text("h.example,2222 ssh-ed25519 $blob"))
        assertEquals(V2IssueKind.MALFORMED, issue.kind)
        assertTrue(issue.reason, issue.reason.contains("字段数"))
    }

    @Test
    fun `plaintext fields must agree with the blob`() {
        val hostMismatch = issue(v2Text(line(hostPort = "other.example,2222")))
        assertEquals(V2IssueKind.MALFORMED, hostMismatch.kind)
        assertTrue(hostMismatch.reason, hostMismatch.reason.contains("host:port"))

        val typeMismatch = issue(v2Text(line(keyType = "ecdsa-sha2-nistp256")))
        assertEquals(V2IssueKind.MALFORMED, typeMismatch.kind)
        assertTrue(typeMismatch.reason, typeMismatch.reason.contains("类型"))
    }

    @Test
    fun `trailing bytes after the key blob are rejected`() {
        val issue = issue(v2Text(line(blob = blobOf("h.example", 2222) + byteArrayOf(0x7F))))
        assertEquals(V2IssueKind.MALFORMED, issue.kind)
        assertTrue(issue.reason, issue.reason.contains("多余字节"))
    }

    @Test
    fun `unknown entry version is rejected`() {
        val issue = issue(v2Text(line(blob = blobOf("h.example", 2222, version = 3))))
        assertEquals(V2IssueKind.MALFORMED, issue.kind)
        assertTrue(issue.reason, issue.reason.contains("版本 3"))
    }

    @Test
    fun `a v1 style line under a v2 header is reported not dropped`() {
        val v1Line = "h.example,22 ssh-ed25519 AAAA ${standardFingerprint(ed25519Blob(1))}"
        val result = parsed(v2Text(v1Line))
        assertTrue(result.entries.isEmpty())
        assertEquals(v1Line, result.issues.single().line)
    }

    @Test
    fun `a second version header inside the body is an issue`() {
        val issue = issue(v2Text(lineOf(entry("a.example")), KnownHostsV2Codec.V2_HEADER))
        assertEquals(V2IssueKind.MALFORMED, issue.kind)
    }

    // ---- 重复 host:port: last-wins + 报告被覆盖的行 ----

    @Test
    fun `duplicate host port keeps the last line and reports the superseded one`() {
        val first = entry("d.example", 2222, 1)
        val second = entry("d.example", 2222, 2)
        val result = parsed(v2Text(lineOf(first), "", lineOf(second)))

        assertEquals(listOf(second), result.entries)
        val issue = result.issues.single()
        assertEquals(V2IssueKind.DUPLICATE, issue.kind)
        assertEquals(2, issue.lineNumber)
        assertEquals(lineOf(first), issue.line)
        assertTrue(issue.reason, issue.reason.contains("第 4 行"))
    }

    @Test
    fun `duplicate with a malformed later line keeps the valid entry`() {
        val valid = entry("d.example", 22, 1)
        val result = parsed(v2Text(lineOf(valid), "broken line"))

        assertEquals(listOf(valid), result.entries)
        assertEquals(V2IssueKind.MALFORMED, result.issues.single().kind)
    }

    // ---- 原文保留: 迁移写回后仍然可复现 ----

    @Test
    fun `unparseable lines survive an encode decode cycle verbatim`() {
        val good = entry("good.example", 22, 1)
        val bad = listOf("this is not a v2 entry", "h.example,22 ssh-ed25519 !!!not-base64 SHA256:x")
        val result = parsed(KnownHostsV2Codec.encode(listOf(good), bad))

        assertEquals(listOf(good), result.entries)
        assertEquals(bad, result.issues.map { it.line })
        assertEquals(listOf(3, 4), result.issues.map { it.lineNumber })
    }

    @Test
    fun `a preserved second version header re-decodes as an issue and never hides later entries`() {
        val good = entry("a.example", 22, 1)
        val text = v2Text(lineOf(good), KnownHostsV2Codec.V2_HEADER, lineOf(entry("b.example", 22, 2)))
        val first = parsed(text)
        assertEquals(KnownHostsV2Codec.V2_HEADER, first.issues.single().line)

        val rewritten = KnownHostsV2Codec.encode(first.entries, first.issues.map { it.line })
        assertEquals(
            listOf(
                KnownHostsV2Codec.V2_HEADER,
                lineOf(entry("a.example", 22, 1)),
                lineOf(entry("b.example", 22, 2)),
                KnownHostsV2Codec.V2_HEADER,
            ),
            rewritten.trimEnd().lines(),
        )
        val again = parsed(rewritten)
        assertEquals(first.entries, again.entries)
        assertEquals(KnownHostsV2Codec.V2_HEADER, again.issues.single().line)
        assertEquals(V2IssueKind.MALFORMED, again.issues.single().kind)
    }

    @Test
    fun `issue lines containing CR are written back with the documented CRLF normalization`() {
        // 内嵌孤立 CR: decode 只去行尾一个 CR, 中间的 CR 原样保留, 写回后逐字相同
        val embedded = "broken\rline"
        assertEquals(embedded, parsed(v2Text(embedded)).issues.single().line)
        assertEquals(embedded, parsed(KnownHostsV2Codec.encode(emptyList(), listOf(embedded))).issues.single().line)

        // 行尾 CR (文件里是 `...\r\r\n`): 写回后下一次 decode 按 CRLF 语义少一个 CR, 行本身不丢
        val trailing = "broken\r"
        val trailingIssue = parsed(KnownHostsV2Codec.V2_HEADER + "\n" + trailing + "\r\n").issues.single()
        assertEquals(trailing, trailingIssue.line)
        val rewritten = KnownHostsV2Codec.encode(emptyList(), listOf(trailingIssue.line))
        assertEquals("broken", parsed(rewritten).issues.single().line)
    }

    @Test
    fun `issue lines containing NUL are written back verbatim`() {
        val withNul = "broken\u0000line"
        assertEquals(withNul, parsed(v2Text(withNul)).issues.single().line)
        assertEquals(withNul, parsed(KnownHostsV2Codec.encode(emptyList(), listOf(withNul))).issues.single().line)
    }

    @Test
    fun `preserved line equal to a valid entry prefix stays an issue beside the entry`() {
        val valid = entry("h.example", 2222, 5)
        val prefix = "h.example,2222 ssh-ed25519"
        assertTrue(lineOf(valid).startsWith(prefix))

        val result = parsed(KnownHostsV2Codec.encode(listOf(valid), listOf(prefix)))
        assertEquals(listOf(valid), result.entries)
        assertEquals(listOf(prefix), result.issues.map { it.line })
        assertEquals(V2IssueKind.MALFORMED, result.issues.single().kind)
    }

    // ---- 写出侧自检 ----

    @Test
    fun `encode rejects duplicate host port entries`() {
        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                KnownHostsV2Codec.encode(listOf(entry("d.example", 22, 1), entry("d.example", 22, 2)))
            }
        assertTrue(failure.message.orEmpty(), failure.message.orEmpty().contains("重复"))
    }

    @Test
    fun `encode rejects entries whose fingerprint does not match the key`() {
        val tampered = entry("h.example").copy(fingerprint = "SHA256:AAAA")
        assertThrows(IllegalArgumentException::class.java) { KnownHostsV2Codec.encode(listOf(tampered)) }
    }

    @Test
    fun `encode rejects invalid ports`() {
        assertThrows(IllegalArgumentException::class.java) {
            KnownHostsV2Codec.encode(listOf(entry("h.example").copy(port = 0)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            KnownHostsV2Codec.encode(listOf(entry("h.example").copy(port = 65536)))
        }
    }

    @Test
    fun `encode rejects multi line and blank preserved text`() {
        assertThrows(IllegalArgumentException::class.java) {
            KnownHostsV2Codec.encode(emptyList(), listOf("a\nb"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            KnownHostsV2Codec.encode(emptyList(), listOf(" "))
        }
    }

    // ---- 随机/畸形输入: decode 永不抛异常, 坏条目永远进 issues ----

    /** decode 的"不抛异常"断言: 任何 Throwable 都折叠成带输入摘要的 AssertionError。 */
    private fun decodeWithoutThrowing(text: String): V2DecodeResult =
        try {
            KnownHostsV2Codec.decode(text)
        } catch (t: Throwable) {
            throw AssertionError("decode 抛异常 (${text.length} 字符): ${text.take(160)}", t)
        }

    /** v2 文本的全部不变量: 每行恰有一个归宿, 条目自洽且有序, issue 指向原文。 */
    private fun assertParsedInvariants(
        text: String,
        result: V2DecodeResult.Parsed,
    ) {
        val lines = text.split('\n').map { it.removeSuffix("\r") }
        val body = lines.drop(lines.indexOfFirst { it.isNotBlank() } + 1).filter { it.isNotBlank() }
        assertEquals("每行必须有归宿 (条目或 issue)", body.size, result.entries.size + result.issues.size)
        assertEquals(
            "条目按 (host, port) 升序",
            result.entries.sortedWith(compareBy({ it.host }, { it.port })),
            result.entries,
        )
        assertEquals(
            "条目 host:port 唯一",
            result.entries.size,
            result.entries
                .map { it.host to it.port }
                .distinct()
                .size,
        )
        assertEquals("issue 按行号升序", result.issues.sortedBy { it.lineNumber }, result.issues)
        result.entries.forEach { entry ->
            assertTrue("端口必须在 1..65535: ${entry.port}", entry.port in 1..65535)
            assertTrue("host 不能为空", entry.host.isNotEmpty())
            assertTrue("key 不能为空", entry.keyBlob.isNotEmpty())
            assertEquals(
                "被接受的条目指纹必须等于 key blob 的实算值",
                standardFingerprint(entry.keyBlob),
                entry.fingerprint,
            )
        }
        result.issues.forEach { issue ->
            assertTrue("issue 行号越界: ${issue.lineNumber}", issue.lineNumber in 1..lines.size)
            assertEquals("issue 必须保存原文", lines[issue.lineNumber - 1], issue.line)
            assertTrue("issue 必须有人话原因", issue.reason.isNotBlank())
        }
    }

    private fun randomText(
        random: Random,
        length: Int,
        alphabet: String,
    ): String = buildString { repeat(length) { append(alphabet[random.nextInt(alphabet.length)]) } }

    /**
     * 固定种子的混合 v2 文本: 合法/重复/篡改/垃圾行 + 正文版本头 + CR/NUL/超长行,
     * LF 或 CRLF。专门覆盖 `decode → encode` 的全性
     * (decode 能产出的 issue 行, encode 必须都能写回)。
     */
    private fun randomMixedV2Text(random: Random): String {
        val lines =
            listOf(
                lineOf(entry("a.example", 22, 1)),
                lineOf(entry("a.example", 22, 2)),
                lineOf(entry("b.example", 2222, 3)),
                lineOf(entry("b.example", 2222, 3)),
                lineOf(entry("c.example", 1, 4)),
                line(fingerprint = standardFingerprint(ed25519Blob(9))),
                "h.example,2222 ssh-ed25519 !!!not-base64 SHA256:AAAA",
                "broken line",
                KnownHostsV2Codec.V2_HEADER,
                "x\r\r",
                "a\rb",
                "nul\u0000line",
                "h.example,22 ",
                "",
                "\t",
                "x".repeat(200),
            )
        val body = List(random.nextInt(0, 12)) { lines[random.nextInt(lines.size)] }
        val newline = if (random.nextBoolean()) "\n" else "\r\n"
        return if (random.nextInt(4) == 0) {
            body.joinToString(newline)
        } else {
            KnownHostsV2Codec.V2_HEADER + newline + body.joinToString(newline)
        }
    }

    /** 结构化垃圾 blob: 版本/长度/端口各随机 (含越界值), 打穿解码器每条分支。 */
    private fun structuredJunkBlob(random: Random): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeByte(if (random.nextInt(4) == 0) 2 else random.nextInt(256))
            val host = ByteArray(random.nextInt(0, 16)).also { random.nextBytes(it) }
            out.writeShort(if (random.nextInt(4) == 0) host.size else random.nextInt(0, 65536))
            out.write(host)
            out.writeShort(random.nextInt(0, 65536))
            val type = ByteArray(random.nextInt(0, 12)).also { random.nextBytes(it) }
            out.writeShort(if (random.nextBoolean()) type.size else random.nextInt(0, 65536))
            out.write(type)
            out.writeInt(
                when (random.nextInt(4)) {
                    0 -> random.nextInt(1, 64)
                    1 -> -1
                    2 -> 64 * 1024 + 1
                    else -> random.nextInt()
                },
            )
            out.write(ByteArray(random.nextInt(0, 32)).also { random.nextBytes(it) })
        }
        return buffer.toByteArray()
    }

    @Test
    fun `fixed seed random blobs never throw and accepted entries always match their fingerprint`() {
        val random = Random(0x5EED_2026)
        repeat(500) { iteration ->
            val blob =
                if (iteration % 5 == 0) {
                    structuredJunkBlob(random)
                } else {
                    ByteArray(random.nextInt(0, 200)).also { random.nextBytes(it) }
                }
            val hostPort =
                listOf("h.example,22", "h.example,0", "h.example,65536", "h.example", ",22", "h.example,22,extra")[
                    random.nextInt(6),
                ]
            val keyType = listOf("ssh-ed25519", "ecdsa-sha2-nistp256", "")[random.nextInt(3)]
            val randomDigest = ByteArray(32).also { random.nextBytes(it) }
            val fingerprint = "SHA256:" + Base64.getEncoder().encodeToString(randomDigest)
            val line = "$hostPort $keyType ${Base64.getEncoder().encodeToString(blob)} $fingerprint"

            val text = v2Text(line)
            val result = decodeWithoutThrowing(text)
            assertTrue("第 $iteration 轮必须是 Parsed", result is V2DecodeResult.Parsed)
            result as V2DecodeResult.Parsed
            assertParsedInvariants(text, result)
            if (result.entries.isNotEmpty()) {
                // 六个明文前缀里只有这一个能过 parseHostPort, 且 blob 类型必须与明文一致。
                assertEquals("h.example,22", hostPort)
                assertEquals("ssh-ed25519", keyType)
            }
            if (iteration % 10 == 0) {
                assertTrue("无版本头必须是 NotV2", decodeWithoutThrowing(line + "\n") is V2DecodeResult.NotV2)
            }
        }
    }

    @Test
    fun `fixed seed random text never throws and parsed results account for every line`() {
        val random = Random(0xC0FFEE)
        val alphabet = "abc 0123,\t:\n\rSHA256:-+/.=_"
        repeat(200) { iteration ->
            val body = randomText(random, random.nextInt(0, 400), alphabet)
            if (iteration % 3 == 0) {
                assertTrue("无版本头必须是 NotV2", decodeWithoutThrowing(body) is V2DecodeResult.NotV2)
            } else {
                val text = KnownHostsV2Codec.V2_HEADER + "\n" + body
                val result = decodeWithoutThrowing(text)
                assertTrue("有版本头必须是 Parsed", result is V2DecodeResult.Parsed)
                assertParsedInvariants(text, result as V2DecodeResult.Parsed)
            }
        }
    }

    @Test
    fun `fixed seed property - every parsed text re-encodes to the same entries`() {
        val random = Random(0xDEC0DE)
        var parsedCount = 0
        var headerIssues = 0
        var crIssues = 0
        repeat(200) { iteration ->
            val text = randomMixedV2Text(random)
            val result = decodeWithoutThrowing(text)
            if (result !is V2DecodeResult.Parsed) return@repeat
            parsedCount++
            val preserved = result.issues.filter { it.kind != V2IssueKind.DUPLICATE }.map { it.line }
            headerIssues += preserved.count { it.trim() == KnownHostsV2Codec.V2_HEADER }
            crIssues += preserved.count { '\r' in it }
            val encoded =
                try {
                    KnownHostsV2Codec.encode(result.entries, preserved)
                } catch (t: Throwable) {
                    throw AssertionError("第 $iteration 轮: encode 拒绝了 decode 的产物", t)
                }
            val again = decodeWithoutThrowing(encoded) as V2DecodeResult.Parsed
            assertEquals("第 $iteration 轮: 条目集合必须不变", result.entries, again.entries)
            again.entries.forEach { entry ->
                assertEquals(
                    "第 $iteration 轮: 接受条目的指纹必须等于 key 的实算值",
                    standardFingerprint(entry.keyBlob),
                    entry.fingerprint,
                )
            }
        }
        assertTrue("固定种子必须覆盖 Parsed 分支 (实际 $parsedCount)", parsedCount > 100)
        assertTrue("固定种子必须覆盖正文版本头 (实际 $headerIssues)", headerIssues > 0)
        assertTrue("固定种子必须覆盖含 CR 的 issue 行 (实际 $crIssues)", crIssues > 0)
    }

    // ---- 长度前缀 / 端口 / 版本边界 ----

    @Test
    fun `truncated and oversized length prefixes are rejected`() {
        fun u8(value: Int) = byteArrayOf(value.toByte())

        fun u16(value: Int) = byteArrayOf((value ushr 8).toByte(), value.toByte())

        fun u32(value: Int) =
            byteArrayOf(
                (value ushr 24).toByte(),
                (value ushr 16).toByte(),
                (value ushr 8).toByte(),
                value.toByte(),
            )

        fun ascii(value: String) = value.toByteArray(Charsets.UTF_8)

        val prefix = u8(2) + u16(3) + ascii("abc") + u16(22) + u16(3) + ascii("typ")
        val cases =
            listOf(
                Triple("port 缺失", u8(2) + u16(3) + ascii("abc"), "截断"),
                Triple("hostLen 越过剩余字节", u8(2) + u16(100) + ascii("abc"), "截断"),
                Triple("typeLen 越过剩余字节", prefix + u16(100) + ascii("x"), "截断"),
                Triple("keyLen 越过剩余字节", prefix + u32(100) + ByteArray(10), "key 长度非法"),
                Triple("keyLen 为负", prefix + u32(-1), "key 长度非法"),
                Triple("keyLen 超过上限", prefix + u32(64 * 1024 + 1), "key 长度非法"),
                Triple("版本 0", u8(0), "版本"),
                Triple("版本 255", u8(255), "版本"),
            )
        cases.forEach { (label, rawBlob, reason) ->
            val result = parsed(v2Text(line(blob = rawBlob)))
            assertTrue("$label: 不得产生条目", result.entries.isEmpty())
            val issue = onlyIssue(result)
            assertEquals("$label", V2IssueKind.MALFORMED, issue.kind)
            assertTrue("$label: 原因应含 '$reason', 实际 '${issue.reason}'", issue.reason.contains(reason))
        }
    }

    @Test
    fun `blob port boundaries accept 1 and 65535`() {
        listOf(1, 65535).forEach { port ->
            val result = parsed(v2Text(line(hostPort = "h.example,$port", blob = blobOf("h.example", port))))
            assertEquals(port, result.entries.single().port)
            assertTrue(result.issues.isEmpty())
        }
    }

    @Test
    fun `plaintext port outside 1 to 65535 is rejected`() {
        listOf("h.example,65536", "h.example,-1").forEach { hostPort ->
            val result = parsed(v2Text(line(hostPort = hostPort)))
            assertTrue(result.entries.isEmpty())
            assertEquals(V2IssueKind.MALFORMED, result.issues.single().kind)
        }
    }

    /** 手工拼 blob, host 用原始字节 (生产编码器写不出非法 UTF-8 / 控制字符)。 */
    private fun rawHostBlob(
        hostBytes: ByteArray,
        port: Int = 22,
    ): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeByte(2)
            out.writeShort(hostBytes.size)
            out.write(hostBytes)
            out.writeShort(port)
            val type = "ssh-ed25519".toByteArray()
            out.writeShort(type.size)
            out.write(type)
            val key = ed25519Blob(1)
            out.writeInt(key.size)
            out.write(key)
        }
        return buffer.toByteArray()
    }

    @Test
    fun `invalid utf8 and control characters in the host field are rejected`() {
        val cases =
            listOf(
                "非法 UTF-8" to byteArrayOf(0xC3.toByte(), 0x28),
                "内嵌 NUL" to "a\u0000b".toByteArray(Charsets.UTF_8),
                "内嵌换行" to "a\nb".toByteArray(Charsets.UTF_8),
                "内嵌制表符" to "a\tb".toByteArray(Charsets.UTF_8),
            )
        cases.forEach { (label, hostBytes) ->
            val result = parsed(v2Text(line(hostPort = "h.example,22", blob = rawHostBlob(hostBytes))))
            assertTrue("$label: 不得产生条目", result.entries.isEmpty())
            val issue = onlyIssue(result)
            assertEquals("$label", V2IssueKind.MALFORMED, issue.kind)
        }
    }

    @Test
    fun `huge host and key type lengths are rejected by their char limits`() {
        val hugeHost = parsed(v2Text(line(hostPort = "h.example,22", blob = blobOf("a".repeat(65535), 22))))
        assertTrue(hugeHost.entries.isEmpty())
        assertTrue(
            hugeHost.issues.single().reason,
            hugeHost.issues
                .single()
                .reason
                .contains("host 过长"),
        )

        val hugeType = parsed(v2Text(line(blob = blobOf("h.example", 2222, keyType = "t".repeat(200)))))
        assertTrue(hugeType.entries.isEmpty())
        assertTrue(
            hugeType.issues.single().reason,
            hugeType.issues
                .single()
                .reason
                .contains("key 类型 过长"),
        )
    }

    @Test
    fun `line length limit is enforced at the boundary`() {
        val limit = 128 * 1024
        val overlong = parsed(v2Text("x".repeat(limit + 1))).issues.single()
        assertTrue(overlong.reason, overlong.reason.contains("行过长"))
        val atLimit = parsed(v2Text("x".repeat(limit))).issues.single()
        assertTrue(atLimit.reason, atLimit.reason.contains("字段数"))
    }

    // ---- 组合场景: 重复 / 垃圾混排 / 指纹篡改 ----

    @Test
    fun `duplicate host port in random order keeps the last line and reports every superseded one`() {
        repeat(20) { round ->
            val random = Random(1000L + round)
            val tagged =
                (0 until 8).map { it to lineOf(entry("dup.example", 2222, it)) } +
                    (99 to lineOf(entry("other.example", 22, 99)))
            val shuffled = tagged.shuffled(random)
            val text = v2Text(*shuffled.map { it.second }.toTypedArray())
            val result = parsed(text)

            val winnerTag = shuffled.last { it.first != 99 }.first
            assertEquals(entry("dup.example", 2222, winnerTag), result.entryFor("dup.example", 2222))
            assertEquals(entry("other.example", 22, 99), result.entryFor("other.example", 22))
            assertEquals(2, result.entries.size)
            val duplicates = result.issues.filter { it.kind == V2IssueKind.DUPLICATE }
            assertEquals(7, duplicates.size)
            assertEquals("除了 7 条重复不应有别的 issue", 7, result.issues.size)
            assertParsedInvariants(text, result)
        }
    }

    @Test
    fun `random malformed lines mixed with one valid entry never throw and never hide garbage`() {
        val valid = entry("survivor.example", 22, 7)
        val garbageTemplates =
            listOf(
                "not a v2 entry at all",
                "h.example,22 ssh-ed25519 !!!not-base64 SHA256:x",
                "h.example,99999 ssh-ed25519 AAAA SHA256:x",
                "only-one-field",
                "too many fields here now",
                "h.example,22 ssh-ed25519",
                "h.example,22 ssh-ed25519 " +
                    Base64.getEncoder().encodeToString(blobOf("h.example", 22).copyOf(4)) +
                    " " + standardFingerprint(ed25519Blob(1)),
            )
        repeat(20) { round ->
            val random = Random(2000L + round)
            val garbage = List(6) { garbageTemplates[random.nextInt(garbageTemplates.size)] }
            val text = v2Text(*garbage.toTypedArray(), lineOf(valid))
            val result = decodeWithoutThrowing(text) as V2DecodeResult.Parsed

            assertEquals("合法条目必须幸存", listOf(valid), result.entries)
            assertEquals("每条垃圾都必须被报告", garbage, result.issues.map { it.line })
            assertTrue(result.issues.all { it.kind == V2IssueKind.MALFORMED })
        }
    }

    @Test
    fun `fixed seed tampered fingerprints are always issues never accepted entries`() {
        val random = Random(0xBAD_F00D)
        repeat(100) {
            val keyBlob = ByteArray(random.nextInt(1, 64)).also { random.nextBytes(it) }
            val host = "h${random.nextInt(1000)}.example"
            val port = random.nextInt(1, 65536)
            val wrong =
                "SHA256:" +
                    Base64
                        .getEncoder()
                        .withoutPadding()
                        .encodeToString(ByteArray(32).also { random.nextBytes(it) })
            val blob = blobOf(host, port, keyBlob = keyBlob)
            val text = v2Text(line(hostPort = "$host,$port", blob = blob, fingerprint = wrong))
            val result = parsed(text)

            assertTrue("错误指纹绝不能被接受", result.entries.isEmpty())
            assertEquals(V2IssueKind.FINGERPRINT_MISMATCH, result.issues.single().kind)
        }
    }

    // ---- 写出侧: 非法字段一律拒绝, 边界值不截断 ----

    @Test
    fun `encode rejects every invalid field instead of truncating`() {
        val valid = entry("h.example", 22, 1)
        val oversizedKey = Base64.getEncoder().encodeToString(ByteArray(64 * 1024 + 1))
        val invalid =
            listOf(
                "空 host" to valid.copy(host = ""),
                "host 256 字符" to valid.copy(host = "a".repeat(256)),
                "host 含空格" to valid.copy(host = "a b"),
                "host 含换行" to valid.copy(host = "a\nb"),
                "host 含 NUL" to valid.copy(host = "a\u0000b"),
                "端口 0" to valid.copy(port = 0),
                "端口 65536" to valid.copy(port = 65536),
                "端口 -1" to valid.copy(port = -1),
                "空类型" to valid.copy(keyType = ""),
                "类型 65 字符" to valid.copy(keyType = "t".repeat(65)),
                "类型含空白" to valid.copy(keyType = "a b"),
                "key 非 base64" to valid.copy(keyBlobBase64 = "!!!not-base64"),
                "key 为空" to valid.copy(keyBlobBase64 = ""),
                "key 超过 64KB" to valid.copy(keyBlobBase64 = oversizedKey),
                "指纹不匹配" to valid.copy(fingerprint = "SHA256:AAAA"),
            )
        invalid.forEach { (label, entry) ->
            val failure =
                assertThrows("$label 必须被拒绝", IllegalArgumentException::class.java) {
                    KnownHostsV2Codec.encode(listOf(entry))
                }
            assertTrue("$label 必须带原因", failure.message.orEmpty().isNotBlank())
        }
        assertThrows(IllegalArgumentException::class.java) {
            KnownHostsV2Codec.encode(emptyList(), listOf(""))
        }
    }

    @Test
    fun `boundary sized fields round trip without truncation`() {
        val maxHost = "h".repeat(255)
        val maxType = "t".repeat(64)
        val maxKey = ByteArray(64 * 1024) { (it * 31).toByte() }
        val maxEntry = V2Entry.of(maxHost, 65535, maxType, maxKey)
        val result = parsed(KnownHostsV2Codec.encode(listOf(maxEntry)))

        val decoded = result.entries.single()
        assertEquals(maxEntry, decoded)
        assertEquals(255, decoded.host.length)
        assertEquals(64, decoded.keyType.length)
        assertArrayEquals(maxKey, decoded.keyBlob)
    }
}

package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * [decideHostKeyTrust] 判定表的逐行回归。
 *
 * 重点锁死三类容易踩的坑:
 * - 已有记录 (DB / 文件 / 畸形行 / 两者冲突) 永不进入确认路径;
 * - 确认 (APPROVED) 不能覆盖已有记录, 无 UI 时也不能凭空信任;
 * - 空/空白指纹不是"陌生主机", 按文档规则分别视为"没有记录"或"无法识别"。
 */
class HostKeyTrustDecisionTest {
    private val presented = "SHA256:presentedHostKeyFingerprint"
    private val other = "SHA256:anotherHostKeyFingerprint"

    private fun presentationOf(fingerprint: String = presented) =
        HostKeyPresentation(
            host = "h.example",
            port = 2222,
            keyType = "ssh-ed25519",
            fingerprintSha256 = fingerprint,
        )

    private fun decide(
        dbFingerprint: String? = null,
        knownHostsFingerprint: String? = null,
        knownHostsLineMalformed: Boolean = false,
        confirmation: HostKeyConfirmation = HostKeyConfirmation.NONE,
        uiAvailable: Boolean = true,
    ): HostKeyTrust =
        decideHostKeyTrust(
            presentation = presentationOf(),
            dbFingerprint = dbFingerprint,
            knownHostsFingerprint = knownHostsFingerprint,
            knownHostsLineMalformed = knownHostsLineMalformed,
            confirmation = confirmation,
            uiAvailable = uiAvailable,
        )

    // --- DB 钉 ---

    @Test
    fun `db fingerprint matching the presented key is trusted without a file record`() {
        assertEquals(HostKeyTrust.TRUSTED, decide(dbFingerprint = presented))
    }

    @Test
    fun `db and file records that both match are trusted`() {
        assertEquals(HostKeyTrust.TRUSTED, decide(dbFingerprint = presented, knownHostsFingerprint = presented))
    }

    @Test
    fun `db mismatch is changed even when the file record matches`() {
        assertEquals(HostKeyTrust.CHANGED, decide(dbFingerprint = other, knownHostsFingerprint = presented))
    }

    @Test
    fun `db match with a conflicting file record is changed instead of silently preferring db`() {
        assertEquals(HostKeyTrust.CHANGED, decide(dbFingerprint = presented, knownHostsFingerprint = other))
    }

    // --- 畸形行 (fail closed, 先于 DB) ---

    @Test
    fun `malformed known hosts line is changed even when the db fingerprint matches`() {
        assertEquals(HostKeyTrust.CHANGED, decide(dbFingerprint = presented, knownHostsLineMalformed = true))
    }

    @Test
    fun `malformed known hosts line wins over a fingerprint passed alongside it`() {
        assertEquals(HostKeyTrust.CHANGED, decide(knownHostsFingerprint = presented, knownHostsLineMalformed = true))
    }

    @Test
    fun `malformed known hosts line never enters confirmation`() {
        assertEquals(
            HostKeyTrust.CHANGED,
            decide(knownHostsLineMalformed = true, confirmation = HostKeyConfirmation.APPROVED),
        )
    }

    // --- known_hosts 记录 ---

    @Test
    fun `file fingerprint matching the presented key is trusted`() {
        assertEquals(HostKeyTrust.TRUSTED, decide(knownHostsFingerprint = presented))
    }

    @Test
    fun `file fingerprint mismatch is changed`() {
        assertEquals(HostKeyTrust.CHANGED, decide(knownHostsFingerprint = other))
    }

    // --- 无记录: 确认路径 ---

    @Test
    fun `no record with ui and no decision needs confirmation`() {
        assertEquals(HostKeyTrust.NEEDS_CONFIRMATION, decide())
    }

    @Test
    fun `no record with ui and approval is trusted`() {
        assertEquals(HostKeyTrust.TRUSTED, decide(confirmation = HostKeyConfirmation.APPROVED))
    }

    @Test
    fun `no record with ui and rejection is rejected`() {
        assertEquals(HostKeyTrust.REJECTED, decide(confirmation = HostKeyConfirmation.REJECTED))
    }

    @Test
    fun `no record without ui is rejected for every confirmation state`() {
        // 无 UI 优先于确认: 连 APPROVED 也拒绝 (过期批准必须 fail closed, 不挂着等)。
        for (confirmation in HostKeyConfirmation.entries) {
            assertEquals(
                "confirmation=$confirmation",
                HostKeyTrust.REJECTED,
                decide(confirmation = confirmation, uiAvailable = false),
            )
        }
    }

    @Test
    fun `no record is never trusted without an explicit approval`() {
        for (confirmation in HostKeyConfirmation.entries.filter { it != HostKeyConfirmation.APPROVED }) {
            for (ui in listOf(true, false)) {
                assertNotEquals(
                    "confirmation=$confirmation ui=$ui",
                    HostKeyTrust.TRUSTED,
                    decide(confirmation = confirmation, uiAvailable = ui),
                )
            }
        }
    }

    // --- 确认不能覆盖已有记录 / 记录不依赖 UI ---

    @Test
    fun `approval cannot override an existing record`() {
        assertEquals(
            HostKeyTrust.CHANGED,
            decide(dbFingerprint = other, confirmation = HostKeyConfirmation.APPROVED),
        )
        assertEquals(
            HostKeyTrust.CHANGED,
            decide(knownHostsFingerprint = other, confirmation = HostKeyConfirmation.APPROVED),
        )
    }

    @Test
    fun `matching record is trusted for every confirmation state even without ui`() {
        for (confirmation in HostKeyConfirmation.entries) {
            for (ui in listOf(true, false)) {
                val where = "confirmation=$confirmation ui=$ui"
                assertEquals(
                    where,
                    HostKeyTrust.TRUSTED,
                    decide(dbFingerprint = presented, confirmation = confirmation, uiAvailable = ui),
                )
                assertEquals(
                    where,
                    HostKeyTrust.TRUSTED,
                    decide(knownHostsFingerprint = presented, confirmation = confirmation, uiAvailable = ui),
                )
            }
        }
    }

    // --- 空/空白指纹的规范化 ---

    @Test
    fun `blank db fingerprint is treated as absent`() {
        assertEquals(HostKeyTrust.TRUSTED, decide(dbFingerprint = "   ", knownHostsFingerprint = presented))
        // 没有文件记录时是"首连", 不是 CHANGED。
        assertEquals(HostKeyTrust.NEEDS_CONFIRMATION, decide(dbFingerprint = ""))
    }

    @Test
    fun `blank known hosts fingerprint is treated as absent`() {
        assertEquals(HostKeyTrust.NEEDS_CONFIRMATION, decide(knownHostsFingerprint = " "))
        assertEquals(HostKeyTrust.TRUSTED, decide(dbFingerprint = presented, knownHostsFingerprint = ""))
    }

    @Test
    fun `blank presented fingerprint is changed and never prompts`() {
        assertEquals(
            HostKeyTrust.CHANGED,
            decideHostKeyTrust(
                presentation = presentationOf("   "),
                dbFingerprint = null,
                knownHostsFingerprint = null,
                knownHostsLineMalformed = false,
                confirmation = HostKeyConfirmation.APPROVED,
                uiAvailable = true,
            ),
        )
        assertEquals(
            HostKeyTrust.CHANGED,
            decideHostKeyTrust(
                presentation = presentationOf(""),
                dbFingerprint = presented,
                knownHostsFingerprint = null,
                knownHostsLineMalformed = false,
                confirmation = HostKeyConfirmation.NONE,
                uiAvailable = true,
            ),
        )
    }

    @Test
    fun `fingerprints are compared after trimming surrounding whitespace`() {
        assertEquals(HostKeyTrust.TRUSTED, decide(dbFingerprint = "  $presented\t"))
        assertEquals(HostKeyTrust.TRUSTED, decide(knownHostsFingerprint = "\n$presented "))
    }

    @Test
    fun `fingerprint comparison is case sensitive`() {
        assertEquals(HostKeyTrust.CHANGED, decide(dbFingerprint = presented.lowercase()))
        assertEquals(HostKeyTrust.CHANGED, decide(knownHostsFingerprint = presented.lowercase()))
    }
}

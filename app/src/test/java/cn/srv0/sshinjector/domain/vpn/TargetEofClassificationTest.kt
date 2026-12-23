package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.vpn.tunnel.TargetEof
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.mock
import java.nio.channels.SocketChannel

/**
 * [classifyTargetEof] 的真值表: 回程结束归因只有这一处实现, 顺序不可交换。
 *
 * - 已不是 Relaying (本栈 close 先置了 Closed) → 即使会话已断也算本栈主动关闭 (LOCAL_ABORT);
 * - 仍在 Relaying 但会话掉了 → SESSION_LOST (RST + 单独归类计数, 不伪装成远端收尾);
 * - 只有 Relaying + 会话活着 + 真的读到 EOF → REMOTE_CLEAN (唯一的 FIN 来源)。
 *
 * 两条顺序回归单独成例: 真值表整体失败时不容易看出是"顺序"错了。
 */
class TargetEofClassificationTest {
    private lateinit var conn: Socks5Connection

    @Before
    fun setUp() {
        conn =
            Socks5Connection(
                id = 1L,
                channel = mock<SocketChannel>(),
                sshChannelFactory = null,
                sshIoDispatcher = SshIoDispatcher(),
                onClosed = { _, _ -> },
            )
    }

    @After
    fun tearDown() {
        conn.close()
    }

    private data class Case(
        val state: SocksState,
        val transportAlive: Boolean,
        val remoteEof: Boolean,
        val expected: TargetEof,
    )

    private fun case(
        state: SocksState,
        transportAlive: Boolean,
        remoteEof: Boolean,
        expected: TargetEof,
    ) = Case(state, transportAlive, remoteEof, expected)

    @Test
    fun `truth table - state x transportAlive x remoteEof`() {
        val cases =
            listOf(
                // Relaying: 会话活着时只有真 EOF 才是远端 clean; 会话掉了永远是 SESSION_LOST
                case(SocksState.Relaying, transportAlive = true, remoteEof = true, TargetEof.REMOTE_CLEAN),
                case(SocksState.Relaying, transportAlive = true, remoteEof = false, TargetEof.LOCAL_ABORT),
                case(SocksState.Relaying, transportAlive = false, remoteEof = true, TargetEof.SESSION_LOST),
                case(SocksState.Relaying, transportAlive = false, remoteEof = false, TargetEof.SESSION_LOST),
                // 已 Closed (本栈先关): 不论会话是否还活, EOF 都归本栈主动关闭
                case(SocksState.Closed, transportAlive = true, remoteEof = true, TargetEof.LOCAL_ABORT),
                case(SocksState.Closed, transportAlive = true, remoteEof = false, TargetEof.LOCAL_ABORT),
                case(SocksState.Closed, transportAlive = false, remoteEof = true, TargetEof.LOCAL_ABORT),
                case(SocksState.Closed, transportAlive = false, remoteEof = false, TargetEof.SESSION_LOST),
                // 尚未进入 Relaying (Connecting): 同 Closed, 非远端收尾
                case(SocksState.Connecting, transportAlive = true, remoteEof = true, TargetEof.LOCAL_ABORT),
                case(SocksState.Connecting, transportAlive = true, remoteEof = false, TargetEof.LOCAL_ABORT),
                case(SocksState.Connecting, transportAlive = false, remoteEof = true, TargetEof.LOCAL_ABORT),
                case(SocksState.Connecting, transportAlive = false, remoteEof = false, TargetEof.SESSION_LOST),
            )
        for (c in cases) {
            conn.state = c.state
            assertEquals(
                "state=${c.state} transportAlive=${c.transportAlive} remoteEof=${c.remoteEof}",
                c.expected,
                conn.classifyTargetEof(c.transportAlive, c.remoteEof),
            )
        }
    }

    /**
     * 顺序回归: state 判定必须先于 transportAlive。
     * 本栈 close() 已把 state 置 Closed 并断开管道, 回程线程随后读到 EOF 时 transportAlive 必然为
     * false; 若先判 alive 就会误报 SESSION_LOST (多一个 RST + 一次"会话断开"计数)。
     */
    @Test
    fun `remote eof after local close is LOCAL_ABORT even when the session is gone`() {
        conn.state = SocksState.Closed
        assertEquals(
            TargetEof.LOCAL_ABORT,
            conn.classifyTargetEof(transportAlive = false, remoteEof = true),
        )
    }

    /** 顺序回归: 仍在 Relaying 时会话掉了必须归 SESSION_LOST, 不能因为读到 EOF 就发 FIN。 */
    @Test
    fun `remote eof while relaying on a dead session is SESSION_LOST`() {
        conn.state = SocksState.Relaying
        assertEquals(
            TargetEof.SESSION_LOST,
            conn.classifyTargetEof(transportAlive = false, remoteEof = true),
        )
    }

    /** 非 EOF 触发 (close / catch / 循环退出) 永远不能是 REMOTE_CLEAN —— 那是唯一的 FIN 来源。 */
    @Test
    fun `non-eof exits are never REMOTE_CLEAN`() {
        for (state in SocksState.entries) {
            for (alive in listOf(true, false)) {
                conn.state = state
                assertNotEquals(
                    "state=$state transportAlive=$alive",
                    TargetEof.REMOTE_CLEAN,
                    conn.classifyTargetEof(transportAlive = alive, remoteEof = false),
                )
            }
        }
    }
}

package cn.srv0.sshinjector.domain.model

import cn.srv0.sshinjector.domain.vpn.TcpStateMachine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 档位预设的自洽性 (P0): 任何一档都必须满足
 * "最坏估算 ≤ 目标 PSS"、"分类份额和 = 100"、"保底之和 ≤ 连接上限"、"保底 ≤ 自身份额"。
 *
 * 这些数字是给用户的承诺 (设置页会显示"最坏估算 PSS") —— 改常量时这里会先红。
 */
class ResourceProfileTest {
    private val tiers = listOf(ResourceTier.LITE, ResourceTier.DAY, ResourceTier.BULK)

    @Test
    fun `every preset fits its own PSS target`() {
        for (tier in tiers) {
            val limits = tier.preset()
            assertTrue(
                "$tier worst-case ${limits.estimateWorstPssMb()}MB must not exceed target ${limits.targetPssMb}MB",
                limits.estimateWorstPssMb() <= limits.targetPssMb,
            )
        }
    }

    @Test
    fun `every preset has consistent quotas`() {
        for (tier in ResourceTier.entries) {
            val limits = tier.preset()
            val quotas = tier.defaultQuotas()
            assertEquals("$tier 必须覆盖全部 6 类", AppCategory.entries.size, quotas.size)
            assertEquals("$tier 份额和必须为 100", 100, quotas.values.sumOf { it.percent })
            assertTrue(
                "$tier 保底之和不能超过连接上限",
                quotas.values.sumOf { it.minConns } <= limits.maxConnections,
            )
            assertNull("$tier 配额应通过校验: " + limits.validateQuotas(quotas), limits.validateQuotas(quotas))
        }
    }

    @Test
    fun `presets are ordered from cheap to expensive`() {
        val lite = ResourceTier.LITE.preset()
        val day = ResourceTier.DAY.preset()
        val bulk = ResourceTier.BULK.preset()
        assertTrue(lite.maxConnections < day.maxConnections)
        assertTrue(day.maxConnections < bulk.maxConnections)
        assertTrue(lite.sshPipeBytes <= day.sshPipeBytes)
        assertTrue(day.sshPipeBytes <= bulk.sshPipeBytes)
        assertTrue(lite.targetPssMb < day.targetPssMb)
        assertTrue(day.targetPssMb < bulk.targetPssMb)
    }

    /**
     * 档位数字是**给用户的容量承诺** (设置页展示), 也是仲裁器/看门狗的输入。
     * 审计值一旦松动 (比如把 LITE 提到 96 条), 低端机会 OOM 且 `estimateWorstPssMb ≤ targetPssMb`
     * 仍可能因同步改了 target 而"自洽" —— 所以必须单独钉死绝对值。
     */
    @Test
    fun `audited tier numbers stay pinned`() {
        val expected =
            mapOf(
                ResourceTier.LITE to Triple(48, 300, 256 * 1024),
                ResourceTier.DAY to Triple(96, 400, 512 * 1024),
                ResourceTier.BULK to Triple(144, 500, 512 * 1024),
            )
        for ((tier, spec) in expected) {
            val (conns, pssMb, pendingReturn) = spec
            val limits = tier.preset()
            assertEquals("$tier maxConnections", conns, limits.maxConnections)
            assertEquals("$tier targetPssMb", pssMb, limits.targetPssMb)
            assertEquals("$tier pendingReturnBytes", pendingReturn, limits.pendingReturnBytes)
            // 三档 sshPipeBytes 必须都是 1MB (小于它会重开"单通道慢消费者冻结整条会话")
            assertEquals("$tier sshPipeBytes", 1 shl 20, limits.sshPipeBytes)
            // 64 段实测会出上行重传风暴, 三档都必须是 128
            assertEquals("$tier sshSendQueue", 128, limits.sshSendQueue)
        }
    }

    @Test
    fun `windowScale stays inside the tcp option range and pairs with pendingReturn`() {
        // 0..14 是 TCP 窗口缩放因子的合法/实用区间: RFC 7323 允许 0..14 (shift 15 被保留)。
        // 0 会把通告窗口压回 64KB (上行被 ACK-RTT 限死), 15 对端按非法值处理 —— 两端都会翻车,
        // 所以这是**双边**硬边界, 不是随手一个范围。另要求 pendingReturn 严格覆盖该 scale 下
        // 的通告窗口 (`65535 << windowScale`), 两条必须配套改: 单独下调 pendingReturn = 窗口灌满
        // 时回程数据无处安放, 本栈无重传 = 永久洞。
        for (tier in tiers) {
            val limits = tier.preset()
            assertTrue(
                "$tier windowScale (${limits.windowScale}) 必须落在 0..14: " +
                    "0 = 通告窗口只剩 64KB (上行被 ACK-RTT 限死), 15 = RFC 7323 保留值, 对端会拒绝",
                limits.windowScale in 0..14,
            )
            val window = 65535L shl limits.windowScale
            assertTrue(
                "$tier pendingReturn (${limits.pendingReturnBytes}) 必须 ≥ (65535 shl windowScale) ($window): " +
                    "回程缓存是通告窗口的落地空间, 小于窗口 = 溢出即丢段且无重传",
                limits.pendingReturnBytes.toLong() >= window,
            )
        }
    }

    @Test
    fun `ssh pipe is never smaller than 1MB`() {
        // 下限理由: JSch 一条 Session 只有一个读线程, 通道数据经读写线程进 `PipedOutputStream`;
        // 管道小于 1MB 时, 一个慢消费者 (TUN writeBlocking 最长等 10s) 就能把**整条会话**的读线程
        // 堵死在管道写上 —— 表现为所有通道一起零回程 (会话级冻结), 而非单连接慢。
        // 1MB 是该缺陷的实测安全值, 低档省下的 0.9MB/连接不值得换一次会话冻结。
        val minPipeBytes = 1 shl 20
        for (tier in tiers) {
            val limits = tier.preset()
            assertTrue(
                "$tier sshPipeBytes (${limits.sshPipeBytes}) 必须 ≥ $minPipeBytes (1MB): " +
                    "低于 1MB 时慢消费者会堵死 JSch 会话的唯一读线程 = 整条会话所有通道一起冻结",
                limits.sshPipeBytes >= minPipeBytes,
            )
        }
    }

    @Test
    fun `ssh send queue keeps at least 128 slots`() {
        // 下限理由: 64 段实测会出现上行重传风暴 (下行一堵时上行只能靠客户端 RTO 重传,
        // 1 分钟可达 ~16MB 上行 / 0.4MB 下行)。128 槽是"下行背压不拖垮上行"的实测下限,
        // 三档都必须守住 —— 这不是内存优化项, 是连通性项。
        val minQueueSlots = 128
        for (tier in tiers) {
            val limits = tier.preset()
            assertTrue(
                "$tier sshSendQueue (${limits.sshSendQueue}) 必须 ≥ $minQueueSlots: " +
                    "64 段实测出上行重传风暴 (下行背压期间上行只能靠客户端 RTO 恢复)",
                limits.sshSendQueue >= minQueueSlots,
            )
        }
    }

    @Test
    fun `per connection budget covers one full return batch`() {
        // 下限理由: 回程按 RETURN_BATCH_PACKETS 段一批交给 TunWriter, 组包时 serverSeq 已整体推进,
        // 本栈无重传 —— 单连接预算装不下一整批 (64 × 1460 ≈ 93KB) 就意味着稳态下回程缓冲反复溢出。
        // 用 `>=` 而不是 `==`: 预算含 2KB 冗余且档位间本就有差异, 这里只锁"不得低于一批"。
        val minBatchBytes = TcpStateMachine.RETURN_BATCH_PACKETS.toLong() * 1460L
        for (tier in tiers) {
            val limits = tier.preset()
            assertTrue(
                "$tier worstBytesPerConnection() (${limits.worstBytesPerConnection()}) 必须 ≥ " +
                    "RETURN_BATCH_PACKETS × 1460 ($minBatchBytes): " +
                    "一批回程组包后序号已推进, 预算装不下一批时缓冲会反复溢出且无重传可救",
                limits.worstBytesPerConnection() >= minBatchBytes,
            )
        }
    }

    @Test
    fun `invalid quotas are rejected`() {
        val limits = ResourceTier.DAY.preset()
        val bad = ResourceTier.DAY.defaultQuotas().toMutableMap()
        bad[AppCategory.BROWSER] = CategoryQuota(percent = 50, minConns = 8) // 和变 110
        assertNotNull(limits.validateQuotas(bad))

        val overFloor = ResourceTier.DAY.defaultQuotas().toMutableMap()
        overFloor[AppCategory.SOCIAL] = CategoryQuota(percent = 10, minConns = 999)
        assertNotNull(limits.validateQuotas(overFloor))
    }

    @Test
    fun `unknown tier name falls back to DAY`() {
        assertEquals(ResourceTier.DAY, ResourceTier.fromName(null))
        assertEquals(ResourceTier.DAY, ResourceTier.fromName("nonsense"))
        assertEquals(ResourceTier.LITE, ResourceTier.fromName("LITE"))
    }

    @Test
    fun `low ram devices default to LITE`() {
        assertEquals(ResourceTier.LITE, ResourceTier.recommendFor(isLowRamDevice = true, memoryClassMb = 512))
        assertEquals(ResourceTier.LITE, ResourceTier.recommendFor(isLowRamDevice = false, memoryClassMb = 192))
        assertEquals(ResourceTier.DAY, ResourceTier.recommendFor(isLowRamDevice = false, memoryClassMb = 512))
    }
}

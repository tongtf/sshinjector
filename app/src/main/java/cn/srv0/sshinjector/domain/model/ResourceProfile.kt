package cn.srv0.sshinjector.domain.model

/**
 * 资源档位 (P0)。
 *
 * 设计目标: 在不明显影响体验的前提下, 给"最坏情况"一个确定的上界。
 * 档位只决定**容量类参数** (连接数/缓冲/缓存/日志/看门狗目标), 不改变路由与协议语义。
 *
 * **默认档 [DAY]** 就是推荐值; [CUSTOM] 从 [DAY] 起步, 用户改哪项就覆盖哪项。
 */
enum class ResourceTier {
    /** 低配 / 省电: 目标 PSS 250MB, 适合 4GB 内存或不愿为代理多花内存的机器。 */
    LITE,

    /** 日常 (默认): 目标 PSS 400MB, 覆盖浏览/视频/Play/推送的常规并发。 */
    DAY,

    /** 大流量: 目标 PSS 500MB, 更大的单连接缓冲, 下载/视频优先。 */
    BULK,

    /** 自定义: 逐项可调, 其余参数取 [DAY]。 */
    CUSTOM,
    ;

    fun preset(): ProfileLimits =
        when (this) {
            LITE -> ProfileLimits.LITE_LIMITS
            DAY -> ProfileLimits.DAY_LIMITS
            BULK -> ProfileLimits.BULK_LIMITS
            CUSTOM -> ProfileLimits.DAY_LIMITS
        }

    fun defaultQuotas(): Map<AppCategory, CategoryQuota> =
        when (this) {
            LITE -> ProfileLimits.LITE_QUOTAS
            DAY, CUSTOM -> ProfileLimits.DAY_QUOTAS
            BULK -> ProfileLimits.BULK_QUOTAS
        }

    companion object {
        fun fromName(name: String?): ResourceTier = entries.firstOrNull { it.name == name } ?: DAY

        /** 低内存机型 (isLowRamDevice / memoryClass <= 256) 的推荐档。 */
        fun recommendFor(
            isLowRamDevice: Boolean,
            memoryClassMb: Int,
        ): ResourceTier = if (isLowRamDevice || memoryClassMb <= 256) LITE else DAY
    }
}

/** 应用分类 (P1): 分类只决定**配额**, 绝不改变路由。 */
enum class AppCategory {
    BROWSER,
    VIDEO,
    DOWNLOAD,
    SOCIAL,
    SYSTEM,
    OTHER,
    ;

    companion object {
        fun fromName(name: String?): AppCategory = entries.firstOrNull { it.name == name } ?: OTHER

        /** 推送/IM 类不允许被空闲回收, 见 [CategoryQuota.minConns] 的保底语义。 */
        val protectedFromReap: Set<AppCategory> = setOf(SOCIAL, SYSTEM)
    }
}

/**
 * 分类配额: 份额 + 保底。
 *
 * - [percent] 是**可借用**份额 (全局上限的百分比): 其它分类空闲时本分类可以超过它, 最多用到全局上限;
 * - [minConns] 是**不可借用**保底: 全局再挤也不能低于它 (社交/系统类必须保活);
 * - 约束: `Σpercent == 100` 且 `ΣminConns <= 档位连接上限` (由 [ProfileLimits.validateQuotas] 校验)。
 */
data class CategoryQuota(
    val percent: Int,
    val minConns: Int,
)

/**
 * 一个档位的全部容量参数。
 *
 * 每一项都对应一个原来写死的常量 (见 AGENTS「资源档位」), 改动前先读那里的约束:
 * 尤其是 `windowScale` 与 `pendingReturnBytes` 必须配套 (回程缓存 ≥ 通告窗口), 单独下调会丢回程数据。
 */
data class ProfileLimits(
    /** 全局并发上限 (所有出口共享)。 */
    val maxConnections: Int,
    /** JSch 通道输入管道上限 (`max_input_buffer_size`), 按需增长, 初始 32KB。 */
    val sshPipeBytes: Int,
    /** 回程通告窗口 scale (3 = 512KB): 与 [pendingReturnBytes] 配套。 */
    val windowScale: Int,
    /** 回程缓存上限 (SYN-ACK 前 / flush 期间), 必须 ≥ 通告窗口。 */
    val pendingReturnBytes: Int,
    /** 通道就绪前可缓存的上行数据上限。 */
    val pendingUpstreamBytes: Int,
    /** 每条连接的回程读缓冲。 */
    val relayBufferBytes: Int,
    /** 每条连接的上行发送队列槽数 (槽内容 ≤ MSS)。 */
    val sshSendQueue: Int,
    /** 域名统计条数上限。 */
    val domainStatsMax: Int,
    /** 假 IP 正向表 (ip→domain) 上限。 */
    val fakeIpMapMax: Int,
    /** 真实 IP 表上限。 */
    val realIpMapMax: Int,
    /** DNS 应答缓存条数上限。 */
    val dnsCacheMax: Int,
    /** 应用内日志页条数上限。 */
    val logUiMax: Int,
    /** TunWriter 队列容量 (条目)。 */
    val tunQueueMax: Int,
    /** 看门狗目标 PSS (MB)。 */
    val targetPssMb: Int,
) {
    /**
     * 单连接最坏 Java 缓冲 (字节): 管道 + 回程缓存 + 上行缓存 + 回程读缓冲 + 发送队列。
     * 只用于预算展示与看门狗预估, **不是**实际预分配 (管道按需增长)。
     */
    fun worstBytesPerConnection(): Long {
        // 上行队列受客户端接收窗口约束: 槽数 × 每槽最大块 只是上界, 实际不会超过通告窗口。
        val uplinkBound = minOf(sshSendQueue.toLong() * relayBufferBytes, 65535L shl windowScale)
        // 两个阶段互斥 (此前/建连中 vs 稳态), 取较大者而不是相加 —— 相加会高估一倍以上,
        // 而"最坏估算 ≤ 目标 PSS"的测试必须反映真实可达上界。
        val steady = sshPipeBytes.toLong() + relayBufferBytes + uplinkBound
        val startup = pendingReturnBytes + pendingUpstreamBytes + sshPipeBytes.toLong()
        return maxOf(steady, startup) + 2048L
    }

    /** 全局缓存/日志结构的最坏占用 (MB, 粗略: 0.2KB/条 + DNS 缓存 2KB/条)。 */
    fun worstGlobalCachesMb(): Int {
        val entries = domainStatsMax + fakeIpMapMax * 2L + realIpMapMax + logUiMax + tunQueueMax
        val bytes = entries * 200L + dnsCacheMax * 2048L + tunQueueMax.toLong() * RETURN_BATCH_BYTES
        return (bytes / BYTES_PER_MB).toInt()
    }

    /** 最坏 Java 堆 (MB): 连接缓冲 + 全局缓存 + UI/框架固定开销 (~40MB)。 */
    fun estimateWorstJavaMb(): Int {
        val perConnectionMb = maxConnections * worstBytesPerConnection() / BYTES_PER_MB
        return perConnectionMb.toInt() + worstGlobalCachesMb() + 40
    }

    /** 最坏 PSS (MB): Java + Compose/Skia native (~120MB) + Code/JIT/线程栈 (~50MB)。 */
    fun estimateWorstPssMb(): Int = estimateWorstJavaMb() + 120 + 50

    /** 校验分类配额是否自洽; 返回 null = 合法。 */
    fun validateQuotas(quotas: Map<AppCategory, CategoryQuota>): String? {
        if (quotas.size != AppCategory.entries.size) return "分类配额必须覆盖全部 ${AppCategory.entries.size} 类"
        val percentSum = quotas.values.sumOf { it.percent }
        if (percentSum != 100) return "分类份额之和必须为 100 (当前 $percentSum)"
        val minSum = quotas.values.sumOf { it.minConns }
        if (minSum > maxConnections) return "分类保底之和 $minSum 超过连接上限 $maxConnections"
        val overShare = quotas.filter { it.value.minConns > shareOf(it.key, quotas) }
        if (overShare.isNotEmpty()) {
            return "分类保底超过自身份额: " + overShare.keys.joinToString { it.name.lowercase() }
        }
        return null
    }

    private fun shareOf(
        category: AppCategory,
        quotas: Map<AppCategory, CategoryQuota>,
    ): Int {
        val percent = quotas[category]?.percent ?: 0
        return (maxConnections * percent / 100).coerceAtLeast(1)
    }

    companion object {
        private const val BYTES_PER_MB = 1024L * 1024L

        /** TunWriter 队列里一条 = 一批回程段 (RETURN_BATCH_PACKETS=64 × ~1460B)。 */
        private const val RETURN_BATCH_BYTES = 64L * 1460L

        val LITE_LIMITS =
            ProfileLimits(
                maxConnections = 48,
                // 1MB 是"JSch 单读线程 + 慢消费者"的历史安全值 (32KB 会把整条会话冻死);
                // 低档也不能低于它 —— 省下的 0.9MB/连接不值得换一次会话级冻结
                sshPipeBytes = 1 shl 20,
                windowScale = 2,
                pendingReturnBytes = 256 * 1024,
                pendingUpstreamBytes = 128 * 1024,
                relayBufferBytes = 16 * 1024,
                // 128 段是实测下限: 64 段时下行一堵就出现上行重传风暴 (1 分钟 16MB 上行 / 0.4MB 下行)
                sshSendQueue = 128,
                domainStatsMax = 4000,
                fakeIpMapMax = 4096,
                realIpMapMax = 2048,
                dnsCacheMax = 128,
                logUiMax = 600,
                tunQueueMax = 128,
                targetPssMb = 300,
            )

        val DAY_LIMITS =
            ProfileLimits(
                maxConnections = 96,
                sshPipeBytes = 1 shl 20,
                windowScale = 3,
                pendingReturnBytes = 512 * 1024,
                pendingUpstreamBytes = 256 * 1024,
                relayBufferBytes = 32 * 1024,
                sshSendQueue = 128,
                domainStatsMax = 8000,
                fakeIpMapMax = 8192,
                realIpMapMax = 4096,
                dnsCacheMax = 256,
                logUiMax = 1000,
                tunQueueMax = 128,
                targetPssMb = 400,
            )

        val BULK_LIMITS =
            ProfileLimits(
                maxConnections = 144,
                sshPipeBytes = 1 shl 20,
                windowScale = 3,
                pendingReturnBytes = 512 * 1024,
                pendingUpstreamBytes = 256 * 1024,
                relayBufferBytes = 64 * 1024,
                sshSendQueue = 128,
                domainStatsMax = 20000,
                fakeIpMapMax = 16384,
                realIpMapMax = 8192,
                dnsCacheMax = 512,
                logUiMax = 2000,
                tunQueueMax = 256,
                targetPssMb = 500,
            )

        val LITE_QUOTAS: Map<AppCategory, CategoryQuota> =
            mapOf(
                AppCategory.BROWSER to CategoryQuota(40, 4),
                AppCategory.VIDEO to CategoryQuota(20, 2),
                AppCategory.DOWNLOAD to CategoryQuota(15, 1),
                AppCategory.SOCIAL to CategoryQuota(10, 3),
                AppCategory.SYSTEM to CategoryQuota(10, 2),
                AppCategory.OTHER to CategoryQuota(5, 1),
            )

        val DAY_QUOTAS: Map<AppCategory, CategoryQuota> =
            mapOf(
                AppCategory.BROWSER to CategoryQuota(40, 8),
                AppCategory.VIDEO to CategoryQuota(20, 4),
                AppCategory.DOWNLOAD to CategoryQuota(15, 2),
                AppCategory.SOCIAL to CategoryQuota(10, 6),
                AppCategory.SYSTEM to CategoryQuota(10, 4),
                AppCategory.OTHER to CategoryQuota(5, 2),
            )

        val BULK_QUOTAS: Map<AppCategory, CategoryQuota> =
            mapOf(
                AppCategory.BROWSER to CategoryQuota(40, 8),
                AppCategory.VIDEO to CategoryQuota(20, 4),
                AppCategory.DOWNLOAD to CategoryQuota(15, 2),
                AppCategory.SOCIAL to CategoryQuota(10, 6),
                AppCategory.SYSTEM to CategoryQuota(10, 4),
                AppCategory.OTHER to CategoryQuota(5, 2),
            )
    }
}

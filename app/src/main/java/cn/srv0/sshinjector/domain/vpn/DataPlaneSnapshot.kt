package cn.srv0.sshinjector.domain.vpn

/**
 * 数据面快照 (60s 一条) 的**纯文本构建 + 速率算术**。
 *
 * 为什么单独抽出来: 无 adb 现场里这条日志是唯一的观测面, 文案本身就是接口 ——
 * - 方向语义必须钉死: `upBytes` = **读 TUN** = 上行 (应用 → 远端), `downBytes` = **写 TUN** = 下行
 *   (远端 → 应用)。历史上把"写 TUN"打印成"上行", 直接导致"上行是下行 12 倍"的误判,
 *   把排障带偏一整天 (见 `AGENTS.md` 方向语义那条)。
 * - 字段会随排障需要增删 (TUN 写丢弃 / 残留未解析 / 空丢包 / TCP / UDP / IPv6 / 隧道侧)。
 *   抽成纯函数后可以逐字锁进单测, 改动不会静默丢字段。
 *
 * 纯粹的字符串拼装, 不读任何全局状态; 计数器由调用方 ([cn.srv0.sshinjector.domain.usecase.VpnController])
 * 采样后传入。
 *
 * @param upBytes 读 TUN 累计字节 (上行)
 * @param downBytes 写 TUN 累计字节 (下行)
 * @param packetsReceived 读 TUN 累计包数
 * @param packetsSent 写 TUN 累计包数
 * @param rateText [rateText] 生成的本窗口速率文案
 * @param tunControlDropped 因写队列满被丢弃的**控制包**个数
 * @param tunControlDroppedBytes 同上的字节数
 * @param tunTrailingDropped 定界失败被丢弃的残留字节
 * @param tunNoInterfaceDropped 无 TUN 接口时丢弃的包数
 * @param logDropped 应用内日志因缓冲满 (慢订阅者) 被丢弃的行数 = `AppLogHub.emitFailureCount()`。
 *   进程级累计、跨会话不清零 —— 判读看两次快照之差。快照本身也走同一日志出口: 缓冲满时它自己
 *   也可能被丢, 所以该值只保证"已写出的快照"可见
 * @param auditLines 审计环当前行数 = `AppLogHub.auditSnapshot().size` (WARNING/ERROR 的独立有界副本,
 *   进程级、跨会话不清零)。普通日志丢了, 故障证据仍在这里
 * @param auditDropped 审计环满时被淘汰的故障行数 = `AppLogHub.auditDroppedCount()`。与 [auditLines]
 *   分两次加锁读取, 并发写入下两值可能差一条 —— 只作诊断, 不参与任何决策
 * @param dnsTagRejected 当前 TUN 写出口因 DNS 会话代际不符而拒绝的应答数 =
 *   `TunWriter.tagRejectedCount()`。**按出口实例计数 (会话级)**: 每次 `startTunWriter` 新建出口
 *   即从 0 开始, 断开重连后归零 (与进程级、跨会话累计的 [logDropped]/[auditLines] 口径相反)。
 *   生产上必须恒为 0; 非 0 = 旧会话应答被结构性挡在新出口之外 (安全, 但说明有路径没复核干净)。
 *   只作诊断, 不参与任何决策。**无默认值**: 采样点漏传会被编译器拦下, 而不是静默渲染成健康的 0
 * @param reconcilerJobs 出口对账 scope 的存活子任务数 =
 *   `VpnController.reconcilerJobCount()`。该 scope 刻意是**进程级** (不随会话取消), 正常恒为
 *   1 (对账 collector); 跨 connect/disconnect 不增长。持续增长 = 每次会话多留一条常驻任务
 *   (对账 scope 泄漏)。只作诊断, 不参与任何决策。**无默认值**: 同 [dnsTagRejected]
 * @param tcpDiagnostics `PacketProcessor.tcpDiagnostics()`
 * @param udpDiagnostics `PacketProcessor.udpDiagnostics()`
 * @param ipv6Diagnostics `PacketProcessor.ipv6Diagnostics()`
 * @param tunnelDiagnostics 活跃隧道的 `tunnelDiagnostics()` (代理连接/流量 + SSH 会话池 + SSH IO 线程池)
 * @param resourceDiagnostics 本栈自己的资源占用 (TUN 写队列深度、DNS 映射表占用) —— 泄漏类问题的判据
 * @param failureSummary [cn.srv0.sshinjector.domain.obs.AppMetrics] 的会话失败归因;
 *   空串 = 本会话无 WARNING/ERROR, 渲染时整节省略 (健康会话不产生噪声, 也不打印"0 次"假数据)
 * @param exitDiagnostics 多出口诊断 (每出口连接/流量/状态 + 应用命中)。
 *   空串 = 多出口关闭, 渲染时整节省略 —— 关闭时快照与改造前**逐字节一致** (设计 §10 I-20)
 */
internal data class DataPlaneSnapshot(
    val upBytes: Long,
    val downBytes: Long,
    val packetsReceived: Long,
    val packetsSent: Long,
    val rateText: String,
    val tunControlDropped: Long,
    val tunControlDroppedBytes: Long,
    val tunTrailingDropped: Long,
    val tunNoInterfaceDropped: Long,
    val logDropped: Long,
    val auditLines: Int,
    val auditDropped: Long,
    val dnsTagRejected: Long,
    val reconcilerJobs: Int,
    val resourceDiagnostics: String,
    val tcpDiagnostics: String,
    val udpDiagnostics: String,
    val ipv6Diagnostics: String,
    val tunnelDiagnostics: String,
    val failureSummary: String,
    val exitDiagnostics: String = "",
) {
    fun render(): String {
        // 逐节拼接后统一 join: 任一诊断串为空 (如无 UDP / 无 IPv6 / 多出口关闭) 时**整节省略**,
        // 不留下 ` ·  · ` 这样的悬空分隔符 —— 空节既没有信息量, 还会让肉眼/正则判读误以为字段丢了。
        // 与 failureSummary / exitDiagnostics 原本的省略语义保持一致。
        val sections =
            buildList {
                add("数据面快照")
                add("上行 $upBytes B / 下行 $downBytes B")
                add("包 ↑$packetsReceived ↓$packetsSent")
                add(rateText)
                add("TUN 写丢弃 $tunControlDropped 个(${tunControlDroppedBytes}B 控制包)")
                add("TUN 残留未解析 ${tunTrailingDropped}B")
                add("TUN 接口空丢包 $tunNoInterfaceDropped")
                // 日志丢弃: AppLogHub.tryEmit 失败数 (慢订阅者占满 replay+extra 缓冲)。
                // 紧挨 TUN 丢弃计数 = 所有"丢了什么"聚在同一段; 0 也显式打印,
                // "字段缺失"与"确实是 0" 能区分开。
                add("日志丢弃 $logDropped")
                // 审计环: WARNING/ERROR 的第二份有界副本, 普通流丢行时故障证据仍在这里。
                // 与日志丢弃紧邻且同样 0 也显式打印 (空环 vs 字段缺失必须可分)。
                add("审计日志 $auditLines(丢弃 $auditDropped)")
                // DNS 代际拒绝: 按写出口实例计数 (会话级, 换出口即归零), 与上面两个进程级
                // 计数口径相反。生产上必须恒为 0, 0 也显式打印 (字段缺失与 0 必须可分)。
                add("DNS 代际拒绝 $dnsTagRejected")
                // 出口对账 scope 的存活子任务数: 该 scope 是进程级、刻意不随会话取消,
                // 正常恒为 1 (对账 collector)。0 也显式打印 (字段缺失与 0 必须可分),
                // 持续增长才是泄漏 (每次会话多留一条常驻任务)。
                add("reconciler 子任务 $reconcilerJobs")
                listOf(
                    resourceDiagnostics,
                    tcpDiagnostics,
                    udpDiagnostics,
                    ipv6Diagnostics,
                    tunnelDiagnostics,
                    failureSummary,
                    exitDiagnostics,
                ).forEach { section -> if (section.isNotBlank()) add(section) }
            }
        return sections.joinToString(" · ")
    }

    companion object {
        private const val KB = 1024L
        private const val MB = KB * 1024
        private const val GB = MB * 1024

        /**
         * 字节数的人类可读形式 (出口段的 `↑1.2MB ↓8.4MB`)。
         *
         * 固定 `Locale.ROOT`: 俄语等locale的小数分隔符是逗号, 用默认 locale 会让同一条快照
         * 在不同语言下出现 `1,2MB` / `1.2MB` 两种形态, 日志判读与正则匹配都会受影响。
         */
        fun bytesText(bytes: Long): String {
            if (bytes <= 0) return "0B"
            return when {
                bytes < KB -> "${bytes}B"
                bytes < MB -> decimal(bytes, KB, "KB")
                bytes < GB -> decimal(bytes, MB, "MB")
                else -> decimal(bytes, GB, "GB")
            }
        }

        private fun decimal(
            value: Long,
            unit: Long,
            suffix: String,
        ): String = String.format(java.util.Locale.ROOT, "%.1f%s", value.toDouble() / unit, suffix)

        /**
         * 本窗口速率文案。
         *
         * @param windowSec 距上一窗口的秒数; `<= 0` 表示还没有可比基线 (首窗口),
         *   返回 "速率待下一窗口", 而不是拿累计值除以 0/1 编出假速率。
         * @param up / [down] 本窗口末的累计值
         * @param prevUp / [prevDown] 上一窗口末的累计值
         */
        fun rateText(
            windowSec: Long,
            up: Long,
            down: Long,
            prevUp: Long,
            prevDown: Long,
        ): String =
            if (windowSec > 0) {
                val upRate = (up - prevUp) / windowSec
                val downRate = (down - prevDown) / windowSec
                "↑$upRate B/s ↓$downRate B/s"
            } else {
                "速率待下一窗口"
            }
    }
}

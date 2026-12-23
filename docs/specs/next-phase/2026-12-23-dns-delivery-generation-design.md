# DNS 投递代际: 关闭 `acceptForDelivery` 与 `TunWriter` 入队之间的"一包"窗口

> 流 2 · 2026-12-23 · **只写文档, 不含实现**。由 `docs/specs/next-phase/2026-12-23-flow-logic-wave-plan.md` 第 2 行派生。
> 前置依赖: 流 3「`DnsResponse` 代际显式化」—— 本文的端到端保证以 §2 的 **P1** 为前提; 单独落地只能把"错投"降级成"丢弃"。
> 现状来源: `VpnTunIo.kt:321-346`、`DnsResponseQueue.kt:150-158`、`DnsDiagnostics.kt:25-31`、`TunWriter.kt:106-163`、`VpnSessionLifecycle.kt:101,225`。

## 0. 结论

- 根因不是"检查与入队之间少了一把锁", 而是**检查的对象 (可变的全局代际) 与写入的对象 (可被换掉的 `TunWriter`) 都不是不可变的**; 任何 check-then-write 在两者都可能变化时都不成立。
- 推荐 **B: 会话作用域写出口身份** —— 每个 `TunWriter` 创建时绑定不可变 `sessionTag` (= 创建时的 DNS 会话代际), 带标签的写只在 `tag == sessionTag` 时入队。"旧会话的应答"因此在结构上不可能进入新会话的写出口, 且**写入路径不取任何锁**。
- 明确否决 **C** (在 `sessionLock` 内入队): 即便入队非阻塞, 也会引入 `sessionLock → 写队列锁` 的嵌套与"队列满回退"的二次窗口; 任何跨一次可能阻塞的 TUN 写的持锁变体更是禁止 (队列满最长等 10s, 会把断开路径的 `resetSessionState` 一起卡住)。

## 1. 现状与精确交错

### 1.1 相关路径

- 投递协程 `VpnController.dnsResponseDeliveryLoop` (`VpnTunIo.kt:321-346`): `pollResponse()` (`DnsResponseQueue.kt:133`) 取走应答 → `acceptForDelivery()` (`VpnTunIo.kt:328`, 实现在 `DnsResponseQueue.kt:150-158`) → `writeDnsResponse()` (`VpnTunIo.kt:329`, 实现在 `:288-314`) → `writePacketToTun()` (`:413-421`) **重读 `tunWriter` 字段** → `TunWriter.writeBlocking()`。
- 会话边界 (断开/重连/强制重置): `resetSessionState()` (`DnsDiagnostics.kt:25-31`) 在 `sessionLock` 内推进代际、清在途查询/缓存、排空 `pendingResponses`; `closeTunWriter()` / `startTunWriter()` (`VpnTunIo.kt:397-401` / `:359-394`) 关闭并替换 `tunWriter`。顺序: 连接时 reset 在 `VpnSessionLifecycle.kt:101`, `startTunWriter` 在 `:225`; 断开时 reset 与 close 都在 `SessionTeardown` 序列里 (`:386` / `:419`)。
- `tunWriter` 字段是 `@Volatile` (`VpnController.kt:138`)。
- 取消兜不住: `disconnect` 先 `coroutineContext.cancelChildren()` (`VpnController.kt:425`), 但下表的 ②~⑥ 之间**没有挂起点**, 取消不会被观察到, 已在手的那条应答会走完。

### 1.2 交错 (线程 D = 投递协程, R = 会话边界)

| # | 线程 D | 线程 R |
|---|---|---|
| ① | `pollResponse()` 取到 `resp(generation = G)` | |
| ② | `acceptForDelivery`: `G == sessionGeneration` → true, **释放 `sessionLock`** | |
| ③ | | `resetSessionState`: 代际 → `G+1`, 排空 `pendingResponses` |
| ④ | | `closeTunWriter()` 关旧出口 → `startTunWriter()` 建新出口 |
| ⑤ | 组包; `writePacketToTun` 读到**新** `tunWriter` | |
| ⑥ | `writeBlocking` → **新会话的 TUN** | |

### 1.3 为什么"先检查再写"不够

1. **检查的不是写入目标**: ② 检查的是全局代际, ⑥ 写的是另一个对象; ④ 换掉对象后, ② 的结论对 ⑥ 没有任何约束。
2. **没有 happens-before**: `sessionLock` 只覆盖 ② 与 ③ 的比对, 不覆盖 ⑤/⑥; ② 到 ⑥ 的间隔无界 (组包分配、协程抢占、队列满时最长 10s 等待)。
3. **字段被重读**: 即便循环在 ② 之前捕获 writer, `writeDnsResponse` → `writePacketToTun` 仍会重读 `tunWriter` (`VpnTunIo.kt:414`), 捕获形同虚设。
4. **后果不是"多一个包"**: 旧客户端的 5-tuple (端口复用) + 旧 DNS 事务 ID 可能被新会话解析器接受, 把错误 IP 写进客户端缓存整个 TTL; 也可能只是让新客户端收到无主应答并触发一次无效重试。两者都无声。

### 1.4 相邻的同类窗口

`VpnPacketRouting.kt:309-316` 的 DNS 绕过路径是同一形状: `sessionGen != currentGeneration()` 之后 `writeToTun(responsePkt)` 又重读 `tunWriter`。本文的 API 对它是现成的, 但按波次分工不在本设计范围 (§8 R3)。

## 2. 不变量

- **INV-D**: 若 `resp.generation = G`, 则 `resp` 的字节只允许写进"会话 G 的 TUN 输出流"。
- **P1 (流 3 提供)**: `resp.generation` = **产生该应答的在途查询**所属的会话代际, 不是构造 `DnsResponse` 那一刻的当前值。
- **O1 (本设计依赖的连接顺序)**: 带标签 `G'` 的写出口只会在代际 `G'` 已发布之后被创建 (`VpnSessionLifecycle.kt:101` 先于 `:225`); 同一会话内 `rebuildTunInterfaceInternal` (`VpnSessionLifecycle.kt:330-359`) 可以同代际换出口, 不破坏任何东西。
- **推论**: 不需要让"检查 + 入队"原子; 只需要让**被检查的身份 == 写入目标的身份, 且该身份不可变**。

## 3. 选项

**A. 在 `TunWriter` 入队处比对当前代际** (`writeBlocking(data, expectedGeneration)` 内读 `dnsSessionGeneration`)。
安全性在正确使用时与 B 等价, 但让通用写出口依赖 DNS 的全局状态: 单测必须操纵全局代际, 未来任何"重挂输出流"的改动都会静默破坏它, 且比对与入队仍是对可变量的 check-then-act。**判定: 可作为 B 的最小退化版, 不单独推荐。**

**B. 会话作用域写出口身份** (推荐)。
`TunWriter` 创建时绑定不可变 `sessionTag`; 带标签写入在入队前比对 `tag == sessionTag`。检查对象就是写入对象本身, 出口不能被重定向到别的会话, 无需锁。代价: `TunWriter` 多一个构造参数和一个方法, `startTunWriter` 需要取样代际。

**C. 只在 `sessionLock` 内做非阻塞入队。**
需要新增 `tryEnqueue(): PendingHandle?` + 锁外 `await(handle)`; 队列满时回退到阻塞写又会重开窗口 (或必须再叠加标签与排空)。收益: `TunWriter` 不必加标签。代价: 数据路径多持一把会话锁、锁嵌套 (`sessionLock → 队列锁`)、两段式 API 与新的失败模式。**判定: 否决**; 任何"持 `sessionLock` 跨一次可能阻塞的 TUN 写"的变体直接禁止。

**D. reset 时排空/标记 `TunWriter` 队列。**
队列是混合载荷 (TCP 回程/控制包/DNS) 的 FIFO; 精确摘除需要逐条标签 + 遍历删除 (`ArrayBlockingQueue` 迭代器 `remove` 持队列锁, O(n)), 摘出后重新入队还会与并发生产者乱序。**判定: 否决为主方案**; B 成立后也无必要 (旧队列只通向旧流, `closeTunWriter()` 本来就排空/结算)。

**E. 接受残余。**
单条 UDP 包、概率低、影响有限。但代价是一次静默的错误答案 (端口复用 + 事务 ID 碰撞) 和一条无法从日志识别的污染, 而 B 的改动足够小。**判定: 否决**, 只在 §8 记录。

## 4. 推荐方案 B: 会话作用域写出口身份

### 4.1 API

```kotlin
// TunWriter.kt
class TunWriter(
    // ... 既有参数 ...
    /** 本写出口所属会话的代际; 不可变。null = 不校验身份 (仅测试/非会话用途)。 */
    private val sessionTag: Long? = null,
) : TunSink, AutoCloseable {

    private val tagRejected = java.util.concurrent.atomic.AtomicLong(0)

    /** 带会话代际的阻塞写: tag 不等于 [sessionTag] 时**不入队**、立即返回 false。 */
    fun writeBlockingTagged(data: ByteArray, tag: Long): Boolean {
        if (sessionTag == null || tag != sessionTag) {
            tagRejected.incrementAndGet()
            return false
        }
        return writeBlocking(data) // 队列满的等待/失败语义与今天完全一致
    }

    internal fun sessionTagForTest(): Long? = sessionTag
    internal fun tagRejectedForTest(): Long = tagRejected.get()
}
```

不在 `TunSink` 接口上开这个方法: 只有 DNS 应答带代际, 测试替身若默认"接受任意标签"会把不变量悄悄放空; 留在 `TunWriter` 上是 fail-closed 的。

### 4.2 协议与正确性

1. **谁持锁**: `sessionLock` 仍只属于 `DnsInterceptor` (代际发布 + 队列排空的互斥); `TunWriter` 内部只有自己的队列锁。**两者永不嵌套**。
2. **什么原子**: `resetSessionState` = 代际递增 + 排空队列 (既有, 锁内)。`startTunWriter` = 创建出口并写入 `sessionTag = dnsSessionGeneration.get()`, 与 reset 的顺序由 O1 保证。带标签写入 = 读不可变 `sessionTag` + 比对 + `offer` 到该出口自己的队列。
3. **队列满**: 标签不符 → 立即 false, 只计 `tagRejected`, **不调 `onWriteFailed`** (不是数据面故障, 不污染 TUN 分段健康)。标签相符 → 既有 `writeBlocking`: 有界等待 (`queueWaitTimeoutMs`, 10s) → 超时 `onWriteFailed(null)` + false。
4. **`writeBlocking` 如何在锁外**: 写入路径根本不取 `sessionLock`; `acceptForDelivery` 比对完即释放, 最长 10s 的等待因此不可能拖住 `resetSessionState`。
5. **reset 如何排空旧包**: ① reset 在 `sessionLock` 内排空 `pendingResponses` (既有); ② 已在手的那条由 `acceptForDelivery` 按代际拒绝; ③ 若它在 reset 之前通过了 ②, 写的时候要么还是旧出口 (投旧流), 要么已被换新 (标签不符 → 丢弃), **不可能投新流**; ④ 断开序列里 `closeTunWriter()` 排空/结算旧队列, 新会话拿到全新队列。所以不需要对队列做手术。
6. **INV-D 证明**: 入队瞬间, `tag(resp) == sessionTag(W)` 要么成立要么不成立。成立 ⇒ W 创建时代际就是 G (O1 + 标签来源), 且 W 的流永不重定向 (一次性 `attach`) ⇒ W 的流属于会话 G; 不成立 ⇒ 直接拒绝。二者都满足 INV-D。
7. **不变量自检**: 生产上 `tagRejected` 必须恒为 0; 非 0 = P1 被违反或 O1 被破坏, 节流 WARNING 并进快照 (与 `地址惰性失效` 同一思路), 不参与任何决策。

### 4.3 数据结构与字段

| 位置 | 变更 |
|---|---|
| `TunWriter` | 不可变 `sessionTag: Long?`; 私有 `tagRejected: AtomicLong`; 新方法 `writeBlockingTagged`; `attach` 改一次性 (重复挂载抛 `IllegalStateException`, 保住"出口不可重定向") |
| `VpnController` | 无新字段; `tunWriter` 保持 `@Volatile` |
| `DnsInterceptor` / `DnsResponse` | 无变更 (代际字段由流 3 收口) |

### 4.4 文件清单 (实现波次)

- 改: `app/src/main/java/cn/srv0/sshinjector/domain/vpn/TunWriter.kt`
- 改: `app/src/main/java/cn/srv0/sshinjector/domain/usecase/VpnTunIo.kt` (`startTunWriter` 取样标签; `writeDnsResponse` 走 `writeBlockingTagged`; 可选: 循环内单次捕获 writer 并透传, 让旧包投旧 TUN 而不是被丢)
- 测: `app/src/test/java/cn/srv0/sshinjector/domain/vpn/TunWriterTest.kt`, `app/src/test/java/cn/srv0/sshinjector/domain/vpn/DnsResponseQueueTest.kt`, `app/src/test/java/cn/srv0/sshinjector/domain/usecase/DnsDeliveryGenerationSourceGuardTest.kt`
- 文档: `AGENTS.md` 的 DNS 残余窗口段 (落地后改写), `docs/specs/2026-10-18-device-verification-checklist.md` (新增一条重连场景)
- 门禁: `scripts/mutation_smoke.py` 新增锚点

## 5. 测试矩阵

全部用 fake `OutputStream` + `CountDownLatch`, 有界 `await(timeout)`; 不 sleep 赌时序。

| # | 场景 | 构造 | 断言 |
|---|---|---|---|
| T1 | 同标签正常写 | writer(tag=7); `writeBlockingTagged(p, 7)` | true; 流收到 p; `onWritten` 一次 |
| T2 | 异标签写 | writer(tag=7); `writeBlockingTagged(p, 8)` | false; 流零字节; `onWritten` 0; `tagRejected == 1`; 立即返回 |
| T3 | 无身份出口拒绝带标签写 | writer(tag=null) | false; fail-closed |
| T4 | 队列满 + 异标签 | capacity=1, 先占满一条; 再异标签写 | 立即 false, 不进入 10s 等待 |
| T5 | 队列满 + 同标签 | 同上, 写线程闩锁放行 | 仍在等待并最终成功, 证明标签检查在阻塞之前 |
| T6 | close 后带标签写 | `close()` 后 | false, 不抛, 不永久等待 |
| T7 | reset 先于 accept | 持 `sessionLock` 的线程 reset; 投递线程 `acceptForDelivery` | false; `staleDnsResponses + 1` |
| T8 | accept 通过 → reset → 换出口 | 闩锁卡在 accept 之后; 主线程 reset + 新建 writer(tag=G+1) | 新 writer `writeBlockingTagged(p, G)` = false; 新流零字节 |
| T9 | accept 通过 → reset → 旧出口仍在 | 同上但不 close 旧 writer | 旧 writer 接受 p 并写旧流; 新流零字节 (旧包只能投旧 TUN) |
| T10 | `tunWriter == null` | | 不写; 计数口径与今天一致 (或明确改为 no-op, 实现里写 old→new) |
| T11 | 锁独立 (防 C 回归) | 线程 D 卡在同标签的队列满等待; 主线程 `synchronized(sessionLock) { resetSessionState() }` | 主线程 ≤1s 完成, 不死锁 |
| T12 | 结构守卫 | 读源码 | `writeDnsResponse` 不出现 `tunWriter` 字段读取; 有且仅有一次 `writeBlockingTagged(..., response.generation)` |

变异锚点 (`scripts/mutation_smoke.py`): ① 删掉 `writeBlockingTagged` 的标签比对; ② 把 `writeDnsResponse` 改回 `writePacketToTun(packet)` (丢标签)。两者都必须让 T2/T12 变红。

## 6. 性能与死锁

- **开销**: 每条 DNS 应答多一次字段读 + 一次 `Long` 比较, 零分配、零锁; 相对 `pollResponse`/组包/一次 TUN 写可忽略。
- **锁图**: `sessionLock` 内部只做内存操作与非阻塞日志 (既有约束); `TunWriter` 队列锁只被入队者与写线程持有。两者无边 → 无环; B 不引入新的锁序。
- **阻塞点**: 唯一阻塞等待是 `writeBlocking` 的队列空间等待 (有界 10s), 在投递协程上, 不持 `sessionLock`, 也不持写队列锁以外的锁。
- **为什么否决 C**: 它把 `sessionLock` 放进数据路径, 制造 `sessionLock → 队列锁` 嵌套; 未来队列回调一旦触及 DNS 侧状态就是反向嵌套; 而"队列满回退"若不叠加标签, 又回到本文要修的窗口。B 用不可变身份一次性消掉问题。
- **内存**: `tagRejected` 是一个 `AtomicLong`; 无队列增长。

## 7. 上线与回滚

- 单个 PR, 无数据库/schema/配置迁移, 无用户可见文案变化; 回滚 = revert 该提交, 行为退回 §1 的残余窗口。
- 顺序建议: 流 3 先 (或同一波) → 本文实现 → 更新 `DnsDeliveryGenerationSourceGuardTest` 与 `AGENTS.md` 残余窗口段 → 清单加一条"重连时在途 DNS"场景。
- 实现波次验证: `./gradlew testDebugUnitTest ktlintCheck detekt lint` + `python3 scripts/check_file_size.py --strict`; 变异冒烟按 §5 锚点。
- 真机: DNS 活跃时切换网络/重连, 导出日志确认 `tagRejected` 为 0, 且除既有的 "DNS 陈旧应答丢弃" 外无新告警。

## 8. 残余风险

- **R1 (最大)**: 依赖 P1。若流 3 未落地, 旧查询的应答可能在 reset 之后才构造而带上**新**代际 (`DnsInterceptor.kt:317` 的默认参数), 此时新出口标签恰好匹配, B 也拦不住。B 只对"代际正确地标识了来源会话"的应答有效。
- **R2**: 同一会话内 `rebuildTunInterfaceInternal` 换出口时, 在途应答可能进入刚被 close 的旧出口而丢失 (客户端会重试); 不会跨会话。
- **R3**: `VpnPacketRouting.kt:309-316` 的绕过路径仍有同类窗口, 本文不覆盖。
- **R4**: 队列满时同标签写仍可能等满 10s (既有语义), 期间后续 DNS 应答被延后; 这是背压, 不是泄漏。
- **R5**: 标签只保护"进入写出口"这一步; 一旦入队, 旧出口写到旧流的包无法撤回 (也不需要撤回)。

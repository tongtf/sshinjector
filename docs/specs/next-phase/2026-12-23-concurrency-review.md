# L40 · 并发对抗评审 (资源泄漏波次, 2026-12-23)

> 只读评审。范围: `TunWriter.close()`, `SshIoDispatcher.onRejected` 抛出, `TcpStateMachine.reset()`
> 取消子协程, `TcpHandshake` 取消重抛, `DomainStatsStore.sessionEpoch`,
> `HostKeyTrustCoordinator.Pending.cancelled` 竞态, 以及它们的测试。
> 行号对应当前**未提交工作树** (HEAD `391efd8` + 整树改动), 重构后可能漂移。
>
> 方法: 逐行读源码与测试; 对 kotlinx-coroutines 1.10.1 的派发语义用 `javap` 直接核
> `~/.gradle/.../kotlinx-coroutines-core-jvm-1.10.1.jar` 的字节码 (见 §6), 不靠记忆。
> L16 helper 已存在并已交叉核对: `SshIoDispatcher.launchSshTask`/`sshScope`
> (`SshIoDispatcher.kt:138-169`), 调用点 `Socks5Connection.kt:205`、`TcpDownlink.kt:364`、
> `Socks5Relay.kt:94`。

## 0. 结论速览

| 区 | CONFIRMED BUG | THEORETICAL | OK |
|---|---|---|---|
| 1 TunWriter | 0 | 3 | 2 |
| 2 SshIoDispatcher | 0 | 2 | 3 |
| 3 TcpStateMachine.reset | 2 | 2 | 1 |
| 4 DomainStatsStore | 0 | 1 | 3 |
| 5 HostKeyTrustCoordinator | 0 | 3 | 3 |
| **合计 (25 条)** | **2** | **11** | **12** |

判定口径 (与任务一致):
- **CONFIRMED BUG** = 机制由代码可证 (无锁/无 join/无复查), 触发是正常操作 (不是罕见硬件), 有实际后果;
- **THEORETICAL** = 逻辑上成立, 但需要特定的罕见交错/前提 (内核写永不返回、池与溢出同时打满、同 host:port 异指纹…);
- **OK** = 尝试构造的失败交错不成立, 或后果被契约明确接受并有文档。

---

## 1. `TunWriter.close()` (L2)

改动 (`git diff HEAD`): 首次有界 join 超时后计 `stuckJoins` → 关闭已挂载流解阻塞 → 第二次有界 join;
`attach` 只允许一次; 新增 `sessionTag`/`writeBlockingTagged`。

### 1.1 两个并发 close 调用者 → **OK**

`TunWriter.kt:296` 的 `accepting.compareAndSet(true,false)` 是唯一占位: 只有赢家走 297-310 的
join/关流/`failRemaining`。输家立刻返回, 不碰 `stream`, 不重复计 `stuckJoins`
(`TunWriterTest.kt:356` 断言 "join 超时只计一次")。

唯一需要注意的: 输家的上层 (`VpnController.closeTunWriter`, `VpnTunIo.kt:411-415`) 会继续把
`tunWriter` 置 null 并 (在 `closeAllStreamsSafely`, `VpnSessionLifecycle.kt:413-426`) 关闭
`outputStream`。于是赢家稍后 `closeAttachedStream()` (`TunWriter.kt:335-343`) 可能对同一个流
再关一次。生产上是 `FileOutputStream` (幂等), KDoc 已写明; 对非幂等的自定义流会多一次 close
(只影响测试替身)。**双 close 的流关闭在 TunWriter 内恰好一次**, 不会被并发放大。

### 1.2 close 之后仍被接受的 `write` (控制包) → **THEORETICAL**

具体交错:
1. 线程 `ssh-io` (或 `DefaultDispatcher-worker-N`) 调 `write(packet)` (`TunWriter.kt:158`):
   `accepting.get()` 读到 `true`;
2. 线程 `main`/断开协程在 `close()` (`:295`) CAS 成功, 写线程排空退出, `failRemaining()` (`:435`)
   跑完;
3. 上述 `write` 才执行 `queue.offer(Pending(data))` → 成功, 返回 `true`。

该条目此后**没有任何人处理** (写线程已退出、`failRemaining` 已跑过)。它没有 latch, 不阻塞任何线程,
只随实例被 GC; 但 `write` 的返回值撒谎了, 而 `writeSynAck` (`TcpPacketBuilder.kt:45-52`) 正是
**以返回值决定是否发布 `synAckWritten`**。若这次被"接受"的包是 SYN-ACK, 回程闸门
(`TcpDownlink.kt:82-90`) 会认为客户端已收到 SYN-ACK 而放行 `pendingReturn` → 客户端在 SYN_SENT
丢弃 → `serverSeq` 已推进、本栈无重传 = 该连接永久洞。触发前提是断开/重建 (`rebuildTunInterfaceInternal`,
`VpnSessionLifecycle.kt:330-359`) 正好与一次 SYN-ACK 写并发, 且 offer 落在 close 完成之后。

现有测试只钉住 "close 返回之后的写被拒" (`TunWriterTest.kt:365-383`), 没有覆盖 "检查通过、offer 在 close 之后成功"
这个窗口 (阻塞路径由 `onBeforeOfferForTest` 用例 `:392-434` 覆盖, 非阻塞 `write` 没有对应钩子)。

**最小修法**: `write()` 在 `offer` 成功后再查一次 `accepting`; 为 false 时 `queue.remove(pending)` 并返回 false
(控制包无等待者, 丢掉无副作用)。或者更上层: `writeSynAck` 在置位前复查 `conn.state != Closed`。

### 1.3 被写线程取走的阻塞写,在内核写永不返回时永远不结算 → **THEORETICAL (L2 的最高影响残留)**

`awaitSettled` (`TunWriter.kt:258-274`) 的退出只有两条: latch 被 countDown, 或 `queue.remove(pending)` 成功。
若条目已被写线程 `poll` 走并卡在 `out.write(...)` (`writeOne`, `:384-393`):
- `close()` 的 `failRemaining()` 只能排空**队列里**的条目, 够不到写线程手里的那条;
- `closeAttachedStream()` 关流是**尽力而为**: 内核里已阻塞的 `write(2)` 通常不会因另一线程 `close(fd)`
  而返回 (阻塞的写持有 file 引用, TUN 队列又因 packetLoop 已停而不再被读);
- 于是等待线程 (线程名 `ssh-io`, 回程中继) 每 30s 醒来一次: `accepting=false`, `writer.isAlive=true`,
  `remove` 失败 → 无限循环 (`:262-273`)。

后果与 L2 的目标正相反: 写线程与等待者**两条**线程都可能永久滞留, 每次重连累积, 最终
`SshIoDispatcher` 176 上限耗尽 → 新连接全被 `0x05` 拒。KDoc `:256` 的 "必定 countDown" 只对
"writeOne 一定返回" 成立。现有测试 (`TunWriterTest.kt:299-363`) 的 stuck 场景里, 卡住的是**控制包**,
`writeBlocking` 的条目仍在队列里 → 由 `failRemaining` 释放; **"被取走的阻塞条目 + 卡死写"没有用例**。

**最小修法**: close 之后给 `awaitSettled` 一个总期限 (如 `2 * settleTimeoutMs`), 到期按失败结算;
或在 `Pending` 上记录 "已被写线程取走" 并由 `close()` 负责最终结算 (写线程醒来后再核对一次)。

### 1.4 close 与队列中的 `writeBlocking` → **OK**

`enqueue` (`:221-242`) 在 `accepting` 变 false 时退出; 已在队列里的条目由 `failRemaining` countDown,
或由 `awaitSettled` 的 `queue.remove` 自结算 (`:261, :271`)。两条路径都是原子 `poll`/`remove`, 不会双结算。
`writeOne` 的 `finally` (`:403`) 保证被取走的条目一定 countDown (除非 1.3 的永不返回)。

### 1.5 被中断的 close 调用者跳过关流 → **THEORETICAL**

`joinTimedOut()` (`:319-327`) 在 `InterruptedException` 时恢复中断位并返回 **false** (注释说明是维持旧行为),
于是 `close()` 不会进入 `closeAttachedStream()`, 直接 `failRemaining()` + `stream = null`。卡在写上的
写线程仍持着流。生产上 `closeAllStreamsSafely` 随后会关 `outputStream`, 所以最终被解阻塞; 但若将来有人
单独调用 `closeTunWriter()` 而不关流 (例如新的重建路径先 close 再复用流), 就会留下永久卡死的写线程。
当前 `rebuildTunInterfaceInternal` (`VpnSessionLifecycle.kt:344-355`) 是先 close 流再赋新流, 安全。

### 1.6 其余尝试的交错 → **OK**

- 写线程写完一包、尚未 loop 到下一包时 close 关流: 写线程下一轮 `val out = stream` 读到 null →
  `onWriteFailed(null)` + `finally` 结算 (`:379-383, :402-404`); 已成功的那包只计成功一次。
- `failRemaining` 与 `queue.remove` 竞争同一 `Pending`: `ArrayBlockingQueue` 的 poll/remove 原子, 只有一方拿到;
  另一方等待 countDown。不会双 `onWriteFailed`。
- `writeBlockingTagged` 在 close 后: 标签相符 → `writeBlocking` 立刻返回 false (`:170`), 不计失败, 正确。

---

## 2. `SshIoDispatcher.onRejected` 抛出 (L3)

改动: 关键线程 (`isCriticalCallerThread`, `SshIoDispatcher.kt:349-352`) 在主池满时转交有界溢出;
溢出也满 → 计数 + 节流 WARNING + `throw SshIoDispatchRejectedException` (`:249-252`)。

### 2.1 启动路径 (`launch`): 异常不会逃出 helper → **OK**

用 `javap` 核过 1.10.1 的真实字节码 (§6):
`safeDispatch` 把 `dispatch` 抛出的任何 Throwable 包成 `DispatchException` 再抛;
`CancellableKt.startCoroutineCancellable` 捕获它并调 `dispatcherFailure(continuation, t)`, 后者
**先** `continuation.resumeWith(Result.failure(cause))` (**新协程以该异常完成, Job 必然结束**),
**再** `athrow` 把同一个 cause 抛回 `launch` 调用点。所以:
- helper 返回的 Job 在拒绝时确实已完成 (KDoc `:135` 的声明被字节码证实);
- `launchSshTask` 的 `job.start()` 捕获重抛并吞掉 (`:147-154`), `cleanupOnce` 保证收尾恰好一次;
- 裸 `scope.launch` 的调用点仍会同步收到 REE (测试 `SshIoDispatcherTest.kt:302-341` 钉住)。

### 2.2 REE 能否杀死 SOCKS eventLoop / packetLoop / TUN writer → **OK (已验证三条路径)**

- **SOCKS eventLoop** (`Socks5ProxyServer.kt:199-245`): 每次迭代有 `catch (e: Exception)`, REE 被吞并记
  "本地代理事件循环单次异常", 循环继续。裸 launch 的两个来源都在这个 try 内:
  `handleAccept → startTimeoutChecker` (`Socks5ProxyServer.kt:360-372`, 还有内层 try/catch 会直接 `close()`),
  `handleRead → processRequest → connectToTarget → scope.launch` (`Socks5TargetConnector.kt:87`,
  经 `Socks5Handshake.kt:144` 调到)。
- **packetLoop** (`VpnTunIo.kt:41-86`): 它自己不向 `SshIoDispatcher` 派发。SYN 协程跑在
  `TcpStateMachine.scope` (`Dispatchers.IO`), 它对 ssh 池的唯一派发是 `launchSshTask`
  (`TcpDownlink.kt:364`, `Socks5Relay.kt:94`), 已被 2.1 收束。即使 REE 从别处漏进 SYN 协程,
  `forwardSynToTunnel` 的通用 catch (`TcpHandshake.kt:146-159`) 也会收尾。
- **TUN writer**: 生产上 `TunWriter` 的回调 (`VpnTunIo.kt:383-405`) 只做计数和日志, 不向 ssh 池派发,
  所以 `onRejected` 不可能在 `tun-writer` 线程上被触发。 (若将来有回调派发协程, `writeOne` 的
  try/catch 能兜住写路径, 但 `failRemaining` 的 `onWriteFailed` (`TunWriter.kt:440`) 没有 try/catch。)

### 2.3 续体恢复路径不对称: 被拒的 resume 会把协程永久搁置 → **THEORETICAL (高影响)**

`DispatchedTaskKt.dispatch(task, mode)` 也走 `safeDispatch` (§6), 但**没有** `dispatcherFailure` 包装
(那只在 `startCoroutineCancellable` 里)。于是当一条**已挂起**的协程从关键线程被恢复、且派发被拒时:
- `DispatchException` 抛在**执行 resume 的那个线程** (例如 `DefaultDispatcher-worker-N`, 或某个 `ssh-io` 线程里嵌套恢复兄弟协程时);
- 被恢复的协程既没跑, 也没被取消 (它的 continuation 状态已被消费, 不会再被恢复);
- 若最近的 `DispatchedTask.run` 帧接住 `DispatchException`, 它把 cause 交给 `handleCoroutineException`
  (**恢复者的** context, 不是被恢复者的) 后返回; 被恢复的协程就静静挂着, 直到它的 Job 被取消。

具体危害: 若被搁置的是回程中继读协程 (`Socks5Relay.kt:87-160`), 它的 SSH 通道仍打开但没人读 →
1MB 输入管道灌满 → 整条 SSH 会话冻结 (AGENTS 里 P1 的形态), 直到连接/会话超时。
触发前提很苛刻: 主池 176 + 溢出 (2+64) 全满, 且恢复发生在关键线程上。现有测试只覆盖 launch 路径,
没有 resume 路径的用例。

**最小修法**: 在 `sshScope`/`launchSshTask` 层面无法截获 resume。可做的是可观测化 + 兜底:
`onRejected` 在丢弃前对 `r` 做 `(r as? DispatchedTask<*>)` 取消其 Job (需要 internal 访问, 不现实);
或给连接级 scope 加"协程丢失看门狗" (在 `close()` 的超时检查里比对活跃子协程数)。
现实的最小动作: 在 KDoc/AGENTS 明确"resume 路径仍是静默搁置", 并保证 `sshScope` 的 `close()`
一定会被超时/断开路径触发 (现状成立)。

### 2.4 `Socks5Connection.close()` 对级联拒绝不是异常安全的 → **THEORETICAL**

`close()` (`Socks5Connection.kt:354-418`) 在 `:378` 直接 `scope.cancel()`。取消每个挂起子协程会向
`SshIoDispatcher` 恢复派发; 池与溢出仍满时 `onRejected` 再次抛出。这条 REE 会从 `cancel()` 冒出来:
- 外层 `cleanupOnce` (`SshIoDispatcher.kt:175-190`) 会吞掉并记 "SSH IO 拒绝后收尾失败" WARNING;
- **但 `close()` 已经半途而废**: `:380-417` 的 channel 关闭、`selectionKey` 取消、`targetTunnel.disconnect()`、
  EOF 回调、`onClosed(...)` 全部跳过 → 连接表条目与连接预算 permit 泄漏, 直到进程结束。

触发同样需要饱和 + 有挂起子协程。**最小修法**: `runCatching { scope.cancel() }` (或 try/finally 把 380-417 包起来),
一行, 不改语义。

### 2.5 关闭后的派发静默丢弃 → **OK (契约如此)**

`onRejected` 的 `pool.isShutdown` 早退 (`:230, :238`) 与旧实现逐字一致; 生产从不关闭主池 (只有测试经
`ExecutorCoroutineDispatcher.close()`, `SshIoDispatcherTest.kt:233` 等)。关闭后 `launch` 不会被
`dispatcherFailure` 收尾 (因为没抛), Job 会永远停在未启动态; 但那只发生在关停之后, 没有生产调用点。

---

## 3. `TcpStateMachine.reset()` 取消子协程 vs 正在处理新包的 packetLoop (L1)

改动: `reset()` (`TcpStateMachine.kt:590-598`) 在清表后 `scope.coroutineContext[Job]?.children?.forEach { it.cancel() }`,
不取消 `SupervisorJob` 本身。

前提 (生产顺序, 已确认): `disconnect()` 先 `isRunning = false` + `packetLoopJob?.cancel()` (`VpnController.kt:415, 426-427`),
**不 join**; 然后 `runSessionTeardown()` → `resetTcpState` (`VpnSessionLifecycle.kt:387`)。
`packetLoop` 的循环条件只在每轮开头检查 (`VpnTunIo.kt:43`), 已经在 `drainPackets` 里的一批包会全部处理完
(`:138-148`), 期间 `processTcpPacket` 照常建连接、`scope.launch`。`vpnInterface` 也还没置 null
(`VpnController.kt:436`, 清理之后), 所以包不会被早丢。

### 3.1 在 cancel 之后 launch 的子协程活到下一次 reset → **CONFIRMED BUG (影响有界)**

交错 (线程 `DefaultDispatcher-worker-N` = packetLoop, 线程 `main`/断开协程 = teardown):
1. T1: `createTcpConnection` (`TcpStateMachine.kt:248`) 把 conn 插进 map;
2. T2: `reset()` 的快照 `entries.toList()` **不含**它 → 不 close; `tcpConnections.clear()` 把它清掉;
3. T2: `children.forEach { cancel() }` 遍历完毕;
4. T1: `TcpHandshake.kt:75` `scope.launch { forwardSynToTunnel(conn) }` → SupervisorJob 仍活跃, 启动成功;
5. 该子协程不会被本次 reset 取消, 也不会被下一次 reset 之外的东西取消 (它自己会收尾)。

后果: 这条连接在**下一个会话**里继续跑握手/中继 (最多 300s 或直到隧道被停), 写 TUN 时经
`tunWriterProvider()` 拿到的是**新会话**的写出口; 它的 SYN-ACK/关闭包会投给新会话的客户端。
多数情况下客户端回 RST / 同五元组新 SYN 走 `browserSeq` 不符分支 (`TcpStateMachine.kt:257-267`) 自愈,
所以后果是"一个逃逸协程 + 最多一条连接的生命周期", 不是永久损坏。测试
(`TcpSessionScopeTest.kt:55-93`) 只覆盖"已 park 的子协程被取消", 不覆盖"cancel 之后才 launch"。

**最小修法**: 在 `reset()` 里把 `cancel` 与"禁止新子协程"做成一个状态 —— 例如给 scope 换一个
会话 Job (每次 reset 换新 SupervisorJob, 旧 Job cancel): `scope` 是 `val`, 但可以持有
`@Volatile var sessionJob`, 用 `CoroutineScope(Dispatchers.IO + sessionJob)` 派生; 或者 reset 之后
在 packetLoop 入口复查 `isRunning`/代际再决定是否 `forwardSynToTunnel`。最便宜的一步是在
`forwardSynToTunnel` 的 launch 前后各查一次 `conn.state == Closed` 与 `isRunning`, 并把 reset 移到
`isRunning=false` **之前**的同一线程 (即先 reset 再放行 packet 处理) —— 但那要动 disconnect 顺序。

### 3.2 SYN 路径在 `Closed` 之后覆写 `state = SynSent` → **CONFIRMED BUG (影响有界)**

`TcpStateMachine.kt:252-253` (以及重建分支 `:266`) 在 `createTcpConnection` 之后**不持 conn 锁**写
`conn.state = SynSent`。`closeTcpConnection` (`:407-410`) 在 `synchronized(conn)` 里置 `Closed`。
交错: T2 reset 已把该 conn 关闭 → T1 再把 state 写回 `SynSent` → "Closed 是终态"的不变量被打破。
之后 `markEstablished` (`:543-575`) 会把它当活连接: 置 Established、acquire 假 IP/分类配额、登记通道。
因为该 conn 已不在 map 里, 后续关闭只靠它自己的 relay 收尾, 计数配对尚能平衡, 但这是 3.1 的"复活"版本,
且解释了为什么 `markEstablished` 的 Closed 复查不是最后一道防线。

**最小修法**: 字段写入放进 `synchronized(conn)`, 并在锁内复查 `state != Closed` (Closed 则直接 return,
不 launch)。

### 3.3 `fakeIpActiveConns.clear()` 与并发 acquire/release → **THEORETICAL (既有, 非本波引入)**

`reset()` `:595` 在 close 循环之后直接 `clear()`。若 3.1 的逃逸连接在 close 循环之后、clear 之前
`acquireFakeIp` (`TcpFakeIpLease.kt:24`) 记了 +1, clear 抹掉它; 该连接稍后 release 时
`compute` (`:39`) 会把**另一个**在用连接的计数减成 0 → `remove(ip, 0)` 成功 → 假 IP 映射被释放,
那个仍在用的连接 CONNECT 时拿到 `0x03` ("下载卡在连接中"的经典形态)。L1 的取消缩小了窗口但没有关闭它。
**最小修法**: 去掉 `clear()` (close 循环已经逐条 `releaseUnusedFakeIps`, 清表反而制造不配对), 或改成
断言为空。

### 3.4 `CancellationException` 重抛跳过 `closeTcpConnection` → **THEORETICAL**

`TcpHandshake.kt:142-145` 与 `:216-218` 的重抛本身是**正确**的 (取消不是转发失败, 不该记 ERROR/累加错误)。
但它依赖注释 "reset 已经关过全部连接" (`:144`), 而 3.1 证明这句话在竞态下不成立: 对于"插在快照之后"
的连接, 取消之后既没有 reset 的 close, 也没有本 catch 的 close → map 条目不删、不发 RST, 只等下一次
reset / 300s 陈旧清理 / 同元组 SYN。旧实现 (通用 catch) 反而会 close 它 (代价是假 ERROR)。
**最小修法**: CE 分支里先 `closeTcpConnection(connKey, conn, notifyBrowser = false)` (幂等, 对已被 reset
关闭的连接是 no-op) 再 `throw e`。

### 3.5 是否留下"半关闭"连接 → **OK (通道层面)**

`markEstablished` 是唯一建立入口, 它在同一临界区复查 Closed 并就地关掉刚建的通道 (`:543-575`,
`TcpEstablishedGuardTest` 两条确定性用例钉住)。握手本地通道由 `forwardThroughLocalSocks` 的 finally
按归属关闭 (`TcpHandshake.kt:500-506`, `TcpSessionScopeTest.kt:178-245` 钉住)。
"半关闭"只剩 3.1/3.2 那种"复活但最终会自关"的形态。

---

## 4. `DomainStatsStore` 的 `sessionEpoch` (L8 + 流 7)

### 4.1 `clear()` 的 epoch 推进 vs sweep 的提交段 → **OK**

`clear()` 在 `synchronized(gate)` 内推进 epoch (`DomainStatsStore.kt:312-322`), sweep 的提交段在同一把
`gate` 内复查 (`:473-482`)。两者线性化: 要么 sweep 先提交 (随后 clear 归零), 要么 clear 先发生 (sweep 整轮作废)。
`DomainStatsStoreEpochSourceGuardTest` 从源码结构上钉住这条 (含 `map.remove` 只能在提交区)。

### 4.2 `recordClose` 在 gate 外置 `trimPending` → **OK: 不会丢新 epoch 的淘汰**

`recordClose` 的 `trimPending = true` (`:219`) 与 `clear()` 尾部的 `trimPending = false` (`:326`) 确实可以交错,
使新会话的提示标志丢失。但 `trimPending` 现在只是**提示**, 不是唯一触发:
- `clear()` 把 `nextTrimAllowedAtMs` 归零 (`:317`), 下一次 `maybeTrim` 必然过门 (除非 hardOverflow 先绕过);
- sweep 自己按 `trimPending || map.size > maxDomains` 选受害条目 (`:466`), 完成回调又按
  `trimRequested || trimPending || map.size > maxDomains` 决定补排 (`:412-418`)。

所以丢的只是"提醒", 不是"这一轮淘汰"。该竞态是本波之前就存在的, 行为未变。

### 4.3 `clear()` 尾部对计数器的复位与新一代 sweep/uid 回调竞争 → **THEORETICAL (只影响诊断)**

`clear()` 在 `gate` 之外、`map.clear()` 之后才 `trimmedTotalCount.set(0)` / `appUidOverflowCount.set(0)`
(`:324-325`)。一个在 clear 之后才排上的新 sweep 或 uid 回调若在两者之间提交, 它的累加会被清零
(快照 "淘汰 K" 少报)。没有任何决策读这两个值, 单测 `clear resets size and trimmed total` 是顺序场景。
**最小修法**: 把两个 `set(0)` 挪进 clear 的 `gate` 块 (与 epoch 同一临界区)。

### 4.4 旧 sweep 的完成回调不能碰新会话状态 → **OK**

`:399-419` 的代际守卫在 `gate` 内, 并复位 `trimInFlight`/门控/补排。测试
`an old completion does not clear the in-flight marker of a newer sweep` (`DomainStatsStoreTest.kt:539-554`) 钉住。

### 4.5 附注: `clear()` 与上一会话残留的 `recordClose`

`domainStats.clear()` 在连接开始时调用 (`VpnSessionLifecycle.kt:104`), 而上一会话被取消的子协程可能仍在
`closeTcpConnection` 里 `recordClose` (3.1 的同类竞态)。后果是旧会话的一条统计落进新表, 或新表刚 clear 又被写。
只影响展示数据, 不影响隧道。既有问题, 本波未恶化。

---

## 5. `HostKeyTrustCoordinator` 的 `Pending.cancelled` 竞态 (L4)

### 5.1 `cancelAll` 与"UI 答案已就绪但尚未送达" → **OK (确定性地取消胜出)**

`cancelAll` (`HostKeyTrustCoordinator.kt:201-209`) 在 `lock` 内用 `finishLocked` 完成 `result = Cancelled`;
`request` 的 `deliver` (`:173-175, :269-274`) 也要拿同一把锁并 `complete`。若答案先就绪、`deliver` 后到,
`complete` 返回 false, 结果保持 Cancelled。答案不会复活已取消的组。测试
`cancelAll wins over a late approval from the in-flight prompt` 与
`cancel during the answer race keeps the first completion` (`HostKeyTrustCoordinatorTest.kt:166-198, 242-287`) 两种交错都钉了。

### 5.2 双重完成 → **OK**

`CompletableDeferred.complete` 是一次性的, 第二次返回 false 不抛; `finishLocked` 的 identity remove
(`:265`) 不会误删同键重建的新组。`cancelled.complete(Unit)` 由 `cancelAll` 可能在锁外重复调用, 同样安全。

### 5.3 select 偏置 → **OK (符合设计)**

`select` 里 `group.cancelled.onAwait` 在 `uiAnswer.onAwait` **之前** (`:232-235`), 同时就绪时取取消;
不同时就绪则先到者胜。KDoc 写明, 测试覆盖了两侧。

### 5.4 冲突路径完成 `result` 却不完成 `cancelled` → **THEORETICAL**

`:164-170` 的冲突分支 `finishLocked(existing, Rejected(CONFLICT))` 把组从 `pending` 摘掉并完成结果, 但
**不**完成 `existing.cancelled`。于是 leader 的在途 `prompt` 仍在 `select` 上等 UI 答案或 120s 超时;
之后的 `cancelAll()` 也够不到它 (组已不在 `pending`), 弹窗会一直留着直到用户作答或超时, 而答案注定被丢弃。
生产上 `HostKeyTrustGate.cancelAll` 会额外完成闸门答案 (`HostKeyTrustGate.kt:153-155`) 把它叫醒, 所以主要影响
直接使用协调器的路径/测试。**最小修法**: 冲突分支在锁外 `existing.cancelled.complete(Unit)`。

### 5.5 `prompt` 的 `uiAnswer` 不合作时超时并非硬上界 → **THEORETICAL (既有)**

`withTimeoutOrNull` 到期会取消 `coroutineScope`, 但 `coroutineScope` 要等 `uiAnswer` 真正结束才返回;
不合作的 UI (阻塞调用/不可取消挂起) 会把 KEX 线程占过 120s。KDoc 已承认"无法强制打断"。
本波没有改变这一点。

### 5.6 `finishLocked` 在锁内完成 `result` → **THEORETICAL (低)**

完成 deferred 可能内联恢复等待者 (`Unconfined`), 把它的收尾代码带进协调器锁。当前等待者是
`runBlocking` 的事件循环 (`KnownHostsHostKeyRepository.kt:261`), 不会内联, 所以只是潜在风险;
`cancelAll` 特意把 `cancelled.complete` 放到锁外 (`:198-199` 注释), 说明作者知道这个风险, 但 `result` 没同样处理。
**最小修法**: 把完成动作收集到列表, 出锁后再 complete。

---

## 6. 字节码核对 (kotlinx-coroutines-core-jvm 1.10.1)

用 `javap -p -c` 直接读 jar, 结论:
1. `kotlinx.coroutines.internal.DispatchedContinuationKt.safeDispatch`: `dispatch` 抛任何 Throwable → 包成
   `DispatchException` 再抛。
2. `kotlinx.coroutines.intrinsics.CancellableKt.startCoroutineCancellable`: 捕获 → `dispatcherFailure`。
3. `dispatcherFailure`: 解包 `DispatchException.cause` → `continuation.resumeWith(Result.failure(cause))`
   → `athrow`。**这就是"Job 已完成 + 调用点仍收到重抛"的机制**。
4. `DispatchedTask.run` 的异常表含 `catch DispatchException` → `handleCoroutineException(context, cause)` 后返回
   (不再向外抛); 另一个 `catch Throwable` → `handleFatalException`。
5. `DispatchedTaskKt.dispatch` (resume 路径) 同样走 `safeDispatch`, 但**没有** `dispatcherFailure` 包装
   (见 2.3)。

## 7. 按类别汇总 + Top 3

**CONFIRMED BUG (2)**: 3.1 (reset 之后 launch 的子协程逃逸), 3.2 (SynSent 覆写 Closed)。
**THEORETICAL (11)**: 1.2, 1.3, 1.5, 2.3, 2.4, 3.3, 3.4, 4.3, 5.4, 5.5, 5.6。
**OK (12)**: 1.1, 1.4, 2.1, 2.2, 2.5, 3.5, 4.1, 4.2, 4.4, 5.1, 5.2, 5.3。

**Top 3 风险**
1. **3.1 + 3.4 (L1)**: `reset()` 的取消与连接创建/启动不是原子的一刀; 逃逸的子协程连同连接活进下一会话,
   而 CE 重抛又不再负责关闭。触发是正常断开时的一个在途包, 不需要罕见硬件。
2. **1.3 (L2)**: `awaitSettled` 在 close 之后没有总期限; 写线程卡在内核写时, 等待者无限循环 →
   每次重连可能沉积两条线程, 最终打满 176 上限 (L2 想解决的正是这个)。
3. **2.3 (L3)**: 拒绝只对 `launch` 路径做到"让协程失败"; resume 路径仍会静默搁置协程,
   可能冻住一条 SSH 会话 (1MB 管道)。前置条件 (主池+溢出全满) 苛刻, 但没有测试也没有兜底。

**已被现有测试覆盖**: 1.1/1.4 (部分: `TunWriterTest` close/onBeforeOffer 用例), 2.1/2.5
(`SshIoDispatcherTest`), 3.5 (`TcpEstablishedGuardTest`), 4.1/4.2/4.4 (`DomainStatsStoreTest`
代际用例 + `DomainStatsStoreEpochSourceGuardTest`), 5.1/5.2/5.3 (`HostKeyTrustCoordinatorTest`)。
**完全没有用例**: 1.2, 1.3, 2.3, 2.4, 3.1, 3.2, 3.3, 3.4, 4.3, 5.4, 5.5, 5.6。

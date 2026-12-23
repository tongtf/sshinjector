# 性能剖析执行计划 (2026-12-23)

> 状态: **计划, 未执行**。构建机没有 adb, 本文所有 adb/perfetto/simpleperf 命令只作文档, 不在此处运行。
> 目的: 对"已确认存在、但竞争/频率/分布未测"的性能风险给出可复现的场景、指标、阈值与判读规则, 让下一次拿到真机时能直接开跑并按同一口径比较两个构建。
> 输入: `2026-12-23-security-performance-wave-plan.md` §0、`2026-12-22-handoff.md`、`AGENTS.md` 观测/诊断 + 两个指标口径、
> `DataPlaneSnapshot.kt`、`SshIoDispatcher.kt`、`TunWriter.kt`、`TcpDiagnostics.kt`、`2026-10-18-device-verification-checklist.md`。
> 本文不改源码/测试/脚本/CI; 真机验收清单仍是数据面行为的**最终权威**, 本文只补充"怎么测性能"。

## 0. 观测面盘点 (先读已有证据, 再决定开 profiler)

| 观测面 | 来源 | 能回答 | 不能回答 |
|---|---|---|---|
| `数据面快照` (60s + 断开前强制一条) | `DataPlaneSnapshot.render()` | 会话累计量、速率、资源 gauge、故障归因 | 分布 (p50/p95)、线程级 CPU、锁竞争栈 |
| `锁等待 上行写/回程写/回程排队/TUN 批量写` (总/峰) | 流 9 `LockWaits` | 哪把连接锁在等、最坏一次多久、批量峰值 | 等待发生在哪一行、被谁持有 |
| `TUN 写队列 N` | `TunWriter.depth()` | 写线程是否跟不上、背压是否持续 | 队列里是什么、写线程卡在 write 还是调度 |
| `SSH IO 线程 a/b (上限 176) · 饱和回执 N 次` | `SshIoDispatcher.diagnostics()` | 176 上限是否成为瓶颈、CallerRuns 是否发生 | 是哪些任务回执、会话还是目标慢 |
| `SSH 会话 x/3 (健康/可疑/在途通道)` | `JschSshClient.poolDiagnostics()` | 池健康、在途通道是否泄漏 | 每条通道的打开耗时分布 |
| `内存 PSS N/目标` · `域名统计 N/max(淘汰 K)` · `假 IP 映射 n/max` | 资源节 | 上限是否被打满、看门狗是否逼近 | 谁在持有内存 |
| `故障归因` | `AppMetrics` | 失败类别与次数 (节流后) | 每次失败的耗时与栈 |

**判读总则**: 快照计数区分"本会话"与"进程累计" (真机清单 §2 注); 锁等待低于 1µs 的未竞争获取**不累计** (`MIN_CONTENDED_WAIT_NS`), 所以"显示 0"= 没有可观测竞争, 不是"没有获取锁"。一次运行永远不是证据, 至少 3 次。

## 1. 场景矩阵

每个场景给 **做 / 采 / 判据**。默认资源档位 DAY (96 连接 / 400MB), 除非另注; 每次 run 前 "断开 → 重连" 开新会话, 关掉无关应用, 屏幕常亮, 记录起始电量与温度。

### S-P0 · 冷连接 (cold connect)
- **做**: 强杀进程 → 冷启动 → 连接 → 90s 静默 → 断开; 重复 3 次。
- **采**: Perfetto 覆盖"点连接 → 静默 60s"; 快照两条; `dumpsys meminfo` 连接前后各一次;
  `/proc/<pid>/status` 的 `Threads`; logcat GC 行。
- **判据**: 首个 `隧道通道就绪 … 建连耗时` p95 < 1500ms; 静默期 `TCP 连接 0`; `SSH 会话 3/3`;
  `饱和回执 0`; `TUN 写队列 0`; `地址惰性失效 0`; PSS 稳定 (3 次运行之间 ±10%)。

### S-P1 · 批量下载 (单流 + 6–10 并发)
- **做**: 同一 5GHz WiFi、同一服务器。先在**未连 VPN** 时 `iperf3 -c <对端> -t 30` 记基线;
  再连 VPN: ① 单流 100MB 上传 + 下载; ② 6–10 个并发下载 (Play/网页多文件)。
- **采**: Perfetto 60s; simpleperf 60s; 快照 (下载中至少 2 条 + 断开前); 锁等待节; `TUN 写队列` 峰值。
- **判据**: 单流 ≥ 70% 基线 (清单 S45 的口径), 并发总吞吐 ≥ 60%; `回程缓存溢出` 0;
  `回程闸门阻塞` 不出现分钟级暴涨; `上行背压丢段` 允许少量并伴随客户端重传恢复。
- **判据 (锁)**: `TUN 批量写` 峰值 < 100ms; `回程写`/`上行写` 峰值 < 50ms (见 §3)。
- **不能测**: TUN 驱动本身的写带宽 (需要第二节的 `TUN 批量写` 与队列联合判读, 或待真机 perfetto 的 block 事件)。

### S-P2 · Play 式大量短连接
- **做**: Play 商店安装一个 20MB+ 应用 (或开图墙/新闻列表), 直到完成; 再重试一次失败的页面。
- **采**: Perfetto 仅抓 `am`/`dalvik`/`sched`; 快照; `SOCKS 建连偏慢` 行; `TCP 连接结束 … 存活 Nms` 全部行;
  `通道打开失败` 行 (按 N/M、末次耗时分类)。
- **判据**: 建连 p95 < 1500ms; `SOCKS 建连偏慢` 占比 < 30%; 秒拒分支保持 INFO; `在途通道` 结束后回 0;
  `假 IP 映射` 回落到小数; 事件环 (perfetto 上处理 SOCKS 的线程) 单核占用 < 50%。
- **不能测**: 服务端 sshd `MaxStartups` 造成的排队 (只能在服务器侧 `ss`/日志看)。

### S-P3 · 长连接流媒体
- **做**: 1080p 视频 3 分钟, 中途暂停/继续各一次。
- **采**: 快照两条; 锁等待; TUN 队列; GC; PSS。
- **判据**: `零回程 0`; `隧道无回程` 不反复; `回程缓存溢出` 0; PSS 不单调爬升 (与暂停前比较)。

### S-P4 · 网络切换
- **做**: 连接中 WiFi ↔ 移动数据各切 2 次 (`adb shell svc wifi disable/enable` 或系统开关),
  每次等状态恢复; 再做一次"只新增不丢失" (打开 WiFi, 蜂窝仍在)。
- **采**: `adb logcat` 全量 (含 `网络回调诊断`/`网络事件判定`/`网络切换` 三条 INFO); 快照;
  切换前后 `SSH 会话` 分母与 `SSH IO 线程`。
- **判据**: 每次切换只重连一次; 重连后 `SSH 会话 3/3`; `SSH IO 线程` 回落; `在途通道` 不泄漏;
  20s 窗口内不出现假的 `连接异常 · 服务器连接` / `SSH 通道打开失败`。
- **不能测**: 运营商侧 RTT 变化; 需在 meta 里记录切换前后 RTT。

### S-P5 · 内存压力
- **做**: 连接 + 浏览一段时间后 `adb shell am send-trim-memory cn.srv0.sshinjector RUNNING_CRITICAL`
  (或打开一个大内存应用制造压力), 再继续浏览。
- **采**: 事件前后快照; `dumpsys meminfo`; heap dump (debug 构建); logcat 里的 `内存逼近档位上限`。
- **判据**: 看门狗只裁缓存, 不出现连续触发; 裁剪后 DNS 映射不见 0x03 风暴; PSS 回落或稳定;
  `假 IP 映射` 不被整表清空。
- **不能测**: 系统低内存杀手 (LMK) 的真实行为; 只能看应用自身是否被 trim 后恢复。

### S-P6 · 176 线程饱和
- **做**: BULK 档 (144 连接上限) + 6–10 并发大文件 + 同时翻页, 持续 3–5 分钟。
- **采**: 快照 (重点是 `SSH IO 线程`, `饱和回执`, `在途通道`, `锁等待`, `TUN 写队列` 的峰值);
  Perfetto; `/proc/<pid>/task/*/comm` 线程名直方图。
- **判据**: `SSH IO 线程` < 132 (75% 上限) 为 PASS; 达到 176 且 `饱和回执` 上升 = FAIL, 非 0 但稳定 = WARN; 线程名里 `ssh-io` 数量必须与快照分子一致 (对账)。
- **不能测**: 服务端单会话 `MaxSessions` 是否先成为瓶颈 (需要服务器侧 `sshd -T`)。

## 2. 工具矩阵 (命令只作文档)

### 2.1 统一纪律
- **release 构建测性能数字, debug 构建测分配/堆栈**: debug 是 debuggable ART + 无 R8, 延迟与吞吐没有可比性。
- 每次 run 固定: 同一设备、同一服务器、同一文件 (记录 SHA-256)、同一档位、屏幕常亮、充电中或>70% 电量、记录 `thermalservice` 前后温度。出现降频 (大核频率下降 / 温度 > 45°C) 该 run 作废。
- 应用包名: release `cn.srv0.sshinjector`, debug `cn.srv0.sshinjector.debug`。

### 2.2 Perfetto / systrace
```bash
# 设备侧 one-liner (60s, 常用类别)
adb shell perfetto -o /data/misc/perfetto-traces/sshinjector-S1.perfetto-trace -t 60s \
  sched freq idle am wm gfx view binder_driver hal dalvik res memory
adb pull /data/misc/perfetto-traces/sshinjector-S1.perfetto-trace

# 需要 ring buffer / 更长时长时用 txt config (64MB 环形, 只抓本应用)
cat > /tmp/perfetto.cfg <<'EOF'
buffers: { size_kb: 65536 fill_policy: RING_BUFFER }
data_sources: { config {
  name: "linux.ftrace"
  ftrace_config {
    ftrace_events: "sched/sched_switch"
    ftrace_events: "power/cpu_frequency"
    atrace_categories: "am"
    atrace_categories: "dalvik"
    atrace_apps: "cn.srv0.sshinjector"
  }
} }
data_sources: { config { name: "linux.process_stats" } }
duration_ms: 120000
EOF
adb push /tmp/perfetto.cfg /data/local/tmp/perfetto.cfg
adb shell perfetto --txt -c /data/local/tmp/perfetto.cfg \
  -o /data/misc/perfetto-traces/sshinjector-S2.perfetto-trace
```

在 https://ui.perfetto.dev 打开。看三样: ① 线程时间线 (哪些线程在跑、哪些在等); ② `ssh-io-*` 的数量与
running 时长; ③ 主线程/事件环线程的 CPU 占用率。宿主机装了 perfetto tools 时可用
`record_android_trace -o run.perfetto-trace -t 60s -b 64mb sched freq am wm dalvik memory`。

### 2.3 simpleperf (采样热点)
```bash
PID=$(adb shell pidof cn.srv0.sshinjector)
adb shell simpleperf record -p "$PID" -g --duration 60 -o /data/local/tmp/perf-S2.data
adb pull /data/local/tmp/perf-S2.data
simpleperf report -i perf-S2.data --sort dso,symbol --children
```

- Java/Kotlin 帧需要 debuggable 构建且设备 simpleperf 支持 ART 展开 (先试 `--app cn.srv0.sshinjector`); 拿不到 Java 栈时只解读 native 栈 (JSch/加密/BouncyCastle 是主要 native 成本来源), 不臆造归属; R8 后的 release 栈需要 `--symfs` 指向未裁剪的 mapping (`app/build/outputs/mapping/release/`)。

### 2.4 dumpsys / proc
```bash
PID=$(adb shell pidof cn.srv0.sshinjector)
adb shell dumpsys meminfo cn.srv0.sshinjector          # PSS / Java heap / native heap
adb shell cat /proc/$PID/status | grep -E 'VmRSS|Threads'
adb shell cat /proc/$PID/task/*/comm | sort | uniq -c | sort -rn   # 线程名直方图
adb shell top -H -b -n 1 -p $PID                        # 逐线程 CPU
adb shell dumpsys thermalservice | head -40             # 温度/降频
```

### 2.5 GC / heap
```bash
adb logcat -v threadtime --pid=$PID > logcat-$RUN.txt
grep -E 'GC (freed|paused)|Background concurrent' logcat-$RUN.txt   # ART GC 停顿
adb shell am dumpheap cn.srv0.sshinjector /data/local/tmp/heap-$RUN.hprof   # 仅 debuggable
adb pull /data/local/tmp/heap-$RUN.hprof && hprof-conv heap-$RUN.hprof heap-$RUN-conv.hprof
heap_profile -n cn.srv0.sshinjector   # 分配归因 (Perfetto heap profiler, 需 tools)
```

### 2.6 从导出日志提取快照字段
```bash
grep '数据面快照' sshinjector-log.txt > snapshots-$RUN.txt
grep '数据面快照' sshinjector-log.txt | awk -F' · ' \
  '{for(i=1;i<=NF;i++) if ($i ~ /^(锁等待|TUN 写队列|SSH IO 线程|SSH 会话|假 IP 映射|域名统计|内存 PSS)/) print $i}' \
  > gauges-$RUN.txt
grep '隧道通道就绪' sshinjector-log.txt | sed -E 's/.*建连耗时 ([0-9]+)ms.*/\1/' \
  | sort -n | awk '{a[NR]=$1} END{print "p50="a[int(NR*0.5)], "p95="a[int(NR*0.95)], "n="NR}'
```

## 3. 指标与阈值

| 指标 | 来源 | PASS | WARN | FAIL |
|---|---|---|---|---|
| 冷连接建连 p50/p95 | `建连耗时 Nms` | p95 < 1500ms | 1500–3000ms | > 3000ms 或慢握手占比 > 30% |
| 单流下行吞吐 | iperf3 / 大文件 | ≥ 70% 未连 VPN 基线 | 40–70% | < 40% |
| 6–10 并发总吞吐 | 同上 | ≥ 60% 基线 | 35–60% | < 35% |
| `TUN 写队列` | 快照资源节 | 常态 ≤ 2, 峰值 < 64 | 持续 64–255 | 顶 256 / 出现 `TUN 写入失败` |
| `饱和回执` | 快照 SSH 段 | 0 | > 0 但稳定 | 负载期持续上涨 |
| `SSH IO 线程 a/b` | 同上 | a < 132 | 132–175 | 长期 = 176 |
| 锁等待 `回程写`/`上行写` 峰值 | 快照锁等待节 | < 50ms | 50–500ms | > 1s |
| 锁等待 `TUN 批量写` 峰值 | 同上 | < 100ms | 100ms–1s | > 2s 或命中 10s 入队超时 |
| `回程排队峰值` | 同上 | < 25% 档位上限 | 25–75% | > 90% 或 `回程缓存溢出` > 0 |
| GC 总停顿 | logcat GC 行 | < 5% 墙钟 | 5–10% | > 10% 或单次 > 200ms |
| PSS | 快照 / meminfo | < 80% 档位目标 | 80–92% | > 92% (看门狗阈值) |
| 线程总数 | `/proc/<pid>/status` | < 100 | 100–200 | > 250 且不回落 |
| 事件环单核占用 | Perfetto | < 50% | 50–80% | > 80% 持续 |
| `地址惰性失效` | 快照 | 0 | — | > 0 |
| `零回程` | 快照 | 0 | 单次偶发 | 增长或伴随 `隧道无回程` |

**两个构建如何比较**: 同一设备、同一服务器、同一文件、同一档位; 交错跑 A/B/A/B 各 3 次以抵消温漂;
只比 p50/p95 与"每分钟字节", 不比单次最大值; 差异 < 10% 视为噪声, ≥ 10% 才记为回归/改进;
一次只改一个变量, 并在 meta 里写清两个构建的 SHA。

## 4. 证据格式

不在仓库里放大文件 (根 `evidence/` 已在重构中删除)。`<EVIDENCE_ROOT>` 取
`/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/perf` 或任意外部目录:

```
<EVIDENCE_ROOT>/<yyyyMMdd>-<sha7>-<device>-<scenario>/run-<n>/
  meta.txt
  sshinjector-log.txt        # 应用内导出日志 (原始)
  snapshots.txt / gauges.txt / connect-ms.txt   # 快照、关键 gauge、建连耗时序列 (算 p50/p95)
  trace.perfetto-trace       # 或 .data / .hprof
  logcat.txt
```

`meta.txt` 模板 (缺一项该 run 不可用于比较):

```
run: S-P1/run-1   date: 2026-12-23 14:02
build: versionName 1.2.7 versionCode 47 · sha 57701cf · dirty: no
apk: sshinjector-1.2.7-arm64-v8a-release.apk sha256: <hash>
device: <model> · Android 13 (<build>) · <ROM> · arm64-v8a
profile: DAY (96 conns / 400MB)   server: <host> · exit <country> · RTT <ms>
network: WiFi 5GHz <ssid>   baseline (no VPN): up <Mbps> / down <Mbps>
scenario: <S-Px + 具体操作/文件 sha256>   duration: <min>
battery: <start%→end%>   thermal: <start> → <end>   notes: <已知异常>
```

**判读清单** (按顺序):
1. 会话边界: 只读本次 connect 之后的快照; 上行/下行/包数是进程累计, 看两条之差。
2. 分母: `假 IP 映射`/`域名统计` 随档位 (LITE/DAY/BULK), 以日志实际打印值为准。
3. 方向: 上行 = 读 TUN; 下行 = 写 TUN (反过一次, 见 `AGENTS.md` 方向语义条)。
4. 环境: 温度、其他应用、移动网络 RTT 是否变化; 有降频就作废。
5. 先看 S-P0 基线, 再看本场景; 差异小就多跑, 不要用单次最大值下结论。
6. 每个 FAIL 先写"属于哪个决策树分支", 再决定是否需要改代码; 单次 FAIL 不触发修改。
7. `故障归因` 有行时先按失败归因回报, 不要先猜优化。

## 5. 决策树 (指标 → 候选 → 前置证据 → 不要做)

| 观测 | 候选动作 | 前置证据 | 没证据时不做 |
|---|---|---|---|
| packetLoop CPU 高 + heapprofd 显示分配集中在解析器 | `ParsedPacket` 复用已落地: 先验证稳态 0 分配, 再找下一个分配点 (DNS 组包 / UdpRelay / TcpPacketBuilder) | ThreadLocal `into` 路径生效, `地址惰性失效` 保持 0 | 在没有分配火焰图时再"优化"解析器 |
| `淘汰 K` 增长 + 每 30s CPU 尖峰 | 域名统计 trim 已在 `trimScope` 后台; 若仍有尖峰, 查 `synchronized(gate)` 与 sweep 期间 map 竞争 | 尖峰与 `maybeTrim` 时间对齐; `DomainStatsStoreTest` 虚拟时间用例 | 改 `recordClose` 热路径 |
| `SSH IO 线程` 顶 176 + `饱和回执` 上升 + `在途通道` ≈ 池承载 | 评估 SSH 会话池 3 → 4/5 | 服务器 `MaxSessions`/`MaxStartups` 有余量; PSS 有余量; 文件描述符未打满 | 只凭线程数加池或加 `MAX_THREADS` |
| `TUN 写队列` 持续高 + `TUN 批量写` 峰值同时高 | TUN 设备写慢: 减小批量段数或查客户端窗口/接收速度 | 队列与批量写耗时同向; `批量峰值` 接近 64 | 加第二个写者, 或把控制包改阻塞 |
| `回程写`/`上行写` 锁高 | `downlinkLock` 内不得做 TUN 写 (锁外); `uplinkWriteLock` 内只做非阻塞写, 看 `UplinkDrain` | 栈上显示锁内 write / 队列操作 | 扩大 `downlinkLock` 范围、换回旧队列 |
| `回程排队` 锁高 + `回程排队峰值` 接近档位上限 | 真实回程背压: 查客户端窗口与档位 `pendingReturnBytes` | `回程窗口耗尽` 同时出现 | 调大窗口缩放或回程上限 |
| 事件环单核 > 80% 且建连 p95 上升 | 事件环分片 (多 Selector / 每连接固定线程) | Perfetto 证明事件环饱和且其它线程空闲; 分片前先排除握手 CPU | 事件环占用低时做分片 |
| 通道打开 `末次耗时 ≈ 3000ms` + 在途通道高 | SSH 通道预算/会话池 | `试了 3/3` 且非秒拒 | 把秒拒分支当故障去改 |
| PSS 逼近档位目标 | 用 heap dump 找 retained top: DNS 表 / 域名统计条目 / 回程缓存 / 通道缓冲 | hprof 证据 + `内存逼近档位上限` 日志 | 先降档位数值来"达标" |
| GC 停顿高 | 先定位分配源 (heapprofd), 再谈减少分配 | GC 行与分配火焰图 | 调 heap 参数或 `largeHeap` |

## 6. 退出条件与"前三次剖析会话"

**退出条件**:
1. S-P0–S-P6 每个场景 ≥ 3 次有效 run (或写明"未跑 + 原因"), 每个 run 目录含 §4 的全部文件; 新增计数器若进入快照, 同一轮更新真机验收清单 (否则等于不存在)。
2. §3 指标表逐格填完; 每个 FAIL/WARN 都指向一个决策树分支, 并标注"需要更多证据 / 已足够"。
3. 不做任何代码修改, 除非同一分支在 ≥ 3 次 run 中一致出现且证据文件齐全。
4. 任何修复后复测: 同场景、同设备、同文件, 交错 A/B, 报告 p50/p95 与 TUN/锁等待峰值的前后差。

**前三次会话** (按信息量排序):
1. **S-P0 冷连接 + 90s 静默**: 先拿到基线 (建连 p50/p95、线程数、PSS、事件环空闲占用、SSH 池行为),
   后续所有场景都与它对照。
2. **S-P1 批量下载 (单流 + 6–10 并发)**: 直接检验 TUN 队列高水位、锁等待峰值、饱和回执与
   70% 基线口径的四条核心阈值, 也是 `TunWriter`/窗口闸门最需要的证据。
3. **S-P2 Play 式短连接**: 覆盖建连路径与单事件环, 给出 `建连耗时` 分布、慢握手占比、
   `在途通道` 回落与 176 线程高水位; 若第 2 次就出现饱和回执, 改跑 S-P6 复现。

S-P3–S-P6 在 1–3 出现对应症状 (内存攀升 / 切换异常 / 饱和回执) 时优先插入, 否则按周计划补跑。

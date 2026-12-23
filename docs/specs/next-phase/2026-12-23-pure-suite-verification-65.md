# 纯 JVM 套件验证 · 流 L43 (`IpPacketParserTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-65`。
> 被编译的是**工作区当前状态**的源码与测试文件 (HEAD = `391efd8`, 而 `IpPacketParser.kt` 与 `IpPacketParserTest.kt` 在工作树中均为 modified),
> 不是 `HEAD` 的副本, 也不是 `app/build` 里的旧产物。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`org.jetbrains.intellij.deps:trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.2` (编译器运行时依赖; 被测代码与测试本身都不引用协程)。

**Android stub: 一个都不需要**。被测源只 import `java.net.InetAddress`、`java.nio.ByteBuffer/ByteOrder`、`java.util.concurrent.atomic.AtomicLong`; 测试另用 `java.util.concurrent.CountDownLatch/TimeUnit` 与 `org.junit.*`。没有引用任何 Android 类型, 因此连 `android.jar` 也不在 classpath 上。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明 (`newParseTarget`/`ParsedPacket.reset`/`invalidate`) 的可见性。

步骤 (两段编译 + 三次运行):

1. **生产源编译** → `out/` (**2 个 class**, 退出码 0, 无 warning): `domain/vpn/IpPacketParser.kt` (`IpPacketParser` + `ParsedPacket`)。
2. **测试源编译** → `test-out/` (退出码 0, 无 warning): `domain/vpn/IpPacketParserTest.kt` (2 个 class, 含 companion)。
3. **运行**: `java -ea -cp <test-out:out:stdlib:junit:hamcrest> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.IpPacketParserTest`。

命令 (essence):

```bash
java -Xmx2g -cp <compiler jars + coroutines> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <stdlib> \
  -d out app/src/main/java/cn/srv0/sshinjector/domain/vpn/IpPacketParser.kt
java -Xmx2g -cp <compiler jars + coroutines> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=out \
  -classpath <out:stdlib:junit:hamcrest> \
  -d test-out app/src/test/java/cn/srv0/sshinjector/domain/vpn/IpPacketParserTest.kt
java -ea -cp <test-out:out:stdlib:junit:hamcrest> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.IpPacketParserTest
```

## Suite

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.IpPacketParserTest` (28 用例) | `IpPacketParser` 的粘连包定界 (`ipPacketTotalLength`)、IP 头长 / UDP 载荷偏移 (`ipHeaderLength`/`udpPayloadOffset`)、零分配连接 key (`addressLow32`/`connectionKey`)、复用解析目标 `ParsedPacket` (`parseIpv4Header`/`parseIpv6Header` 的 `into` 重载、`newFrame`/`staleAddressReads` 代际哨兵、`reset`/`invalidate`) | JUnit4、JDK `java.net.InetAddress`、`java.nio.ByteBuffer`、`java.util.concurrent` (一个 ThreadLocal 并发用例: 4 条 daemon 线程 × 1000 次解析); 无 Android、无 Mockito、无协程、无 Robolectric |

覆盖的语义: IPv4/IPv6 总长取头部字段而不是 buffer 末尾; 粘连多包逐个定界 (v4/v6/混合); IPv6 flow label 不得被当成长度; 截断帧返回字段值交调用方拒绝; 非法帧 (未知版本 / total < IHL*4 / IHL<5 / 头不足) 与越界 start 返回 -1; UDP 载荷跳过 IP 头 + 8 字节 UDP 头 (IPv4 无选项 / 带选项 / IPv6); 不可解析头返回 -1; 单参重载每次新实例 vs `into` 重载复用同一实例且字段一致; 跨帧重绑清空惰性地址缓存; 复用目标切换地址族 (IPv4→IPv6 的 dst 偏移); 越帧读取被计数; 解析失败使目标失效并被计数; 粘连包逐个解析无串号; 4 线程各持目标并发解析互不串号且全程 `staleAddressReads` 不增长; connection key 位布局对 v4/v6 被独立参考公式锁定; buffer 版 `addressLow32` 与 `InetAddress` 版一致; 惰性地址两族完整物化、非零包起点偏移仍正确; IPv6 载荷长度在非零起点与扩展头场景下正确。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `IpPacketParserTest` | OK (exit 0, 0 warning) | 28 | 0 | 0 | 0 | PASS — `OK (28 tests)`, exit 0 |

- 生产源编译: exit 0, 2 个 class, 无 warning。
- 测试源编译: exit 0, 无 warning。
- 用例数按源码 `@Test` 注解清点 = **28**, 与 JUnit 实际执行数 (28) 一致; 文件里没有 `@Ignore`、没有 `Assume.`。
- 连续 3 次运行全绿 (含一个 4 线程并发用例, 是证据不是证明): `Time: 0.028` / `0.031` / `0.035` 秒。
- 无 JVM 额外提示输出 (本套件不加载 Mockito/agent)。

## Failures

无。28 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时。本套件完全不引用 Android 框架, 所以结论对运行时差异不敏感; 但也没有在 ART 上执行过。
- 工作树含其它并发流的未提交改动 (HEAD `391efd8`; `IpPacketParser.kt`/`IpPacketParserTest.kt` 均处于 modified 状态), 结论只描述编译那一刻的树。
- 依赖 classpath 只有三个运行期构件 (`kotlin-stdlib 2.4.20`、`junit 4.13.2`、`hamcrest-core 1.3`), 不存在版本拼装歧义; 编译器进程用的 coroutines 1.10.2 只是编译器的运行时依赖, 不进入被测代码。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置, 只影响可见性检查。
- 并发用例 (`four threads reusing their own parse targets never see each other's packets`) 的结果是 3 次运行的经验证据, 不是穷尽证明; 其等待全部有界 (10s 结束闩 + 每线程 1s join), 极慢机器上仍可能超时 (本次总时长均 < 0.04s)。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 不代表全仓其余用例。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。

## 结论

- `IpPacketParserTest`: **PASS (28/28)**, 3 次运行全绿。
- 本轮**未发现真实 bug**: 当前源码下粘连包定界 (含 IPv6 flow label 干扰)、非法帧/截断帧的 -1 语义、UDP 载荷偏移、连接 key 位布局、复用解析目标的字段与惰性地址代际哨兵 (含并发复用) 全部符合套件断言, 无断言失败、无异常、无跳过。

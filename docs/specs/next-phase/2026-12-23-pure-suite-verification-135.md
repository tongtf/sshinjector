# 纯 JVM 套件验证 · 流 L138 (`MigrationSqlTest` / `AppDatabaseVersionTest`)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-135`。
> 源码快照: 验证时工作树 = HEAD `391efd8` + 其它流的未提交改动, 本报告只对下列哈希负责。

被测的测试文件、生产源与 schema 输入 (SHA-256, 前 16 位):

| 文件 | SHA-256 |
|---|---|
| `app/src/test/.../data/local/database/MigrationSqlTest.kt` | `a6571a19eacce41f` |
| `app/src/test/.../data/local/database/AppDatabaseVersionTest.kt` | `75fcbf706e1a5b85` |
| `app/src/main/.../data/local/database/MigrationSql.kt` | `acc8773c82fa83a2` |
| `app/src/main/.../data/local/database/ProxyExitSchema.kt` | `6eda679567bf721d` |
| `app/src/main/.../data/local/database/AppDatabase.kt` (只被文本解析, 不编译) | `31432b319d7409da` |

`app/schemas/cn.srv0.sshinjector.data.local.database.AppDatabase/` 下的输入 (前 16 位): `1.json` `626883d392e4a5fb` / `2.json` `fe93cbdf887bfcaa` / `3.json` `2642e1f467942926` / `4.json` `f4dca63e00811f36` / `5.json` `ed3d9ce056b930c6` / `6.json` `19d2ff9226004ea4` / `7.json` `1426fa5a7a6d40ad`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| SQLite JDBC | `org.xerial:sqlite-jdbc` (与 `app/build.gradle.kts:253` 声明的 3.47.1.0 一致; 运行期 `sqlite_version()` = **3.47.1**) | 3.47.1.0 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1` (缺 stdlib 或协程时编译器以 `NoClassDefFoundError` 拒绝启动, 已实测)。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:junit:hamcrest:sqlite> -d classes`。
生产源与测试源**同一次编译** (同一模块 → `internal object MigrationSql` / `ProxyExitSchema` 直接可见, 不需要 `-Xfriend-paths`)。

**零 Android 替身**: 两个套件都不引用任何 Android 类 (只有 `java.io.File` / `java.sql.*` / JUnit), `AppDatabaseVersionTest` 更是把 `AppDatabase.kt` 当纯文本读 —— 本次没有 `Log`/`R` 之类的 stub。

## Suites

| 测试类 | 用例数 | 覆盖的生产面 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.data.local.database.MigrationSqlTest` | **5** | `MigrationSql.M2_3/M3_4/M5_6/M6_7` + `ProxyExitSchema` 常量: 用导出的 `3.json`/`5.json` 建库后真跑迁移, PRAGMA 校验列集合 / `source` 的 NOT NULL 与 `DEFAULT 'MANUAL'` / `index_app_usage_daily_day` 索引; 另含 SQLite 3.35+ 方言文本守卫 (`DROP COLUMN`/`STRICT`/`RETURNING`) | JUnit、sqlite-jdbc、`schemas/*.json` |
| `cn.srv0.sshinjector.data.local.database.AppDatabaseVersionTest` | **3** | `@Database(version = N)` 与导出 schema 目录/迁移注册的一致性 (纯文本解析): version == schema 最大编号 / schema 从 1 连续到 N / v2..N 每一步都有 `private val MIGRATION_x_y` 且 `.addMigrations(...)` 注册 | JUnit、`AppDatabase.kt` 与 `schemas/` 的**文本** |

用例数按 `@Test` 注解清点 (5 / 3 = **8**), 与 JUnit 实际执行数逐一相符; 两个文件里都没有 `@Ignore` / `Assume.`, 不存在被静默跳过的用例。

**运行目录必须是 `app/`** (与 Gradle 单测默认 working dir 一致): 两个套件都用相对路径 `schemas/...` / `src/main/java/...` 读输入, 在仓库根跑会直接 `assertTrue("缺少导出 schema: ...")` 失败 —— 这是环境要求, 不是被测代码的问题。

## Results

单次编译 (2 个真实生产源 + 2 个测试源): **退出码 0, 0 error, 0 warning** (`compile.log` 为空)。

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `MigrationSqlTest` | OK (同上) | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)`, 0.303s, 退出码 0 |
| `AppDatabaseVersionTest` | OK (同上) | 3 | 0 | 0 | 0 | PASS — `OK (3 tests)`, 0.053s, 退出码 0 |
| **合计** | OK | **8** | **0** | **0** | **0** | **PASS** |

两轮 (各自独立 JVM、独立 JUnitCore) 结果完全一致。`MigrationSqlTest` 控制台输出 `[MigrationSqlTest] sqlite-jdbc = SQLite 3.47.1 (真机 Android 13 = 3.32)`。

**变异自检** (只在产物目录的副本上做, 不碰仓库):

| 变异 | 结果 |
|---|---|
| 副本 `MigrationSql.kt`: `M6_7` 的 `DEFAULT 'MANUAL'` → `DEFAULT 'AUTO'` | `MigrationSqlTest`: `Tests run: 5, Failures: 1` — 首个失败: `v5 to v7 migrations produce the exported tables`, `ComparisonFailure: source 列的默认值必须写回 'MANUAL' expected:<'[MANUAL]'> but was:<'[AUTO]'>` (`MigrationSqlTest.kt:242`) |
| 副本工作目录里 `AppDatabase.kt`: `version = 7,` → `version = 6,` (schema 目录原样) | `AppDatabaseVersionTest`: `Tests run: 3, Failures: 1` — 首个失败: `database version matches the newest exported schema`, `AssertionError: version 必须与导出 schema 的最大编号一致 ... expected:<7> but was:<6>` |

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **SQLite 方言差异**: 运行期是 sqlite-jdbc 3.47.1, 不是 Android 13 的 SQLite 3.32。3.35 才有的 `DROP COLUMN`/`STRICT`/`RETURNING` 在 3.47 上**不会报错**, 那一段只能靠文本守卫 (`newSyntaxIsNotUsedInRecentMigrations`) 兜住; 反过来, 3.47 能跑的 SQL 也不证明 3.32 能跑 (真机升级路径仍以 `docs/specs/2026-10-18-device-verification-checklist.md` 为准)。
- **`AppDatabaseVersionTest` 不编译 `AppDatabase.kt`**: 它只做正则文本解析 (`@Database` 是 CLASS retention, 运行时拿不到), 所以它证明的是"文本里的声明与 schema 目录/注册一致", 不证明 Room 运行期真的接受这个 version 与迁移集合。
- **不是全量主源编译**: 只编译了 `MigrationSql.kt` + `ProxyExitSchema.kt`; 没有 Hilt/KSP/Room 代码生成、没有资源编译。
- **工作树是脏的**: HEAD `391efd8` + 其它流的未提交改动; 本报告只对开头列出的哈希负责, 源码或 schema 再变化需要重跑。
- **无覆盖率、无 ktlint/detekt/lint、无 `testDebugUnitTest`**: 只有 `JUnitCore` 控制台汇总; 变异自检仅上表两处, 是可靠性佐证而不是完整变异测试。

## 结论

- `MigrationSqlTest`: **PASS** (5/5)
- `AppDatabaseVersionTest`: **PASS** (3/3)

合计 **8/8 PASS**, 两轮结果一致, 两处定点变异均被对应用例捕获。**未发现真实 bug** (在上述 JVM 范围内)。

import org.gradle.api.Action
import org.gradle.api.GradleException
import org.gradle.api.execution.TaskExecutionGraph
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.dagger.hilt.android")
    id("com.google.devtools.ksp")
    id("org.jlleitschuh.gradle.ktlint")
    id("io.gitlab.arturbosch.detekt")
}

// 版本号单源: 产出文件名 (archivesName → sshinjector-<ver>-<abi>-<variant>.apk / -<ver>-release.aab)
// 与 defaultConfig 共用, 升版本只改这两行
val appVersionCode = 30
val appVersionName = "1.3.9"

base {
    archivesName.set("sshinjector-$appVersionName")
}

// 统一签名 (跨机器/CI 一致): 仓库根 keystore.properties + keystore 文件 (均 gitignored, 各环境放同一份)
// → 其次 KEYSTORE_* 环境变量。debug 构建在缺失时回退本机 debug key (仅本机调试用);
// release 构建绝不回退 —— 缺配置时由下方 release 产物任务图检查直接失败 (fail closed)。
val unifiedProps =
    rootProject.file("keystore.properties").takeIf { it.exists() }?.let { propFile ->
        Properties().apply { propFile.inputStream().use { load(it) } }
    }
val unifiedStorePath = (unifiedProps?.getProperty("storeFile") ?: System.getenv("KEYSTORE_PATH"))?.takeIf { it.isNotBlank() }
val unifiedStorePass = (unifiedProps?.getProperty("storePassword") ?: System.getenv("KEYSTORE_PASSWORD"))?.takeIf { it.isNotBlank() }
val unifiedKeyAlias = (unifiedProps?.getProperty("keyAlias") ?: System.getenv("KEY_ALIAS"))?.takeIf { it.isNotBlank() }
val unifiedKeyPass = (unifiedProps?.getProperty("keyPassword") ?: System.getenv("KEY_PASSWORD"))?.takeIf { it.isNotBlank() }
val unifiedStoreFile = unifiedStorePath?.let { rootProject.file(it) }
val unifiedSigningReady =
    unifiedStoreFile?.isFile == true && unifiedStorePass != null && unifiedKeyAlias != null
if (!unifiedSigningReady) {
    logger.warn(
        "[signing] 统一签名不可用 (keystore.properties / KEYSTORE_* 未配置或 storeFile 不存在) — " +
            "debug 构建回退本机 debug key (不可发布), release 构建将直接失败!",
    )
}

android {
    namespace = "cn.srv0.sshinjector"
    compileSdk = 37

    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }

    sourceSets {
        // MigrationTestHelper 需要能读到导出的 schema JSON
        getByName("androidTest").assets.srcDir("$projectDir/schemas")
    }

    defaultConfig {
        applicationId = "cn.srv0.sshinjector"
        // 33 = Android 13: ZUI 15 / 联想等仍在 13 上的机器可装 (34 会在解析阶段
        // 直接 INSTALL_FAILED_OLDER_SDK, 国产安装器统一显示成"解析失败")。
        // 34+ 依赖点已按版本收敛: 前台服务类型走 startForegroundCompat (SPECIAL_USE 仅 34+)
        minSdk = 33
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true
    }

    signingConfigs {
        create("release") {
            if (unifiedSigningReady) {
                storeFile = requireNotNull(unifiedStoreFile)
                storePassword = requireNotNull(unifiedStorePass)
                keyAlias = requireNotNull(unifiedKeyAlias)
                keyPassword = unifiedKeyPass ?: requireNotNull(unifiedStorePass)
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // 绝不回退 debug key: 缺统一签名时不设 signingConfig,
            // release 产物任务由下方的任务图检查以 GradleException 失败。
            if (unifiedSigningReady) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            isMinifyEnabled = false
            isDebuggable = true
            // 覆盖率按需开启 (`-Pcoverage`): 日常单测不受插桩拖慢, CI 的覆盖率任务显式传入。
            enableUnitTestCoverage = providers.gradleProperty("coverage").isPresent
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            // 统一签名已配置时 .debug 包同样使用共享 key, 跨机器一致; 否则用本机 debug key
            if (unifiedSigningReady) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    // 按平台 (ABI) 拆分 APK, 减小安装包体积; x86 与 x86_64 都不打包 —— Android 14+ 真机
    // 只有 arm64/armeabi (x86_64 仅模拟器, 不走 Play/侧载分发)。
    // -PforBundle 时禁用: AGP 9 下 splits+shrinkResources 与 bundleRelease 冲突
    // (issuetracker 402800800 — buildReleasePreBundle 收到多份 per-ABI shrunk resources)。
    // AAB 在 Play 侧本就按 ABI 自动分发, 不需要 APK splits。
    splits {
        abi {
            // -PuniversalApk: 模拟器回归专用 (Android Nightly)。托管 runner 是 x86_64,
            // arm-only split 会被 connectedDebugAndroidTest 判为 "0 compatible devices";
            // 关闭 splits 后 debug APK 是 universal (含 x86_64 依赖 native lib), 可安装到模拟器。
            // 不影响正常 Debug/Release 产物 (默认仍只有 arm64-v8a / armeabi-v7a)。
            isEnable = !project.hasProperty("forBundle") && !project.hasProperty("universalApk")
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        viewBinding = false
        dataBinding = false
        buildConfig = true
    }

    packaging {
        resources {
            excludes +=
                listOf(
                    "META-INF/DEPENDENCIES",
                    "META-INF/LICENSE",
                    "META-INF/LICENSE.txt",
                    "META-INF/license.txt",
                    "META-INF/NOTICE",
                    "META-INF/NOTICE.txt",
                    "META-INF/notice.txt",
                    "META-INF/services/java.net.spi.InetAddressResolverProvider",
                )
        }
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

// release 产物任务必须使用统一签名: 缺少 keystore.properties / KEYSTORE_* 时直接失败, 绝不回退
// 本机 debug key (否则各机器会构建出"看起来正常"但签名不一致的 release)。debug 与单测
// 任务不在此列, 仍可用 debug key。任务名覆盖 AGP 的 release 打包/签名/安装/发布任务。
if (!unifiedSigningReady) {
    val releaseArtifactTasks =
        setOf(
            "assembleRelease",
            "bundleRelease",
            "packageRelease",
            "packageReleaseBundle",
            "signReleaseBundle",
            "installRelease",
            "publishReleaseBundle",
        )
    gradle.taskGraph.whenReady(
        Action<TaskExecutionGraph> {
            // 只认本模块 (:app) 的任务: 同名任务也可能来自其它模块 (如未来的 :lib:assembleRelease),
            // 只按名字匹配会对一次根本不产出本模块 release 产物的构建误报"缺签名"。
            // 名字集合仍是 AGP 的 release 产物任务; AGP 若改名, 本门禁会静默失配,
            // 由 tag 发布 job 兜底 (keystore restore 必需 + apksigner 指纹断言)。
            val requested =
                allTasks
                    .filter { it.project == project && it.name in releaseArtifactTasks }
                    .map { it.name }
                    .distinct()
            if (requested.isNotEmpty()) {
                throw GradleException(
                    "release 构建缺少统一签名配置 (${requested.joinToString()}), 拒绝回退到 debug key。\n" +
                        "任选其一后重试:\n" +
                        "  1) 仓库根创建 keystore.properties: storeFile / storePassword / keyAlias / keyPassword\n" +
                        "  2) 设置环境变量: KEYSTORE_PATH / KEYSTORE_PASSWORD / KEY_ALIAS (可选 KEY_PASSWORD)\n" +
                        "共享 keystore 的导出/安装/校验见 scripts/keystore.sh (status/export/install/verify)",
                )
            }
        },
    )
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.addAll("-opt-in=kotlin.RequiresOptIn")
    }
}

dependencies {
    // Compose BOM
    val composeBom = platform("androidx.compose:compose-bom:2026.08.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.fragment:fragment-ktx:1.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.1")

    // Core
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.biometric:biometric:1.2.0-alpha05")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")

    // Hilt
    implementation("com.google.dagger:hilt-android:2.60.1")
    ksp("com.google.dagger:hilt-android-compiler:2.60.1")
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")

    // Room
    val roomVersion = "2.8.4"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // DataStore
    implementation("androidx.datastore:datastore-preferences:1.2.1")

    // Navigation
    implementation("androidx.navigation:navigation-compose:2.9.0")

    // SSH Client - mwiede/jsch (维护活跃的 JSch 分支，支持 Ed25519)
    implementation("com.github.mwiede:jsch:2.28.7")
    // JSch 的 bc.* 算法实现 (curve25519 / ssh-ed25519 / ML-KEM / chacha20-poly1305) 依赖 BC。
    // Android 的 D8 不处理 jsch 的 MR-JAR, 运行时 JavaVersion 恒为 8 → JSch 把 xdh/ssh-ed25519/
    // keypairgen.eddsa 全部映射到 com.jcraft.jsch.bc.* ; 没有 BC 这些算法会被静默过滤
    // (退回 ECDH/ECDSA/RSA, 且 Ed25519 客户端密钥完全不可用)。版本已在根 build.gradle.kts
    // 的 resolutionStrategy 里 force 到 1.85.2, 这里必须显式声明依赖。
    implementation("org.bouncycastle:bcprov-jdk18on:1.85.2")

    // DNS 解析
    implementation("dnsjava:dnsjava:3.6.5")

    // Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.1")
    testImplementation("org.mockito.kotlin:mockito-kotlin:5.4.0")
    // 迁移门禁: 在 JVM 上真实执行 DDL (宿主 SQLite, 只验列/索引/方言, 不等价于设备 SQLite)
    testImplementation("org.xerial:sqlite-jdbc:3.47.1.0")
    androidTestImplementation("androidx.room:room-testing:$roomVersion")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.08.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-tooling-data")
}

configurations.all {
    resolutionStrategy {
        force("androidx.tracing:tracing:1.1.0")
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("hilt.disableAggregatingTask", "true")
}

detekt {
    config.setFrom(file("../detekt.yml"))
}

ktlint {
    android.set(true)
}

tasks.withType<Test>().configureEach {
    testLogging {
        // CI 上打印每个测试的开始/结果, 定位偶发挂死发生在哪个用例
        events("started", "passed", "failed", "skipped")
    }
}

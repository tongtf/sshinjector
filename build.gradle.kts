plugins {
    id("com.android.application") version "9.3.1" apply false
    id("org.jetbrains.kotlin.android") version "2.4.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20" apply false
    id("com.google.dagger.hilt.android") version "2.60.1" apply false
    id("com.google.devtools.ksp") version "2.3.12" apply false
    id("org.jlleitschuh.gradle.ktlint") version "14.2.0" apply false
    id("io.gitlab.arturbosch.detekt") version "1.23.7" apply false
}

buildscript {
    configurations.all {
        resolutionStrategy {
            force("org.bitbucket.b_c:jose4j:0.9.6")
            force("org.jdom:jdom2:2.0.6.1")
            force("com.google.protobuf:protobuf-java:4.35.1")
            force("commons-io:commons-io:2.17.0")
            force("org.apache.commons:commons-compress:1.27.1")
            force("org.apache.commons:commons-lang3:3.18.0")
            force("org.bouncycastle:bcprov-jdk18on:1.85.2")
            force("org.bouncycastle:bcpkix-jdk18on:1.85")
            force("org.bouncycastle:bcutil-jdk18on:1.85")
            force("org.apache.httpcomponents:httpmime:4.5.14")
            // AGP 传递依赖：CVE-2026-102554（CompactHashMap/MapMakerInternalMap 反序列化内存放大）
            force("com.google.guava:guava:33.7.2-jre")
            // AGP UTP -> grpc-netty / ktlint-cli 传递依赖：统一升到已修复版本（Dependabot）
            eachDependency {
                when (requested.group) {
                    "io.netty" -> useVersion("4.1.137.Final")
                    "ch.qos.logback" -> useVersion("1.5.38")
                }
            }
        }
    }
}

subprojects {
    configurations.all {
        resolutionStrategy {
            force("org.bouncycastle:bcprov-jdk18on:1.85.2")
            force("org.bouncycastle:bcpkix-jdk18on:1.85")
            force("org.bouncycastle:bcutil-jdk18on:1.85")
            force("com.google.protobuf:protobuf-java:4.35.1")
            force("org.apache.commons:commons-compress:1.27.1")
            force("org.apache.commons:commons-lang3:3.18.0")
            force("commons-io:commons-io:2.17.0")
            force("org.bitbucket.b_c:jose4j:0.9.6")
            force("org.jdom:jdom2:2.0.6.1")
            force("org.apache.httpcomponents:httpclient:4.5.14")
            force("org.apache.httpcomponents:httpcore:4.4.16")
            // Room 2.8.4 的 room-migration 用 1.8.1 生成 serializers，而 app 的
            // lifecycle/savedstate 传递依赖把 core 降到 1.7.3；androidTest 里
            // room-migration 的 GeneratedSerializer 会 AbstractMethodError。
            // 统一抬到 Room 声明的 1.8.1（core/json/bom 必须同版本）。
            force("org.jetbrains.kotlinx:kotlinx-serialization-core:1.8.1")
            force("org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.8.1")
            force("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
            force("org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.8.1")
            force("org.jetbrains.kotlinx:kotlinx-serialization-bom:1.8.1")
            force("org.apache.httpcomponents:httpmime:4.5.14")
            force("com.google.protobuf:protobuf-java-util:4.35.1")
            // CVE-2026-102554: Guava 反序列化内存放大, 33.7.2 起修复
            force("com.google.guava:guava:33.7.2-jre")
            // 构建期传递依赖（ktlint-cli -> logback 等）：统一升到已修复版本（Dependabot）
            eachDependency {
                when (requested.group) {
                    "io.netty" -> useVersion("4.1.137.Final")
                    "ch.qos.logback" -> useVersion("1.5.38")
                }
            }
        }
    }
}

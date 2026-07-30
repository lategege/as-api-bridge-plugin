plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "1.9.24"
    id("org.jetbrains.intellij") version "1.17.4"
}

group = "com.asbridge"
version = "1.2.2"

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.json:json:20180813")
}

kotlin {
    jvmToolchain(17)
}

intellij {
    // Android Studio / IntelliJ 2024.1+ 兼容的 SDK 基线
    version.set("2024.1.7")
    type.set("IC")
    plugins.set(listOf())
}

tasks {
    patchPluginXml {
        sinceBuild.set("241")
        untilBuild.set("299.*")
        changeNotes.set(
            """
            <ul>
              <li>1.2.2: 修复上游 SSE 流首帧 content 为 null 导致 Android Studio 界面输出 "null" 的问题</li>
              <li>1.2.1: 上游 Chat 流式传输与 Responses API SSE 实时转接</li>
              <li>1.2.0: 可配置哪些模型需要 responses→chat 协议转换；未命中原样透传；不改模型名</li>
              <li>API Key 透传、tool_calls、tools 空 enum 清洗</li>
            </ul>
            """.trimIndent()
        )
    }

    buildSearchableOptions {
        enabled = false
    }

    runIde {
        jvmArgs("-Xmx2g")
    }
}

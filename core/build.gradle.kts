plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

/**
 * :core —— 「音频同步」两个应用（:app 主端、:app-lite 轻量接收端）共用的协议与同步核心。
 *
 * - minSdk 取 22（Android 5.1）：主端（minSdk 29）与轻量接收端（minSdk 22）可引用同一份实现；
 * - 不依赖 AndroidX / Compose：轻量接收端 APK 体积与内存占用保持最低；
 * - 协议编解码、发现、时钟同步、抖动缓冲、播放调度与接收会话的唯一来源：
 *   修改协议字段必须先改这里，避免两个应用出现行为分叉。
 */
android {
    namespace = "com.audiostream.minisync.core"
    compileSdk = 34

    defaultConfig {
        minSdk = 22
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = false
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

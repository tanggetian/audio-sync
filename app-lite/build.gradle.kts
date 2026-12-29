import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// release 签名配置：keystore/lite-release-signing.properties 不入库（见 .gitignore）
val keystorePropsFile = rootProject.file("keystore/lite-release-signing.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "com.audiostream.syncl"
    compileSdk = 34

    defaultConfig {
        // 仅接收端：支持 Android 5.1（API 22）及以上，包名与主端不同以便同机共存
        applicationId = "com.audiostream.syncl"
        minSdk = 22
        targetSdk = 34
        versionCode = 4
        versionName = "1.2.0"
    }

    signingConfigs {
        if (keystorePropsFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // 发布包启用 R8 代码裁剪/混淆与资源收缩，尽量减小体积（无反射/序列化框架，默认规则足够）
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = false
        buildConfig = false
    }

    lint {
        // 旧系统兼容分支通过独立 ApiXX 辅助类隔离，避免旧版 ART 在类校验阶段解析新 API
        abortOnError = true
        checkReleaseBuilds = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // 协议与同步核心：与主端（:app）共用同一份实现，协议改动只需在 :core 修改一次
    implementation(project(":core"))

    // 接收端只依赖 Android 框架 API 与 Kotlin 标准库，不引入 AndroidX / Compose，
    // 以减小安装包与内存占用并兼容 Android 5.1（API 22）
    testImplementation("junit:junit:4.13.2")
}

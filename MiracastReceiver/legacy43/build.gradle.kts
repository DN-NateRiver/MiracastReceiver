// legacy43: Android 4.3 (API 18) 投屏接收端，纯 Java、无第三方运行时依赖。
// 与上游 app 模块（minSdk 21，Kotlin + AndroidX + media3）并存，互不引用。
// 需求与可行性分析见 docs/安卓4.3电视投屏工具-需求分析.md。
plugins {
    id("com.android.application")
}

android {
    namespace = "top.jast.miracastreceiver.legacy43"
    compileSdk = 34

    defaultConfig {
        applicationId = "top.jast.miracastreceiver.legacy43"
        minSdk = 18
        // 目标机就是 4.3，targetSdk 18 可避免新系统行为差异；仅用于侧载，不上架应用商店。
        targetSdk = 18
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        // 源码按 Java 7 语法编写（Dalvik 4.3 不支持 lambda / try-with-resources 的运行时依赖），
        // 字节码级别 1.8 由 AGP 的 D8 处理，这里只是让 JDK 17 接受编译。
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    lint {
        abortOnError = true
        // 目标系统就是 API 18，"targetSdk 过低" 属于预期。
        disable += "ExpiredTargetSdkVersion"
        disable += "OldTargetApi"
    }

    buildFeatures {
        buildConfig = true
    }

    testOptions {
        // 纯协议类（TS 解复用、SOAP 解析等）只用到 android.util.Log，JVM 单元测试中返回默认值
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

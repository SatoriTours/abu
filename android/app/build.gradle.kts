plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    kotlin("android")
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

// 发布流程注入的版本号与渠道。本地开发不传这两个属性时保留原来的 dev 默认值。
// 版本号只由 scripts/ci_release.py 按 main first-parent 序号分配，避免两条渠道各算一套。
val abuVersionCode = providers.gradleProperty("abuVersionCode")
val abuVersionName = providers.gradleProperty("abuVersionName")
val abuVersionChannel = providers.gradleProperty("abuVersionChannel")
check(abuVersionCode.isPresent == abuVersionName.isPresent) {
    "abuVersionCode 与 abuVersionName 必须同时提供，不能只注入其中一个。"
}
val publishVersionCode = abuVersionCode.orNull?.trim()
val publishVersionName = abuVersionName.orNull?.trim()
if (publishVersionCode != null) {
    check(publishVersionCode.toIntOrNull()?.let { it in 1..2_100_000_000 } == true) {
        "abuVersionCode 必须是 1..2100000000 的整数：" + publishVersionCode
    }
    check(publishVersionName != null && publishVersionName.isNotBlank()) {
        "abuVersionName 不能为空。"
    }
}
val buildChannel = abuVersionChannel.orNull?.trim()?.takeIf { it.isNotBlank() }

// 正式签名材料只由发布流程注入。未提供时继续只产出未签名包，绝不用 Debug 证书兜底，
// 避免把不同证书的包当成正式版发出。
val releaseKeystoreFile = providers.environmentVariable("ABU_RELEASE_KEYSTORE_FILE")
val releaseKeystorePassword = providers.environmentVariable("ABU_RELEASE_KEYSTORE_PASSWORD")
val releaseSigningConfigured = releaseKeystoreFile.isPresent || releaseKeystorePassword.isPresent
if (releaseSigningConfigured) {
    check(releaseKeystoreFile.orNull?.isNotBlank() == true) {
        "ABU_RELEASE_KEYSTORE_FILE 为空：发布签名材料不完整。"
    }
    check(releaseKeystorePassword.orNull?.isNotBlank() == true) {
        "ABU_RELEASE_KEYSTORE_PASSWORD 为空：发布签名材料不完整。"
    }
    check(file(releaseKeystoreFile.get()).isFile) {
        "ABU_RELEASE_KEYSTORE_FILE 指向的密钥库文件不存在：${releaseKeystoreFile.get()}"
    }
}

android {
    namespace = "local.abu"
    compileSdk = 37
    defaultConfig {
        applicationId = "local.abu"
        minSdk = 26
        targetSdk = 36
        versionCode = publishVersionCode?.toInt() ?: 1
        versionName = publishVersionName ?: "0.1.0-dev"
    }
    signingConfigs {
        if (releaseSigningConfigured) {
            create("release") {
                storeFile = file(releaseKeystoreFile.get())
                storeType = "PKCS12"
                storePassword = releaseKeystorePassword.get()
                // 固定别名，与仓库 Actions secrets 中的长期密钥一致。
                keyAlias = "abu-release"
                keyPassword = releaseKeystorePassword.get()
            }
        }
    }
    buildTypes {
        debug {
            // 测试包与正式包使用不同 applicationId：两者可同时安装，互不覆盖本地数据。
            applicationIdSuffix = ".debug"
            // 测试包没有安装权限与 FileProvider，不提供应用内更新入口。
            buildConfigField("boolean", "ABU_UPDATER_ENABLED", "false")
            buildConfigField("String", "ABU_BUILD_CHANNEL", "\"debug\"")
        }
        release {
            signingConfig = signingConfigs.findByName("release")
            buildConfigField("boolean", "ABU_UPDATER_ENABLED", "true")
            buildConfigField("String", "ABU_BUILD_CHANNEL", "\"" + (buildChannel ?: "local") + "\"")
        }
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.mock)
    testImplementation(libs.coroutines.test)
    implementation(project(":shared"))
    implementation(libs.activity.compose)
    implementation(libs.compose.material3)
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.work.runtime.ktx)
}

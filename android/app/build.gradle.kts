plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// 共享 fixtures：docs/fixtures/sync -> 测试 resources（单向 Sync 任务，禁止手抄）。
val fixturesSourceDir = rootProject.layout.projectDirectory.dir("../docs/fixtures/sync")
val fixturesResourceRoot = layout.buildDirectory.dir("generated/sync-fixture-resources")

val syncFixtures = tasks.register<Sync>("syncFixtures") {
    group = "build"
    description = "Copies shared sync fixtures from docs/fixtures/sync into unit test resources."
    from(fixturesSourceDir)
    into(fixturesResourceRoot.map { it.dir("fixtures/sync") })
}

android {
    namespace = "app.luma.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.luma.android"
        minSdk = 26
        targetSdk = 36
        versionCode = 7
        versionName = "1.2.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // 本地签名（对齐 Mac 端 ad-hoc 风格）：密钥入库，口令公开，仅个人侧载用。
            signingConfig = signingConfigs.create("luma") {
                storeFile = rootProject.file("keys/luma-android.jks")
                storePassword = "luma-android"
                keyAlias = "luma"
                keyPassword = "luma-android"
            }
        }
        // debug 使用默认调试签名即可。
    }

    // ABI 拆分：真机 APK 只出 arm64-v8a（应用自身是纯 Kotlin，仅 AndroidX
    // 携带的 .so 需要按 ABI 裁剪）。需要 x86_64 模拟器镜像时打开 universalApk。
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a")
            isUniversalApk = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets {
        getByName("test") {
            resources.srcDir(fixturesResourceRoot)
        }
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.zxing.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)

    testImplementation(libs.junit)
}

// 测试任务必须先完成 fixtures 单向拷贝（防止与资源合并任务并行产生竞态）。
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(syncFixtures) }
tasks.matching { it.name.endsWith("UnitTest") }.configureEach { dependsOn(syncFixtures) }
tasks.matching { it.name.startsWith("process") && it.name.endsWith("JavaRes") }.configureEach {
    dependsOn(syncFixtures)
}

import java.net.URI
import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 签名信息放在不入库的 keystore.properties 里；没有它时 release 用调试签名
val signing = Properties().apply { rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }

android {
    namespace = "app.tingshu.reader"
    compileSdk = 36
    defaultConfig {
        applicationId = "app.tingshu.reader"
        minSdk = 26
        targetSdk = 35
        versionCode = 11
        versionName = "1.9.1"
        // 模拟器测试时用 -Pabi=x86_64
        ndk { abiFilters += (findProperty("abi") as String?)?.split(",") ?: listOf("arm64-v8a", "armeabi-v7a") }
    }
    signingConfigs {
        if (!signing.isEmpty) create("release") {
            storeFile = rootProject.file(signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { jniLibs.useLegacyPackaging = true } // 压缩后安装包小一半以上
    testOptions { unitTests.isIncludeAndroidResources = true }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

// 离线语音库 sherpa-onnx（Apache-2.0）没有发布到 Maven，构建时从官方 release 下载并核对校验和
abstract class FetchFile : DefaultTask() {
    @get:Input abstract val url: Property<String>
    @get:Input abstract val sha256: Property<String>
    @get:OutputFile abstract val file: RegularFileProperty

    @TaskAction fun run() {
        val f = file.get().asFile
        URI(url.get()).toURL().openStream().use { i -> f.outputStream().use { i.copyTo(it) } }
        val got = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
        if (got != sha256.get()) { f.delete(); throw GradleException("Checksum mismatch for ${url.get()}: $got") }
    }
}

val sherpa = tasks.register<FetchFile>("fetchSherpaOnnx") {
    url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.8/sherpa-onnx-static-link-onnxruntime-1.13.8.aar"
    sha256 = "b22c3fc1b6a45666d28892bb2f7694beeb77a8362d7ebd77c1a5431ec9435471"
    file = layout.buildDirectory.file("libs/sherpa-onnx.aar")
}

dependencies {
    implementation(files(sherpa.flatMap { it.file }))
    implementation("org.apache.commons:commons-compress:1.21")
    implementation("org.jsoup:jsoup:1.21.2")
    implementation("org.mozilla:rhino:1.8.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
}

// 测试用到中文文件名，不依赖系统语言
tasks.withType<Test>().configureEach { environment("LC_ALL", "C.UTF-8"); maxParallelForks = 4 }

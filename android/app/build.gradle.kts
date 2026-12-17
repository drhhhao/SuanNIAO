plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    // 包名定了就别再改：改了就成了另一个 App，装着旧包的手机升级不上来，设置、语音模型都得重来。
    // 改名前叫 dev.phonepad（0.9.3 以前）
    namespace = "dev.suanniao"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.suanniao"
        minSdk = 28
        targetSdk = 35
        versionCode = 38
        versionName = "0.9.23"
        // 只给 64 位 ARM 手机用，本地语音识别的原生库只打这一种，安装包小很多
        ndk { abiFilters += "arm64-v8a" }
    }

    buildFeatures {
        buildConfig = true
    }

    // 发版签名：密钥在 GitHub 的加密变量里，发版时由 .github/workflows/release.yml 还原成文件、用环境变量传进来。
    // 本机平时打 debug 包用不到；没设这些变量时 release 包不签名。
    signingConfigs {
        System.getenv("SUANNIAO_KEYSTORE")?.let { path ->
            create("release") {
                storeFile = file(path)
                storePassword = System.getenv("SUANNIAO_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("SUANNIAO_KEY_ALIAS")
                keyPassword = System.getenv("SUANNIAO_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    packaging {
        // sherpa-onnx 的 C / C++ 接口库，Kotlin 走 JNI 用不到
        jniLibs.excludes += listOf("**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so")
    }

    // 单元测试里 Android 的类都是空壳：调到了返回默认值，不抛异常（测试自己造 SharedPreferences）
    testOptions { unitTests.isReturnDefaultValues = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// 0.9.22 起安装包不带语音模型（App 里要用本地识别时另外下载，见 ModelStore、tools/model-release.py），正式版、调试版都一样。
// 本机测「安装包里带着模型」的老路子（以前的完整安装包、更新前拷模型）可以加 -PbundleModel：
// 把仓库外面 ../models/x-asr-480ms 里的四个文件打进 assets 的 models/ 下。
val bundledModel = rootProject.file("../models/x-asr-480ms")
val bundledModelFiles = listOf("encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx", "tokens.txt")

/** 把模型的四个文件放到 assets 的 models/<模型名>/ 下 */
abstract class StageModel : DefaultTask() {
    @get:Input abstract val modelName: Property<String>
    @get:InputFiles abstract val modelFiles: ConfigurableFileCollection
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun stage() {
        val missing = modelFiles.files.filterNot { it.isFile }
        if (missing.isNotEmpty()) throw GradleException("要打进安装包的语音模型缺文件：${missing.joinToString { it.path }}")
        val dir = outputDir.get().asFile.resolve("models/${modelName.get()}")
        dir.deleteRecursively()
        dir.mkdirs()
        modelFiles.files.forEach { it.copyTo(dir.resolve(it.name)) }
    }
}

androidComponents {
    onVariants { variant ->
        if (!providers.gradleProperty("bundleModel").isPresent) return@onVariants
        val stage = tasks.register<StageModel>("stage${variant.name.replaceFirstChar { it.uppercase() }}Model") {
            modelName.set(bundledModel.name)
            modelFiles.from(bundledModelFiles.map { bundledModel.resolve(it) })
        }
        variant.sources.assets?.addGeneratedSourceDirectory(stage, StageModel::outputDir)
    }
}

dependencies {
    // 本地流式语音识别：https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.1
    implementation(files("libs/sherpa-onnx-2.0.1.aar"))
    // 扫电脑上的二维码（局域网绑定）：https://github.com/journeyapps/zxing-android-embedded
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.3")
    // 扫码库申请相机权限时用到（ActivityCompat / ContextCompat）。由 release 的 R8 自动裁剪无用类
    implementation("androidx.core:core:1.13.1")
    // 豆包云端识别（DoubaoAsr.kt）：WebSocket 连识别服务、注册设备号
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // 豆包识别要 Opus 编码的声音：纯 Java 的 Opus 编码器（libopus 的移植），不带 .so
    implementation("io.github.jaredmdobson:concentus:1.0.2")
    // 电脑上跑的单元测试（./gradlew testDebugUnitTest）：不进安装包。org.json 用真的，android.jar 里的只是空壳
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

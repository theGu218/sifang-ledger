import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Properties

plugins {
    id("com.android.application")
    // The Flutter Gradle Plugin must be applied after the Android and Kotlin Gradle plugins.
    id("dev.flutter.flutter-gradle-plugin")
}

// -P 和 ORG_GRADLE_PROJECT_ 共用同一入口。配置阶段即拦截，不依赖任务名。
val requireReleaseSigning = providers.gradleProperty("requireReleaseSigning")
    .getOrElse("false").trim().lowercase().toBooleanStrictOrNull()
    ?: throw GradleException("requireReleaseSigning 只能为 true 或 false。")
val keystorePropertiesFile = rootProject.file(
    providers.gradleProperty("releaseKeyPropertiesFile").getOrElse("key.properties")
)
val keystoreProperties = Properties()
val releaseStoreFile = if (Files.notExists(keystorePropertiesFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
    if (requireReleaseSigning) {
        throw GradleException("已强制正式签名，但缺少签名配置文件（默认 android/key.properties），禁止回退到 debug 签名。")
    }
    null
} else {
    try {
        keystorePropertiesFile.inputStream().use { keystoreProperties.load(it) }
    } catch (e: Exception) {
        throw GradleException("无法读取正式签名配置，请检查文件权限和 properties 格式。", e)
    }
    val missing = listOf("keyAlias", "keyPassword", "storeFile", "storePassword")
        .filter { keystoreProperties.getProperty(it).isNullOrBlank() }
    if (missing.isNotEmpty()) {
        throw GradleException("正式签名配置缺少非空字段：${missing.joinToString()}。")
    }
    // storeFile 沿用 app 模块相对路径或绝对路径，与配置文件所在目录无关。
    file(keystoreProperties.getProperty("storeFile")).also {
        if (!it.isFile || !it.canRead()) {
            throw GradleException("正式签名配置的 storeFile 不存在或不可读，请检查密钥库路径。")
        }
    }
}

android {
    namespace = "io.github.thegu218.sifang_ledger"
    compileSdk = flutter.compileSdkVersion
    ndkVersion = flutter.ndkVersion

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        // TODO: Specify your own unique Application ID (https://developer.android.com/studio/build/application-id.html).
        applicationId = "io.github.thegu218.sifang_ledger"
        // Android 7.0+ 支持下拉快捷磁贴与离线中文 OCR；Android 11+ 支持无障碍内存截屏
        minSdk = maxOf(flutter.minSdkVersion, 24)
        targetSdk = flutter.targetSdkVersion
        // Uses the version code from pubspec.yaml. When using split APKs, 1000 * ABI_VERSION
        // is added automatically by Flutter. (https://developer.android.com/studio/build/configure-apk-splits#configure-APK-versions)
        // You can force using the value of versionCode by specifying the `-P force-version-code-ignoring-abi=true`
        // flag during build.
        versionCode = flutter.versionCode
        versionName = flutter.versionName
    }

    signingConfigs {
        if (releaseStoreFile != null) {
            create("release") {
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
                storeFile = releaseStoreFile
                storePassword = keystoreProperties.getProperty("storePassword")
            }
        }
    }

    buildTypes {
        release {
            // 只有未要求正式签名且配置文件缺失的开源试构建可以回退。
            signingConfig = if (releaseStoreFile != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

flutter {
    source = "../.."
}

// 让 Robolectric 的原生 SQLite 库避开 Windows 用户目录中的非 ASCII 字符。
tasks.withType<Test>().configureEach {
    systemProperty("java.io.tmpdir", temporaryDir.absolutePath)
}

dependencies {
    // 内置离线中文 OCR 模型（Bundled，纯本地推理无需联网下载模型）
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
}

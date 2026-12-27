import java.io.StringReader
import java.net.URI
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.android.kmp) apply false
}

android {
    namespace = "art.anjing.tigertv"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "art.anjing.tigertv"
        minSdk = 34
        targetSdk = 37
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = libs.versions.androidVersionCode.get().toInt()
        versionName = libs.versions.tigertv.get()

        // Include both 32-bit (TV) and 64-bit (modern devices/emulators) ABIs.
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }

        val localDanmakuServer = providers.fileContents(layout.projectDirectory.file("local.properties")).asText.orNull
            ?.let { text -> Properties().apply { load(StringReader(text)) }.getProperty("DANMU_API_URL") }
        val defaultDanmakuServer = (
            providers.environmentVariable("DANMU_API_URL").orNull?.takeIf { it.isNotBlank() }
                ?: localDanmakuServer
        )?.trim()?.trimEnd('/').orEmpty()
        if (defaultDanmakuServer.isNotEmpty()) {
            val uri = runCatching { URI(defaultDanmakuServer) }.getOrNull()
            require(
                uri != null &&
                    (uri.scheme == "http" || uri.scheme == "https") &&
                    !uri.host.isNullOrBlank() &&
                    uri.userInfo == null &&
                    uri.rawQuery == null &&
                    uri.rawFragment == null
            ) { "Invalid DANMU_API_URL" }
        }
        val escapedDanmakuServer = defaultDanmakuServer.replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "DEFAULT_DANMAKU_SERVER", "\"$escapedDanmakuServer\"")
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("${System.getProperty("user.home")}/.android/debug.keystore")
            keyAlias = "androiddebugkey"
        }
        create("release") {
            initWith(getByName("debug"))
            val ciStoreFile = System.getenv("CI_RELEASE_STORE_FILE")?.takeIf { it.isNotEmpty() }
            if (ciStoreFile != null) {
                storeFile = file(ciStoreFile)
                storePassword = System.getenv("CI_RELEASE_STORE_PASSWORD") ?: ""
                keyAlias = System.getenv("CI_RELEASE_KEY_ALIAS") ?: ""
                keyPassword = System.getenv("CI_RELEASE_KEY_PASSWORD") ?: ""
            }
        }
    }

    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    lint {
        // This leanback-only app targets ARM TVs, including 32-bit Sony devices, not ChromeOS.
        disable += "ChromeOsAbiSupport"
    }

    packaging {
        // AndroidX ships this prebuilt library stripped; no local NDK processing is needed.
        jniLibs.keepDebugSymbols += "**/libandroidx.graphics.path.so"
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(dependencies.project(mapOf("path" to ":core")))
    runtimeOnly(libs.slf4j.nop)
    testImplementation(libs.ktor.mock)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)

    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.tv.material)

    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.hls)
    implementation(libs.androidx.media3.datasource.okhttp)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.session)

    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    implementation(libs.kotlinx.coroutines.android)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.compose.test.junit4)
    androidTestImplementation(libs.ktor.mock)
    debugImplementation(libs.androidx.compose.test.manifest)
    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
}

// Android unit tests need the same JDK as core, independently of the IDE/Gradle daemon JDK.
val testJavaToolchains = extensions.getByType<org.gradle.jvm.toolchain.JavaToolchainService>()
tasks.withType<Test>().configureEach {
    javaLauncher.set(testJavaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
}

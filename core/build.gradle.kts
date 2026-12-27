import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.DEBUG

plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
}

val generateSharedConfig = tasks.register("generateSharedConfig") {
    val files = mapOf(
        "catalogRulesJson" to "catalog-rules.json",
        "seasonsJson" to "seasons.json",
        "hlsHeuristicsJson" to "hls-heuristics.json",
        "danmakuSelectionJson" to "danmaku-selection.json",
        "networkTimeoutsJson" to "network-timeouts.json",
        "doubanCategoriesJson" to "douban-categories.json",
        "productDefaultsJson" to "product-defaults.json",
    ).mapValues { project.file("../shared/${it.value}") }
    val output = layout.buildDirectory.file("generated/shared/SharedConfig.kt")
    inputs.files(files.values)
    outputs.file(output)
    doLast {
        output.get().asFile.apply {
            parentFile.mkdirs()
            fun literal(text: String) = buildString {
                append('"')
                for (c in text) when (c) {
                    '\\' -> append("\\\\"); '"' -> append("\\\""); '\n' -> append("\\n")
                    '\r' -> append("\\r"); '\t' -> append("\\t"); '$' -> append("\\$")
                    else -> if (c.isISOControl()) append("\\u${c.code.toString(16).padStart(4, '0')}") else append(c)
                }
                append('"')
            }
            writeText("package art.anjing.tigertv.shared\n" + files.entries.joinToString("\n", postfix = "\n") { (name, file) ->
                "internal const val $name = ${literal(file.readText().trim())}"
            })
        }
    }
}
val androidBuild = providers.gradleProperty("android").orNull == "true"
if (androidBuild) {
    layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("core"))
    apply(plugin = "com.android.kotlin.multiplatform.library")
}
kotlin {
    jvm()
    jvmToolchain(21)
    if (androidBuild) {
        extensions.configure<com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget> {
            namespace = "art.anjing.tigertv.core"
            compileSdk {
                version = release(37) { minorApiLevel = 2 }
            }
            minSdk = 34
            withHostTest {}
        }
    } else {
        macosArm64 {
            binaries.getTest(DEBUG).apply {
                debuggable = false
                optimized = true
                freeCompilerArgs += "-Xadd-light-debug=disable"
            }
        }
        linuxX64()
        linuxArm64()
    }
    applyDefaultHierarchyTemplate()
    sourceSets {
        commonMain { kotlin.srcDir(generateSharedConfig.map { layout.buildDirectory.dir("generated/shared").get() }) }
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.serialization.json)
            api(libs.ktor.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.mock)
        }
        jvmTest.dependencies { runtimeOnly(libs.slf4j.nop) }
        val jvmAndAndroidMain = create("jvmAndAndroidMain") {
            dependsOn(commonMain.get())
            dependencies { implementation(libs.ktor.okhttp) }
        }
        jvmMain { dependsOn(jvmAndAndroidMain) }
        if (androidBuild) {
            getByName("androidMain").dependsOn(jvmAndAndroidMain)
            getByName("androidHostTest").dependencies { runtimeOnly(libs.slf4j.nop) }
        } else {
            getByName("linuxMain").dependencies { implementation(libs.ktor.curl) }
            getByName("macosArm64Main").dependencies { implementation(libs.ktor.darwin) }
        }
    }
}

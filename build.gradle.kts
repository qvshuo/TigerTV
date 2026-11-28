plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.android.kmp) apply false
}
val releaseVersion = libs.versions.tigertv.get()
allprojects { version = releaseVersion }

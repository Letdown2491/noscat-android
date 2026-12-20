// Top-level Gradle config. Plugin versions live here so the module files
// stay clean. The Android plugin brings Kotlin support itself (from 9.0),
// with the Kotlin version named here.
buildscript {
    dependencies {
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.5.0")
    }
}
plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
}

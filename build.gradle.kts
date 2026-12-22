buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        // Code On The Go / AGP 9.3.1 uses the Kotlin 2.3.21 compiler supplied here.
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.3.21")
    }
}

plugins {
    id("com.android.application") version "9.3.1" apply false
    id("com.android.library") version "9.3.1" apply false
    // Compose still needs its compiler plugin; AGP 9 supplies Android Kotlin support itself.
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.21" apply false
}

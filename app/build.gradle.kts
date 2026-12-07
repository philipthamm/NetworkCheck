plugins {
    id("com.android.application") version "8.9.2"
    id("org.jetbrains.kotlin.android") version "2.1.20"
}

android {
    namespace = "com.philipthamm.networkcheck"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.philipthamm.networkcheck"
        minSdk = 34
        targetSdk = 34
        versionCode = 10
        versionName = "1.6.0"
    }

    buildFeatures.buildConfig = true

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("dnsjava:dnsjava:3.7.1")
    testImplementation("junit:junit:4.13.2")
}

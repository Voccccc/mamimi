import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.mamimi.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.mamimi.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 3
        versionName = "0.3.0"
        ndk {
            // The bundled JPEG XL JNI decoder is built for arm64 (Galaxy S26 Ultra etc.).
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
}

// JVM tests load the host build of native/jxl (mamimi_jxl.dll on Windows, .so on Linux/macOS)
// so the real JPEG XL decoder is exercised by the same JxlNative bridge as on Android.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    val hostLibDir = rootProject.file("native/jxl/target/release")
    systemProperty("java.library.path", hostLibDir.absolutePath)
    maxHeapSize = "2g"
    providers.gradleProperty("mamimi.s26").orNull?.let { systemProperty("mamimi.s26", it) }
    providers.gradleProperty("mamimi.f828").orNull?.let {
        systemProperty("mamimi.f828", it)
    }
    providers.gradleProperty("mamimi.r1standard").orNull?.let {
        systemProperty("mamimi.r1standard", it)
    }
    providers.gradleProperty("mamimi.expertraw50").orNull?.let {
        systemProperty("mamimi.expertraw50", it)
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xjvm-default=all")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")

    implementation(platform("androidx.compose:compose-bom:2025.11.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
}

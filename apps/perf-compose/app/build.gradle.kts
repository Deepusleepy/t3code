plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.android")
  id("org.jetbrains.kotlin.plugin.compose")
}

android {
  namespace = "t3.perf.compose"
  compileSdk = 36
  defaultConfig {
    applicationId = "t3.perf.compose"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "0.1-spike"
    // The benchmark emulator is x86_64; -Pperf.allAbis also builds arm64-v8a.
    ndk { abiFilters += if (project.hasProperty("perf.allAbis")) listOf("x86_64", "arm64-v8a") else listOf("x86_64") }
    externalNativeBuild { cmake { arguments += listOf("-DANDROID_STL=c++_shared") } }
  }
  buildFeatures { compose = true; prefab = true; buildConfig = true }
  externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
  signingConfigs {
    // The spike is never distributed; release builds are signed with the public debug key so
    // they install on the benchmark emulator.
    create("bench") {
      storeFile = file("debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }
  buildTypes {
    getByName("release") {
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      signingConfig = signingConfigs.getByName("bench")
    }
    getByName("debug") { signingConfig = signingConfigs.getByName("bench") }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
  packaging { resources { excludes += setOf("META-INF/*.kotlin_module", "META-INF/versions/**") } }
}

dependencies {
  implementation(project(":core"))
  val compose = "1.10.6"
  implementation("androidx.compose.runtime:runtime:$compose")
  implementation("androidx.compose.ui:ui:$compose")
  implementation("androidx.compose.foundation:foundation:$compose")
  implementation("androidx.activity:activity-compose:1.10.1")
  implementation("androidx.profileinstaller:profileinstaller:1.4.1")
  // Headless Hermes spike: the same Hermes build React Native 0.88.1 ships (hermes-compiler 260318099.0.5).
  implementation("com.facebook.hermes:hermes-android:260318099.0.5")
  implementation("com.facebook.fbjni:fbjni:0.7.0")
}

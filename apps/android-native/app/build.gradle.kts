plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.android")
  id("org.jetbrains.kotlin.plugin.compose")
}

android {
  namespace = "dev.deepu.fast.app"
  compileSdk = 36
  defaultConfig {
    applicationId = "dev.deepu.fast"
    minSdk = 28
    targetSdk = 36
    versionCode = 1
    versionName = "0.1.0"
  }
  buildFeatures { compose = true }
  buildTypes {
    getByName("release") {
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      signingConfig = signingConfigs.getByName("debug")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
  packaging { resources { excludes += setOf("META-INF/*.kotlin_module", "META-INF/versions/**", "META-INF/*.version") } }
}

dependencies {
  implementation(project(":core"))
  implementation("androidx.sqlite:sqlite-framework:2.5.2")
  implementation("androidx.activity:activity-compose:1.10.1")
  implementation("androidx.compose.foundation:foundation:1.10.6")
  implementation("androidx.compose.ui:ui:1.10.6")
  implementation("androidx.profileinstaller:profileinstaller:1.4.1")
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}

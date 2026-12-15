plugins {
  id("com.android.test")
  id("org.jetbrains.kotlin.android")
  id("androidx.baselineprofile")
}

android {
  namespace = "dev.deepu.fast.baselineprofile"
  compileSdk = 36

  defaultConfig {
    minSdk = 30
    targetSdk = 36
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    testInstrumentationRunnerArguments["client"] = providers.gradleProperty("fastClient").orElse("fake").get()
    providers.gradleProperty("baseline.pairingUrl").orNull?.let {
      testInstrumentationRunnerArguments["pairingUrl"] = it
    }
    providers.gradleProperty("baseline.threadUri").orNull?.let {
      testInstrumentationRunnerArguments["threadUri"] = it
    }
    providers.gradleProperty("baseline.streamThreadUri").orNull?.let {
      testInstrumentationRunnerArguments["streamThreadUri"] = it
    }
    providers.gradleProperty("baseline.streamControlUrl").orNull?.let {
      testInstrumentationRunnerArguments["streamControlUrl"] = it
    }
  }

  targetProjectPath = ":app"

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
}

baselineProfile {
  useConnectedDevices = true
}

dependencies {
  implementation("androidx.test.ext:junit:1.2.1")
  implementation("androidx.test.uiautomator:uiautomator:2.3.0")
  implementation("androidx.benchmark:benchmark-macro-junit4:1.4.1")
}

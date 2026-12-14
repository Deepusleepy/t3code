plugins {
  id("org.jetbrains.kotlin.multiplatform")
  id("org.jetbrains.kotlin.plugin.serialization")
}

kotlin {
  jvmToolchain(17)
  jvm()
  sourceSets {
    commonMain.dependencies {
      implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
      implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
      api("androidx.sqlite:sqlite:2.5.2")
    }
    jvmMain.dependencies {
      implementation("com.squareup.okhttp3:okhttp:4.12.0")
    }
    jvmTest.dependencies {
      implementation(kotlin("test"))
      implementation("androidx.sqlite:sqlite-bundled:2.5.2")
      implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    }
  }
}

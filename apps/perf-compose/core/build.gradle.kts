plugins { id("org.jetbrains.kotlin.jvm") }

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
  api("com.squareup.okhttp3:okhttp:4.12.0")
  api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
  api("org.commonmark:commonmark:0.24.0")
  api("org.commonmark:commonmark-ext-gfm-strikethrough:0.24.0")
  testImplementation(kotlin("test"))
}

tasks.test {
  useJUnitPlatform()
  // Live tests run only when a dev server pairing URL is given.
  System.getenv("T3_PAIRING_URL")?.let { environment("T3_PAIRING_URL", it) }
  System.getenv("T3_CONTROL")?.let { environment("T3_CONTROL", it) }
  System.getenv("T3_BOUNDED")?.let { environment("T3_BOUNDED", it) }
  outputs.upToDateWhen { false }
  testLogging { showStandardStreams = true; events("passed", "failed") }
}

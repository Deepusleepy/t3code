plugins {
  id("org.jetbrains.kotlin.multiplatform")
}

kotlin {
  jvmToolchain(17)
  jvm()
  iosArm64()
  sourceSets {
    commonMain.dependencies {
      implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
      api("androidx.sqlite:sqlite:2.5.2")
    }
    jvmMain.dependencies {
      implementation("com.squareup.okhttp3:okhttp:4.12.0")
    }
    commonTest.dependencies {
      implementation(kotlin("test"))
      implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
      implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    }
    jvmTest.dependencies {
      implementation("androidx.sqlite:sqlite-bundled:2.5.2")
      implementation(project(":fakehost"))
    }
  }
}

tasks.withType<Test>().configureEach {
  val liveServer = providers.gradleProperty("liveServer")
  if (liveServer.isPresent) {
    systemProperty("fast.liveServer", liveServer.get())
    systemProperty("fast.liveTemplate", providers.gradleProperty("liveTemplate").getOrElse(""))
    outputs.upToDateWhen { false }
  } else {
    filter.excludeTestsMatching("*LiveServerTest")
  }
  val syncBench = providers.gradleProperty("syncBench")
  if (syncBench.isPresent) {
    systemProperty("fast.benchRounds", providers.gradleProperty("benchRounds").getOrElse("1"))
    outputs.upToDateWhen { false }
  } else {
    filter.excludeTestsMatching("*SyncBenchmarkTest")
  }
  if (providers.gradleProperty("bench").isPresent) {
    systemProperty("fast.benchRounds", providers.gradleProperty("benchRounds").getOrElse("1"))
    systemProperty("fast.benchSlow", providers.gradleProperty("benchSlow").getOrElse("false"))
    outputs.upToDateWhen { false }
  } else {
    filter.excludeTestsMatching("*PerfTest")
    filter.excludeTestsMatching("*BaselineTest")
    filter.excludeTestsMatching("*BenchTest")
    filter.excludeTestsMatching("*BudgetTest")
  }
}

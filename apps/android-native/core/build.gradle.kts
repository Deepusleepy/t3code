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
}

val benches = listOf("*PerfTest", "*BenchTest", "*BudgetTest")
val benchesOverSeededHost = listOf("*TimeToCurrentBenchTest", "*ReconnectBenchTest", "*ProofBenchTest", "*AheadBenchTest")

tasks.named<Test>("jvmTest") {
  maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(2)
  benches.forEach(filter::excludeTestsMatching)
}

fun registerBench(name: String, what: String, select: TestFilter.() -> Unit) =
  tasks.register<Test>(name) {
    group = "verification"
    description = what
    val tests = kotlin.jvm().compilations.getByName("test")
    testClassesDirs = tests.output.classesDirs
    classpath = tests.output.allOutputs + tests.runtimeDependencyFiles!!
    filter.select()
    systemProperty("fast.benchRounds", providers.gradleProperty("benchRounds").getOrElse("1"))
    systemProperty("fast.benchSlow", providers.gradleProperty("benchSlow").getOrElse("false"))
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
  }

registerBench("hostBench", "Benches over a seeded host. They mostly wait and gate on counts, so they can run beside other work.") {
  benchesOverSeededHost.forEach(::includeTestsMatching)
}.configure {
  if (providers.gradleProperty("benchParallel").orNull == "true") {
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
  }
}
registerBench("timedBench", "Benches with time and memory limits. Run them alone.") {
  benches.forEach(::includeTestsMatching)
  benchesOverSeededHost.forEach(::excludeTestsMatching)
}

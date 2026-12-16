plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.android")
  id("org.jetbrains.kotlin.plugin.compose")
  id("androidx.baselineprofile")
}

val defaultClient = providers.gradleProperty("fastClient").orElse("fake").get()
if (defaultClient != "real" && defaultClient != "fake") {
  throw GradleException("-PfastClient must be real or fake, not \"$defaultClient\".")
}
val launchAutomation = providers.gradleProperty("launchAutomation").orNull == "true"
val benchBuild = providers.gradleProperty("benchBuild").orNull == "true"
val composeMetrics = providers.gradleProperty("composeMetrics").isPresent
val releaseBlocked = (defaultClient == "fake" || launchAutomation) && !benchBuild

android {
  namespace = "dev.deepu.fast.app"
  compileSdk = 36
  defaultConfig {
    applicationId = "dev.deepu.fast"
    minSdk = 30
    targetSdk = 36
    versionCode = 1
    versionName = "0.1.0"
    buildConfigField("String", "DEFAULT_CLIENT", "\"$defaultClient\"")
    buildConfigField("boolean", "LAUNCH_AUTOMATION", (defaultClient == "fake" || launchAutomation).toString())
    buildConfigField("boolean", "BENCH_BUILD", benchBuild.toString())
  }
  sourceSets.getByName("main").kotlin.srcDir(if (defaultClient == "fake") "src/fake/kotlin" else "src/nofake/kotlin")
  buildFeatures {
    compose = true
    buildConfig = true
  }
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
  testOptions {
    unitTests.isIncludeAndroidResources = true
  }
  kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
  androidResources {
    localeFilters += listOf("en")
  }
  packaging {
    resources {
      excludes += setOf(
        "META-INF/*.kotlin_module",
        "META-INF/versions/**",
        "META-INF/*.version",
        "META-INF/androidx/**",
        "META-INF/LICENSE*",
        "META-INF/NOTICE*",
        "kotlin/*.kotlin_builtins",
        "kotlin/**/*.kotlin_builtins",
        "kotlin-tooling-metadata.json",
        "DebugProbesKt.bin",
        "okhttp3/internal/publicsuffix/NOTICE",
      )
    }
  }
}

val checkReleaseClient =
  tasks.register("checkReleaseClient") {
    val blocked = releaseBlocked
    doLast {
      if (blocked) {
        throw GradleException(
          "Release builds must use -PfastClient=real without -PlaunchAutomation. Pass -PbenchBuild=true for a benchmark build."
        )
      }
    }
  }

val verifyReleaseHasNoFakeHost =
  tasks.register("verifyReleaseHasNoFakeHost") {
    val bench = benchBuild
    val root = configurations.named("releaseRuntimeClasspath").flatMap { it.incoming.resolutionResult.rootComponent }
    doLast {
      val seen = HashSet<org.gradle.api.artifacts.component.ComponentIdentifier>()
      val queue = ArrayDeque(listOf(root.get()))
      var fakeHost = false
      while (queue.isNotEmpty()) {
        val component = queue.removeFirst()
        if (!seen.add(component.id)) continue
        if ((component.id as? ProjectComponentIdentifier)?.projectPath == ":fakehost") fakeHost = true
        component.dependencies.filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>().forEach { queue.add(it.selected) }
      }
      if (fakeHost && !bench) throw GradleException("A release build must not contain :fakehost unless it is a benchmark build (-PbenchBuild=true).")
    }
  }

tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(checkReleaseClient, verifyReleaseHasNoFakeHost) }

abstract class VerifyNoPerfMarksTask : DefaultTask() {
  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val mapping: RegularFileProperty

  @get:OutputFile
  abstract val reportFile: RegularFileProperty

  @TaskAction
  fun verify() {
    val hits = mapping.get().asFile.useLines { lines -> lines.filter { "PerfMarks" in it }.take(10).toList() }
    reportFile.get().asFile.apply { parentFile.mkdirs() }.writeText("perfMarksLines=${hits.size}\n")
    if (hits.isNotEmpty()) {
      throw GradleException("PerfMarks survived R8 in a shipping release build:\n  ${hits.joinToString("\n  ")}")
    }
  }
}

val verifyReleaseHasNoPerfMarks =
  tasks.register<VerifyNoPerfMarksTask>("verifyReleaseHasNoPerfMarks") {
    val bench = benchBuild
    onlyIf("PerfMarks ship only in benchmark builds") { !bench }
    reportFile.set(layout.buildDirectory.file("intermediates/perf_marks_verify/release.txt"))
  }

androidComponents {
  onVariants(selector().withBuildType("release")) { variant ->
    verifyReleaseHasNoPerfMarks.configure {
      mapping.set(variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.OBFUSCATION_MAPPING_FILE))
    }
  }
}

tasks.matching { it.name == "assembleRelease" }.configureEach { dependsOn(verifyReleaseHasNoPerfMarks) }

abstract class VerifyBaselineProfileTask : DefaultTask() {
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val sourceProfiles: ConfigurableFileCollection

  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val expandedProfile: RegularFileProperty

  @get:OutputFile
  abstract val reportFile: RegularFileProperty

  private fun globToRegex(pattern: String): Regex {
    val out = StringBuilder(pattern.length + 16).append('^')
    var i = 0
    while (i < pattern.length) {
      if (i + 1 < pattern.length && pattern[i] == '*' && pattern[i + 1] == '*') {
        out.append(".*")
        i += 2
      } else if (pattern[i] == '*') {
        out.append("[^/;]*")
        i++
      } else {
        out.append(Regex.escape(pattern[i].toString()))
        i++
      }
    }
    return Regex(out.append('$').toString())
  }

  @TaskAction
  fun verify() {
    val expandedLines = expandedProfile.get().asFile.readLines().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }
    val expandedClasses = HashSet<String>(expandedLines.size)
    val expandedMethods = HashSet<String>(expandedLines.size)
    for (line in expandedLines) {
      if ("->" in line) {
        val descStart = line.indexOf('L')
        if (descStart >= 0) expandedMethods.add(line.substring(descStart))
      } else if (line.startsWith("L")) {
        expandedClasses.add(line)
      }
    }
    var checkedRules = 0
    val deadRules = ArrayList<String>()
    for (file in sourceProfiles.files) {
      if (!file.exists()) continue
      for (raw in file.readLines()) {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) continue
        checkedRules++
        val isMethod = "->" in line
        val descriptor = if (isMethod) line.substring(line.indexOf('L')) else line
        val pool = if (isMethod) expandedMethods else expandedClasses
        val matched =
          if ('*' !in descriptor) {
            descriptor in pool
          } else {
            val regex = globToRegex(descriptor)
            pool.any(regex::matches)
          }
        if (!matched) deadRules.add("${file.name}: $line")
      }
    }
    if (checkedRules == 0) {
      throw GradleException("No baseline profile rules found in ${sourceProfiles.files.map { it.path }}.")
    }
    val report = reportFile.get().asFile
    report.parentFile.mkdirs()
    report.writeText("checked=$checkedRules dead=${deadRules.size}\n")
    if (deadRules.isNotEmpty()) {
      val preview = deadRules.take(25).joinToString("\n  ")
      val suffix = if (deadRules.size > 25) "\n  ... +${deadRules.size - 25} more" else ""
      throw GradleException("${deadRules.size} of $checkedRules baseline profile rules expanded to 0 methods or classes:\n  $preview$suffix")
    }
  }
}

val verifyReleaseBaselineProfile =
  tasks.register<VerifyBaselineProfileTask>("verifyReleaseBaselineProfile") {
    dependsOn("expandReleaseArtProfileWildcards")
    sourceProfiles.from(
      layout.projectDirectory.file("src/main/baseline-prof.txt"),
      layout.projectDirectory.file("src/main/generated/baselineProfiles/baseline-prof.txt"),
      layout.projectDirectory.file("src/release/generated/baselineProfiles/baseline-prof.txt"),
    )
    expandedProfile.set(
      layout.buildDirectory.file("intermediates/r8_art_profile/release/expandReleaseArtProfileWildcards/baseline-prof.txt")
    )
    reportFile.set(layout.buildDirectory.file("intermediates/baseline_profile_verify/release.txt"))
  }

tasks.matching { it.name == "compileReleaseArtProfile" }.configureEach {
  dependsOn(verifyReleaseBaselineProfile)
}

baselineProfile {
  automaticGenerationDuringBuild = false
  saveInSrc = true
  mergeIntoMain = true
  dexLayoutOptimization = false
  filter {
    exclude("dev.deepu.fast.core.fakehost.**")
    exclude("dev.deepu.fast.app.PairedBeforeReady")
    exclude("dev.deepu.fast.app.CoreFactoryKt")
  }
}

composeCompiler {
  stabilityConfigurationFiles.add(layout.projectDirectory.file("compose-stability.conf"))
  if (composeMetrics) {
    val outDir = layout.buildDirectory.dir("compose_compiler")
    metricsDestination.set(outDir)
    reportsDestination.set(outDir)
  }
}

if (composeMetrics) {
  tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    incremental = false
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
  }
}

dependencies {
  implementation(project(":core"))
  if (defaultClient == "fake") implementation(project(":fakehost"))
  implementation("androidx.sqlite:sqlite-framework:2.5.2")
  implementation("androidx.activity:activity-compose:1.10.1")
  implementation("androidx.compose.foundation:foundation:1.10.6")
  implementation("androidx.compose.ui:ui:1.10.6")
  implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
  implementation("androidx.profileinstaller:profileinstaller:1.4.1")
  baselineProfile(project(":baselineprofile"))
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
  implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
  testImplementation(kotlin("test"))
  testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
  testImplementation("junit:junit:4.13.2")
  testImplementation("org.robolectric:robolectric:4.14.1")
  testImplementation("androidx.compose.ui:ui-test-junit4:1.10.6")
  debugImplementation("androidx.compose.ui:ui-test-manifest:1.10.6")
}

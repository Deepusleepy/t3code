import com.android.build.api.artifact.ScopedArtifact
import com.android.build.api.variant.ScopedArtifacts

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
    manifestPlaceholders["traceable"] = benchBuild.toString()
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
    unitTests.all {
      it.maxParallelForks = 2
    }
  }
  kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
  androidResources {
    localeFilters += listOf("en")
  }
  packaging {
    jniLibs {
      excludes += "**/libandroidx.graphics.path.so"
    }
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
        "okhttp3/internal/publicsuffix/**",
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

val verifyReleaseHasNoPerfMarks =
  tasks.register<VerifyNoPerfMarksTask>("verifyReleaseHasNoPerfMarks") {
    val bench = benchBuild
    onlyIf("PerfMarks ship only in benchmark builds") { !bench }
    reportFile.set(layout.buildDirectory.file("intermediates/perf_marks_verify/release.txt"))
  }

tasks.matching { it.name == "assembleRelease" }.configureEach { dependsOn(verifyReleaseHasNoPerfMarks) }

val verifyReleaseStartDex =
  tasks.register<VerifyStartDexTask>("verifyReleaseStartDex") {
    val bench = benchBuild
    onlyIf("The limit is for shipping builds") { !bench }
    maxBytes.set(2_100_000)
    reportFile.set(layout.buildDirectory.file("intermediates/start_dex_verify/release.txt"))
  }

fun VerifyBaselineProfileTask.profileSources() =
  sourceProfiles.from(
    layout.projectDirectory.file("src/main/baseline-prof.txt"),
    layout.projectDirectory.file("src/main/generated/baselineProfiles/baseline-prof.txt"),
    layout.projectDirectory.file("src/main/generated/baselineProfiles/startup-prof.txt"),
    layout.projectDirectory.file("src/release/generated/baselineProfiles/baseline-prof.txt"),
    layout.projectDirectory.file("src/release/generated/baselineProfiles/startup-prof.txt"),
  )

val verifyReleaseBaselineProfile =
  tasks.register<VerifyBaselineProfileTask>("verifyReleaseBaselineProfile") {
    profileSources()
    prune.set(false)
    bootClasspath.set(androidComponents.sdkComponents.bootClasspath)
    reportFile.set(layout.buildDirectory.file("intermediates/baseline_profile_verify/release.txt"))
  }

val pruneReleaseBaselineProfile =
  tasks.register<VerifyBaselineProfileTask>("pruneReleaseBaselineProfile") {
    profileSources()
    prune.set(true)
    bootClasspath.set(androidComponents.sdkComponents.bootClasspath)
    reportFile.set(layout.buildDirectory.file("intermediates/baseline_profile_verify/release-pruned.txt"))
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
  }

androidComponents {
  onVariants(selector().withBuildType("release")) { variant ->
    verifyReleaseHasNoPerfMarks.configure {
      mapping.set(variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.OBFUSCATION_MAPPING_FILE))
    }
    verifyReleaseStartDex.configure { apks.set(variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.APK)) }
    for (task in listOf(verifyReleaseBaselineProfile, pruneReleaseBaselineProfile)) {
      variant.artifacts
        .forScope(ScopedArtifacts.Scope.ALL)
        .use(task)
        .toGet(ScopedArtifact.CLASSES, VerifyBaselineProfileTask::programJars, VerifyBaselineProfileTask::programDirs)
    }
  }
}

val licensePoms =
  configurations.create("licensePoms") {
    isCanBeConsumed = false
    isTransitive = false
  }

val writeLicenses =
  tasks.register<LicensesTask>("writeLicenses") {
    poms.set(licensePoms.incoming.artifacts.resolvedArtifacts.map(::locatedModules))
    pomFiles.from(licensePoms)
    licensedByParentPom.put("com.google.guava:listenablefuture", "The Apache Software License, Version 2.0\nhttp://www.apache.org/licenses/LICENSE-2.0.txt")
    licensedByParentPom.put("com.google.zxing:core", "The Apache Software License, Version 2.0\nhttp://www.apache.org/licenses/LICENSE-2.0.txt")
    appName.set("T3 Code")
    appLicense.set(rootProject.layout.projectDirectory.file("../../LICENSE"))
    appLicenseName.set("MIT")
    outputDir.set(layout.buildDirectory.dir("generated/licenses"))
  }

androidComponents {
  onVariants(selector().withBuildType("release")) { variant ->
    val shipped =
      variant.runtimeConfiguration.incoming.artifactView {
        componentFilter { it is org.gradle.api.artifacts.component.ModuleComponentIdentifier }
        attributes { attribute(Attribute.of("artifactType", String::class.java), "android-java-res") }
      }.artifacts
    val coordinates = shipped.resolvedArtifacts.map(::pomCoordinates)
    licensePoms.dependencies.addAllLater(coordinates.map { all -> all.map(project.dependencies::create) })
    writeLicenses.configure {
      libraries.set(shipped.resolvedArtifacts.map(::locatedModules))
      libraryCoordinates.set(shipped.resolvedArtifacts.map(::sortedCoordinates))
      libraryFiles.from(shipped.artifactFiles)
    }
  }
  onVariants { variant -> variant.sources.assets?.addGeneratedSourceDirectory(writeLicenses, LicensesTask::outputDir) }
}

val generatedBaselineProfile = layout.projectDirectory.file("src/main/generated/baselineProfiles/baseline-prof.txt")
val generatedStartupProfile = layout.projectDirectory.file("src/main/generated/baselineProfiles/startup-prof.txt")

val renameBaselineProfileInternalsToRelease =
  tasks.register("renameBaselineProfileInternalsToRelease") {
    val profiles = listOf(generatedBaselineProfile.asFile, generatedStartupProfile.asFile)
    doLast {
      for (profile in profiles) {
        if (profile.isFile) profile.writeText(profile.readText().replace("\$app_nonMinifiedRelease", "\$app_release"))
      }
    }
  }

tasks.matching { it.name == "generateBaselineProfile" }.configureEach {
  finalizedBy(renameBaselineProfileInternalsToRelease)
}

tasks.matching { it.name == "compileReleaseArtProfile" }.configureEach {
  dependsOn(verifyReleaseBaselineProfile)
}

baselineProfile {
  automaticGenerationDuringBuild = false
  saveInSrc = true
  mergeIntoMain = true
  dexLayoutOptimization = true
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
  implementation("com.google.zxing:core:3.5.3")
  testImplementation(kotlin("test"))
  testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
  testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
  testImplementation("junit:junit:4.13.2")
  testImplementation("org.robolectric:robolectric:4.14.1")
  testImplementation("androidx.compose.ui:ui-test-junit4:1.10.6")
  debugImplementation("androidx.compose.ui:ui-test-manifest:1.10.6")
}

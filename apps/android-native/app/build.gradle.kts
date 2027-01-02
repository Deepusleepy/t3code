import com.android.build.api.artifact.ScopedArtifact
import com.android.build.api.variant.ScopedArtifacts
import java.util.zip.ZipFile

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
val betaBuild = providers.gradleProperty("fastBeta").orNull == "true"
val unsignedRelease = providers.gradleProperty("fastUnsigned").orNull == "true"
val benchBuild = providers.gradleProperty("benchBuild").orNull == "true"
val composeMetrics = providers.gradleProperty("composeMetrics").isPresent
val releaseBlocked = (defaultClient == "fake" || launchAutomation) && !benchBuild

val verifyBeta5Acceptance = providers.gradleProperty("verifyBeta5Acceptance").getOrElse("true")
for (module in listOf(project, project(":core"))) {
  module.tasks.withType<Test>().configureEach {
    systemProperty("fast.verifyBeta5Acceptance", verifyBeta5Acceptance)
  }
}

android {
  namespace = "dev.deepu.fast.app"
  compileSdk = 36
  defaultConfig {
    applicationId = providers.gradleProperty("fastAppId").orNull ?: if (betaBuild) "dev.deepu.fast.beta" else "dev.deepu.fast"
    minSdk = 30
    targetSdk = 36
    versionCode = providers.gradleProperty("fastVersionCode").orNull?.toInt() ?: if (betaBuild) 8 else 1
    versionName = providers.gradleProperty("fastVersionName").orNull ?: if (betaBuild) "0.1.0-beta.7" else "0.1.0"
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
      signingConfig = if (unsignedRelease) null else signingConfigs.getByName("debug")
      vcsInfo {
        include = false
      }
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  testOptions {
    unitTests.isIncludeAndroidResources = true
    unitTests.all {
      it.maxHeapSize = "2g"
      it.maxParallelForks =
        providers.gradleProperty("appTestForks").orNull?.toIntOrNull()
          ?: (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
      it.forkEvery = 100
      it.inputs.dir(layout.projectDirectory.dir("src/main/kotlin")).withPathSensitivity(PathSensitivity.RELATIVE)
      it.inputs.dir(layout.projectDirectory.dir("src/debug/kotlin")).withPathSensitivity(PathSensitivity.RELATIVE)
      it.inputs.dir(layout.projectDirectory.dir("../core/src/commonMain/kotlin")).withPathSensitivity(PathSensitivity.RELATIVE)
      val captureShots = providers.gradleProperty("fastCaptureShots").orNull == "true"
      val shotKeys = listOf("SHOTS", "KIT_SHOTS", "PICKER_SHOTS", "PALETTE_SHOTS")
      val explicitShots = shotKeys.mapNotNull { key -> providers.environmentVariable(key).orNull?.let { value -> key to value } }
      if (captureShots || explicitShots.isNotEmpty()) {
        val shots = layout.buildDirectory.dir("outputs/test-screenshots").get().asFile
        for (key in shotKeys) {
          val value = providers.environmentVariable(key).orNull ?: if (captureShots) shots.absolutePath else null
          if (value != null) it.environment(key, value)
        }
        if (captureShots) it.doFirst { shots.mkdirs() }
        it.outputs.cacheIf { false }
      }
    }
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

val verifyReleaseStartDex =
  tasks.register<VerifyStartDexTask>("verifyReleaseStartDex") {
    val bench = benchBuild
    onlyIf("The limit is for shipping builds") { !bench }
    maxBytes.set(2_100_000)
    maxTotalDexBytes.set(7_200_000)
    reportFile.set(layout.buildDirectory.file("intermediates/start_dex_verify/release.txt"))
  }

val verifyReleaseHasNoVerificationHarness = tasks.register("verifyReleaseHasNoVerificationHarness")

val verifyReleaseApkSize =
  tasks.register("verifyReleaseApkSize") {
    val bench = benchBuild
    onlyIf("The limit is for shipping builds") { !bench }
  }

tasks.matching { it.name == "assembleRelease" }.configureEach {
  dependsOn(verifyReleaseHasNoPerfMarks, verifyReleaseStartDex, verifyReleaseApkSize, verifyReleaseHasNoVerificationHarness)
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
  beforeVariants(selector().withBuildType("release")) { variantBuilder ->
    variantBuilder.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.enable = false
  }
  onVariants(selector().withBuildType("release")) { variant ->
    variant.packaging.dex.useLegacyPackaging.set(true)
    variant.androidResources.noCompress.add("classes.dex")
    val stripDataClassToString = tasks.register<StripDataClassToStringTask>("strip${variant.name.replaceFirstChar(Char::uppercase)}DataClassToString")
    variant.artifacts
      .forScope(ScopedArtifacts.Scope.ALL)
      .use(stripDataClassToString)
      .toTransform(
        ScopedArtifact.CLASSES,
        StripDataClassToStringTask::allJars,
        StripDataClassToStringTask::allDirs,
        StripDataClassToStringTask::output,
      )

    verifyReleaseHasNoPerfMarks.configure {
      mapping.set(variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.OBFUSCATION_MAPPING_FILE))
    }
    val releaseApks = variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.APK)
    verifyReleaseStartDex.configure { apks.set(releaseApks) }
    verifyReleaseHasNoVerificationHarness.configure {
      val mapping = variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.OBFUSCATION_MAPPING_FILE)
      val report = layout.buildDirectory.file("intermediates/verification_harness_verify/release.txt")
      inputs.file(mapping).withPathSensitivity(PathSensitivity.NONE)
      inputs.dir(releaseApks).withPathSensitivity(PathSensitivity.RELATIVE)
      outputs.file(report)
      outputs.cacheIf { true }
      doLast {
        val namespace = "dev.deepu.fast.app.verification"
        val leaked = mapping.get().asFile.useLines { lines -> lines.firstOrNull { namespace in it } }
        check(leaked == null) { "Verification code reached R8: $leaked" }
        val apks = releaseApks.get().asFile.walk().filter { it.extension == "apk" }.toList()
        check(apks.isNotEmpty()) { "No release APK to inspect" }
        for (apk in apks) ZipFile(apk).use { zip ->
          val forbidden = listOf(namespace, namespace.replace('.', '/'), "sitemap", "verification_harness")
          for (entry in zip.entries()) {
            val name = entry.name.lowercase()
            check(forbidden.none { it in name } && "/verification/" !in "/$name") { "Debug resource: $name" }
            if (name.endsWith(".dex") || name == "resources.arsc") {
              val strings = zip.getInputStream(entry).use { it.readBytes() }.toString(Charsets.ISO_8859_1).replace("\u0000", "").lowercase()
              check(forbidden.none { it in strings }) { "Verification symbols in $name" }
            }
          }
        }
        report.get().asFile.apply { parentFile.mkdirs() }.writeText("verified=true\n")
      }
    }
    verifyReleaseApkSize.configure {
      val report = layout.buildDirectory.file("intermediates/apk_size_verify/release.txt")
      inputs.dir(releaseApks).withPathSensitivity(PathSensitivity.RELATIVE)
      outputs.file(report)
      outputs.cacheIf { true }
      doLast {
        val directory = releaseApks.get().asFile
        val apks = directory.walk().filter { it.isFile && it.extension == "apk" }.toList()
        if (apks.size != 1) {
          throw GradleException("Expected one release APK in $directory, found ${apks.size}: ${apks.joinToString { it.name }}")
        }
        val size = apks.single().length()
        val limit = 5_000_000L
        logger.lifecycle("Release APK: $size bytes")
        report.get().asFile.apply { parentFile.mkdirs() }.writeText("apkBytes=$size\nlimit=$limit\n")
        if (size > limit) throw GradleException("The release APK is $size bytes, over the limit of $limit.")
      }
    }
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
      moduleCoordinates.set(shipped.resolvedArtifacts.map(::moduleCoordinates))
      libraries.set(shipped.resolvedArtifacts.map(::locatedModules))
      libraryFiles.from(shipped.artifactFiles)
    }
  }
  onVariants { variant -> variant.sources.assets?.addGeneratedSourceDirectory(writeLicenses, LicensesTask::outputDir) }
}

val generatedBaselineProfile = layout.projectDirectory.file("src/main/generated/baselineProfiles/baseline-prof.txt")
val generatedStartupProfile = layout.projectDirectory.file("src/main/generated/baselineProfiles/startup-prof.txt")

object StartupProfileHygiene {
  val excludedPrefixes =
    listOf(
      "dev/deepu/fast/app/prompt/",
      "dev/deepu/fast/app/review/",
      "dev/deepu/fast/core/prompt/",
      "dev/deepu/fast/app/palette/CommandPaletteSheet",
      "dev/deepu/fast/app/palette/CommandPaletteEngine",
      "dev/deepu/fast/app/palette/TabCustomizationSheet",
      "dev/deepu/fast/app/widget/",
      "dev/deepu/fast/app/handoff/",
      "dev/deepu/fast/app/groups/",
      "dev/deepu/fast/app/git/",
      "dev/deepu/fast/app/commands/",
      "dev/deepu/fast/app/speech/",
      "dev/deepu/fast/app/sidechat/",
      "dev/deepu/fast/app/issues/",
      "dev/deepu/fast/app/schedules/",
      "dev/deepu/fast/app/access/",
      "dev/deepu/fast/app/admin/",
      "dev/deepu/fast/app/projects/",
      "dev/deepu/fast/core/palette/",
      "dev/deepu/fast/core/widget/",
      "dev/deepu/fast/core/handoff/",
      "dev/deepu/fast/core/groups/",
      "dev/deepu/fast/core/git/",
      "dev/deepu/fast/core/commands/",
      "dev/deepu/fast/core/speech/",
      "dev/deepu/fast/core/sidechat/",
      "dev/deepu/fast/core/issues/",
      "dev/deepu/fast/core/schedules/",
      "dev/deepu/fast/core/access/",
      "dev/deepu/fast/core/admin/",
      "dev/deepu/fast/core/projects/",
      "dev/deepu/fast/app/usage/",
      "dev/deepu/fast/app/pulls/",
      "dev/deepu/fast/app/cloud/",
      "dev/deepu/fast/app/terminal/",
      "dev/deepu/fast/core/usage/",
      "dev/deepu/fast/core/pulls/",
      "dev/deepu/fast/core/cloud/",
      "dev/deepu/fast/core/terminal/",
      "dev/deepu/fast/app/changes/",
      "dev/deepu/fast/app/details/",
      "dev/deepu/fast/app/files/",
      "dev/deepu/fast/app/picker/",
      "dev/deepu/fast/app/settings/",
      "dev/deepu/fast/app/thread/",
      "dev/deepu/fast/app/unsupported/",
      "dev/deepu/fast/app/pair/PairScreen",
      "dev/deepu/fast/app/pair/QrCamera",
      "dev/deepu/fast/app/pair/QrReader",
      "dev/deepu/fast/app/pair/ScanPane",
      "dev/deepu/fast/app/actions/ArchivedScreen",
      "dev/deepu/fast/app/actions/RowMenu",
      "dev/deepu/fast/app/actions/PickTime",
      "dev/deepu/fast/app/actions/ForceStop",
      "dev/deepu/fast/app/actions/SnoozeTimes",
      "dev/deepu/fast/app/newthread/NewThreadScreen",
      "dev/deepu/fast/app/inbox/InboxScreenKt\$",
      "dev/deepu/fast/app/PerfMarks",
      "dev/deepu/fast/app/data/AndroidKeyStore",
      "dev/deepu/fast/app/data/AndroidProofKeys\$load",
      "dev/deepu/fast/app/data/AndroidProofKeys\$signingKey",
      "dev/deepu/fast/app/data/AndroidProofKeys\$create",
      "dev/deepu/fast/app/data/AndroidProofKeys\$delete",
      "dev/deepu/fast/app/data/AndroidProofKeys\$clear",
      "dev/deepu/fast/app/data/SealedSecretVault\$all",
      "dev/deepu/fast/app/data/SealedSecretVault\$load",
      "dev/deepu/fast/app/data/SealedSecretVault\$read",
      "dev/deepu/fast/app/data/SealedSecretVault\$warm",
      "okhttp3/",
      "okio/",
      "dev/deepu/fast/core/net/OkHttpTransport",
      "dev/deepu/fast/core/net/NoDelaySocketFactory",
      "dev/deepu/fast/core/facts/",
      "dev/deepu/fast/core/lane/",
      "dev/deepu/fast/core/wire/FrameKeys",
      "dev/deepu/fast/core/wire/FrameSink",
      "dev/deepu/fast/core/wire/FrameSlicer",
      "dev/deepu/fast/core/wire/FrameTags",
      "dev/deepu/fast/core/wire/FramesKt",
      "dev/deepu/fast/core/wire/IsoTime",
      "dev/deepu/fast/core/wire/JsonWriter",
      "dev/deepu/fast/core/wire/KindKey",
      "dev/deepu/fast/core/wire/ProjectKeys",
      "dev/deepu/fast/core/wire/RecordReader",
      "dev/deepu/fast/core/wire/ShellItemKeys",
      "dev/deepu/fast/core/wire/ShellItemKinds",
      "dev/deepu/fast/core/wire/ShellSnapshotKeys",
      "dev/deepu/fast/core/wire/ShellStreamCodec",
      "dev/deepu/fast/core/wire/ThreadStreamCodec",
      "dev/deepu/fast/core/wire/StringPool",
      "dev/deepu/fast/core/evidence/",
      "dev/deepu/fast/core/auth/BindingKeys",
      "dev/deepu/fast/core/auth/Credential",
      "dev/deepu/fast/core/auth/Proofs",
      "dev/deepu/fast/core/auth/Pairing",
      "dev/deepu/fast/core/auth/EnvironmentHttp",
      "dev/deepu/fast/core/auth/TokenBinding",
      "dev/deepu/fast/core/auth/SessionAuthority\$Access",
      "dev/deepu/fast/core/auth/SessionAuthority\$Identity",
      "dev/deepu/fast/core/auth/SessionAuthority\$SignedRoute",
      "dev/deepu/fast/core/auth/SessionAuthority\$Verified",
      "dev/deepu/fast/core/auth/SessionAuthority\$load",
      "dev/deepu/fast/core/auth/SessionAuthority\$renew",
      "dev/deepu/fast/core/auth/SessionAuthority\$token",
      "dev/deepu/fast/core/auth/SessionAuthority\$sign",
      "dev/deepu/fast/core/engine/WireSession",
      "dev/deepu/fast/core/engine/WireConnector",
      "dev/deepu/fast/core/engine/DecodeLane",
      "dev/deepu/fast/core/engine/ConfigDigest",
      "dev/deepu/fast/core/engine/ServerInfo",
      "dev/deepu/fast/core/files/FileService",
      "dev/deepu/fast/core/files/ClosedFiles",
      "dev/deepu/fast/core/newthread/",
      "dev/deepu/fast/core/picker/",
      "dev/deepu/fast/core/setup/",
      "dev/deepu/fast/core/actions/Archived",
      "dev/deepu/fast/core/actions/LiveArchived",
      "dev/deepu/fast/core/actions/ClosedArchived",
      "dev/deepu/fast/core/actions/KeptActions",
      "dev/deepu/fast/core/actions/ThreadActions",
      "dev/deepu/fast/core/actions/SeenBatch",
      "com/google/zxing/",
      "com/google/mlkit/",
      "androidx/camera/",
      "androidx/compose/foundation/text/input/",
    )

  val excludedExactTypes =
    listOf(
      "dev/deepu/fast/core/auth/JcaProofKey",
    )

  private val rulePattern = Regex("^([HSP]*)L([^;]+);(?:->(.+))?$")

  private fun isExcluded(type: String): Boolean =
    excludedPrefixes.any(type::startsWith) ||
      excludedExactTypes.any { exact -> type == exact || type.startsWith("$exact\$") }

  data class Result(val kept: List<String>, val startupMethodCount: Int, val unrecognized: List<String>)

  fun analyze(lines: List<String>): Result {
    val startupMethodClasses = HashSet<String>()
    val postOnlyMethodClasses = HashSet<String>()
    val unrecognized = ArrayList<String>()
    val parsed =
      lines.mapNotNull { raw ->
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) return@mapNotNull null
        val match = rulePattern.matchEntire(line)
        if (match == null) {
          unrecognized.add(line)
          return@mapNotNull null
        }
        val flags = match.groupValues[1]
        val type = match.groupValues[2]
        val hasMember = match.groups[3] != null
        val isStartup = 'S' in flags
        if (isExcluded(type)) return@mapNotNull null
        if (hasMember) {
          if (isStartup) startupMethodClasses.add(type) else postOnlyMethodClasses.add(type)
        }
        Triple(line, type, hasMember to isStartup)
      }
    var startupMethods = 0
    val kept =
      parsed.mapNotNull { (line, type, meta) ->
        val (hasMember, isStartup) = meta
        if (!hasMember) {
          if (type in startupMethodClasses || type !in postOnlyMethodClasses) line else null
        } else if (isStartup) {
          startupMethods++
          line
        } else {
          null
        }
      }
    return Result(kept, startupMethods, unrecognized)
  }
}

val renameBaselineProfileInternalsToRelease =
  tasks.register("renameBaselineProfileInternalsToRelease") {
    val profiles = listOf(generatedBaselineProfile.asFile, generatedStartupProfile.asFile)
    doLast {
      for (profile in profiles) {
        if (profile.isFile) profile.writeText(profile.readText().replace("\$app_nonMinifiedRelease", "\$app_release"))
      }
    }
  }

val filterStartupProfile =
  tasks.register("filterStartupProfile") {
    val startupProfile = generatedStartupProfile.asFile
    mustRunAfter(renameBaselineProfileInternalsToRelease)
    doLast {
      if (!startupProfile.isFile) {
        throw GradleException("Missing startup profile at ${startupProfile.path}.")
      }
      val result = StartupProfileHygiene.analyze(startupProfile.readLines())
      if (result.unrecognized.isNotEmpty()) {
        throw GradleException("Unrecognized startup-prof.txt rules:\n  ${result.unrecognized.take(10).joinToString("\n  ")}")
      }
      if (result.startupMethodCount == 0) {
        throw GradleException("Refusing to write empty startup-prof.txt (0 startup method rules remained).")
      }
      val nextText = result.kept.joinToString("\n", postfix = "\n")
      if (startupProfile.readText() != nextText) startupProfile.writeText(nextText)
    }
  }

val verifyReleaseStartupProfileHygiene =
  tasks.register("verifyReleaseStartupProfileHygiene") {
    val startupProfile = generatedStartupProfile.asFile
    val report = layout.buildDirectory.file("intermediates/startup_profile_hygiene/release.txt")
    mustRunAfter(filterStartupProfile, pruneReleaseBaselineProfile)
    inputs.file(generatedStartupProfile).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.property("excludedPrefixes", StartupProfileHygiene.excludedPrefixes)
    inputs.property("excludedExactTypes", StartupProfileHygiene.excludedExactTypes)
    outputs.file(report)
    outputs.cacheIf { true }
    doLast {
      if (!startupProfile.isFile) {
        throw GradleException("Missing startup profile at ${startupProfile.path}.")
      }
      val current = startupProfile.readLines().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }
      val result = StartupProfileHygiene.analyze(current)
      val outFile = report.get().asFile
      outFile.parentFile.mkdirs()
      if (result.unrecognized.isNotEmpty()) {
        outFile.writeText("checked=${current.size} unrecognized=${result.unrecognized.size}\n" + result.unrecognized.joinToString("\n") + "\n")
        throw GradleException("Unrecognized startup-prof.txt rules:\n  ${result.unrecognized.take(10).joinToString("\n  ")}")
      }
      if (result.startupMethodCount == 0) {
        outFile.writeText("checked=${current.size} startupMethods=0\n")
        throw GradleException("startup-prof.txt contains 0 active startup method rules.")
      }
      val expectedSet = result.kept.toHashSet()
      val disallowed = current.filterNot(expectedSet::contains)
      outFile.writeText("checked=${current.size} startupMethods=${result.startupMethodCount} disallowed=${disallowed.size}\n" + disallowed.joinToString("\n") + "\n")
      if (disallowed.isNotEmpty()) {
        val preview = disallowed.take(25).joinToString("\n  ")
        val suffix = if (disallowed.size > 25) "\n  ... +${disallowed.size - 25} more in ${outFile.path}" else ""
        throw GradleException(
          "${disallowed.size} startup-prof.txt rules belong in baseline-prof.txt, not startup-prof.txt. Run ./gradlew :app:filterStartupProfile:\n  $preview$suffix"
        )
      }
    }
  }

tasks.matching { it.name == "generateBaselineProfile" }.configureEach {
  finalizedBy(renameBaselineProfileInternalsToRelease, filterStartupProfile)
}

verifyReleaseBaselineProfile.configure {
  mustRunAfter(pruneReleaseBaselineProfile)
  dependsOn(verifyReleaseStartupProfileHygiene)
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
  if (!benchBuild) {
    includeSourceInformation.set(false)
    includeTraceMarkers.set(false)
  }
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

configurations.configureEach {
  if (name.startsWith("release")) {
    exclude(group = "androidx.lifecycle", module = "lifecycle-process")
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

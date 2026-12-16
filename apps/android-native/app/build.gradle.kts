import com.android.build.api.artifact.ScopedArtifact
import com.android.build.api.variant.ScopedArtifacts
import java.util.zip.ZipFile
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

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

tasks.matching { it.name == "assembleRelease" }.configureEach { dependsOn(verifyReleaseHasNoPerfMarks) }

abstract class VerifyBaselineProfileTask : DefaultTask() {
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val sourceProfiles: ConfigurableFileCollection

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val programJars: ListProperty<RegularFile>

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val programDirs: ListProperty<Directory>

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val bootClasspath: ListProperty<RegularFile>

  @get:Input
  abstract val prune: Property<Boolean>

  @get:OutputFile
  abstract val reportFile: RegularFileProperty

  private class Program(val members: Map<String, Set<String>>, val platform: Set<String>) {
    fun has(type: String) = type in members || type in platform
  }

  private fun readClass(bytes: ByteArray, members: HashMap<String, HashSet<String>>) {
    val reader = ClassReader(bytes)
    val own = members.getOrPut(reader.className) { HashSet() }
    reader.accept(
      object : ClassVisitor(Opcodes.ASM9) {
        override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor? {
          own.add(name + descriptor)
          return null
        }
      },
      ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
    )
  }

  private fun isProgramClass(path: String) = path.endsWith(".class") && !path.startsWith("META-INF/") && !path.endsWith("module-info.class")

  private fun loadProgram(): Program {
    val members = HashMap<String, HashSet<String>>(1 shl 15)
    for (jar in programJars.get()) {
      ZipFile(jar.asFile).use { zip ->
        for (entry in zip.entries()) {
          if (isProgramClass(entry.name)) readClass(zip.getInputStream(entry).use { it.readBytes() }, members)
        }
      }
    }
    for (dir in programDirs.get()) {
      val root = dir.asFile
      root.walkTopDown().filter { it.isFile && isProgramClass(it.relativeTo(root).invariantSeparatorsPath) }.forEach { readClass(it.readBytes(), members) }
    }
    val platform = HashSet<String>(1 shl 15)
    for (jar in bootClasspath.get()) {
      ZipFile(jar.asFile).use { zip ->
        for (entry in zip.entries()) if (entry.name.endsWith(".class")) platform.add(entry.name.removeSuffix(".class"))
      }
    }
    return Program(members, platform)
  }

  private val d8SyntheticClassMarkers = listOf("\$\$ExternalSynthetic", "\$\$InternalSynthetic", "\$-CC")
  private val d8LambdaForwarderPrefix = "\$r8\$lambda\$"
  private val d8SyntheticMethodPrefixes = listOf("\$r8\$", "-\$\$Nest\$")
  private val descriptorType = Regex("L([^;]+);")

  private fun typesResolve(member: String, program: Program) = descriptorType.findAll(member, member.indexOf('(').coerceAtLeast(0)).all { program.has(it.groupValues[1]) }

  private fun globToRegex(pattern: String): Regex {
    val out = StringBuilder(pattern.length + 16).append('^')
    var i = 0
    while (i < pattern.length) {
      val c = pattern[i]
      when {
        c == '*' && pattern.getOrNull(i + 1) == '*' -> out.append(".*").also { i++ }
        c == '*' -> out.append("[^/;(]*")
        c == '?' -> out.append("[^/;(]")
        else -> out.append(Regex.escape(c.toString()))
      }
      i++
    }
    return Regex(out.append('$').toString())
  }

  private fun resolves(rule: String, program: Program, allMethods: Lazy<List<String>>): Boolean {
    val type = rule.substringBefore("->").removePrefix("L").removeSuffix(";")
    val member = rule.substringAfter("->", "")
    if ('*' in rule || '?' in rule) {
      val regex = globToRegex(rule)
      return if (member.isEmpty()) program.members.keys.any { regex.matches("L$it;") } else allMethods.value.any(regex::matches)
    }
    val syntheticAt = d8SyntheticClassMarkers.map(type::indexOf).filter { it > 0 }.minOrNull()
    if (syntheticAt != null) return program.has(type.substring(0, syntheticAt)) && typesResolve(member, program)
    if (member.isEmpty()) return program.has(type)
    val declared = program.members[type] ?: return type in program.platform
    if (member in declared) return true
    val d8AccessibleLambdaSuffix = "$" + type.replace('/', '-') + "("
    if (d8AccessibleLambdaSuffix in member) return member.replace(d8AccessibleLambdaSuffix, "(") in declared
    if (member.startsWith(d8LambdaForwarderPrefix)) {
      val descriptor = member.substring(member.indexOf('('))
      val receiverFirst = "(L$type;"
      return declared.any {
        val implDescriptor = it.substring(it.indexOf('('))
        "lambda$" in it && (implDescriptor == descriptor || descriptor.startsWith(receiverFirst) && implDescriptor == "(" + descriptor.removePrefix(receiverFirst))
      }
    }
    return d8SyntheticMethodPrefixes.any(member::startsWith) && typesResolve(member, program)
  }

  @TaskAction
  fun verify() {
    val program = loadProgram()
    val allMethods = lazy { program.members.flatMap { (type, members) -> members.map { "L$type;->$it" } } }
    var checkedRules = 0
    val deadRules = ArrayList<String>()
    for (file in sourceProfiles.files) {
      if (!file.exists()) continue
      val kept = ArrayList<String>()
      val deadBefore = deadRules.size
      for (raw in file.readText().split('\n')) {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) {
          kept.add(raw)
          continue
        }
        checkedRules++
        if (resolves(line.trimStart('H', 'S', 'P'), program, allMethods)) kept.add(raw) else deadRules.add("${file.name}: $line")
      }
      if (prune.get() && deadRules.size > deadBefore) file.writeText(kept.joinToString("\n"))
    }
    if (checkedRules == 0) {
      throw GradleException("No baseline profile rules found in ${sourceProfiles.files.map { it.path }}.")
    }
    val areas = deadRules.groupingBy { it.substringAfter(": ").trimStart('H', 'S', 'P').removePrefix("L").substringBefore(';').substringBefore('$').substringBeforeLast('/') }.eachCount()
    val report = reportFile.get().asFile
    report.parentFile.mkdirs()
    report.writeText(
      buildString {
        append("classes=${program.members.size} checked=$checkedRules dead=${deadRules.size} pruned=${if (prune.get()) deadRules.size else 0}\n")
        areas.entries.sortedByDescending { it.value }.forEach { append("area ${it.value} ${it.key}\n") }
        deadRules.forEach { append("dead ").append(it).append('\n') }
      }
    )
    logger.lifecycle("baseline profile: classes=${program.members.size} checked=$checkedRules dead=${deadRules.size}${if (prune.get()) " pruned" else ""} (${report.path})")
    if (deadRules.isNotEmpty() && !prune.get()) {
      val preview = deadRules.take(25).joinToString("\n  ")
      val suffix = if (deadRules.size > 25) "\n  ... +${deadRules.size - 25} more in ${report.path}" else ""
      throw GradleException("${deadRules.size} of $checkedRules baseline profile rules name classes or methods the release build does not ship:\n  $preview$suffix")
    }
  }
}

fun VerifyBaselineProfileTask.profileSources() =
  sourceProfiles.from(
    layout.projectDirectory.file("src/main/baseline-prof.txt"),
    layout.projectDirectory.file("src/main/generated/baselineProfiles/baseline-prof.txt"),
    layout.projectDirectory.file("src/release/generated/baselineProfiles/baseline-prof.txt"),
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
  }

androidComponents {
  onVariants(selector().withBuildType("release")) { variant ->
    verifyReleaseHasNoPerfMarks.configure {
      mapping.set(variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.OBFUSCATION_MAPPING_FILE))
    }
    for (task in listOf(verifyReleaseBaselineProfile, pruneReleaseBaselineProfile)) {
      variant.artifacts
        .forScope(ScopedArtifacts.Scope.ALL)
        .use(task)
        .toGet(ScopedArtifact.CLASSES, VerifyBaselineProfileTask::programJars, VerifyBaselineProfileTask::programDirs)
    }
  }
}

val generatedBaselineProfile = layout.projectDirectory.file("src/main/generated/baselineProfiles/baseline-prof.txt")

val renameBaselineProfileInternalsToRelease =
  tasks.register("renameBaselineProfileInternalsToRelease") {
    val profile = generatedBaselineProfile.asFile
    doLast {
      profile.writeText(profile.readText().replace("\$app_nonMinifiedRelease", "\$app_release"))
    }
  }

tasks.matching { it.name == "generateBaselineProfile" }.configureEach {
  finalizedBy(renameBaselineProfileInternalsToRelease, pruneReleaseBaselineProfile)
}
pruneReleaseBaselineProfile.configure { mustRunAfter(renameBaselineProfileInternalsToRelease) }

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

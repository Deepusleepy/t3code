plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.android")
  id("org.jetbrains.kotlin.plugin.compose")
}

val defaultClient = providers.gradleProperty("fastClient").orElse("fake").get()
if (defaultClient != "real" && defaultClient != "fake") {
  throw GradleException("-PfastClient must be real or fake, not \"$defaultClient\".")
}
val launchAutomation = providers.gradleProperty("launchAutomation").orNull == "true"
val benchBuild = providers.gradleProperty("benchBuild").orNull == "true"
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
      optimization {
        keepRules {
          ignoreFrom("org.jetbrains.kotlinx:kotlinx-serialization-core-jvm")
        }
      }
      signingConfig = signingConfigs.getByName("debug")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
  androidResources {
    localeFilters += listOf("en")
  }
  experimentalProperties["android.experimental.r8.dex-startup-optimization"] = true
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

tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(checkReleaseClient) }

composeCompiler {
  stabilityConfigurationFiles.add(layout.projectDirectory.file("compose-stability.conf"))
  if (providers.gradleProperty("composeMetrics").isPresent) {
    val outDir = layout.buildDirectory.dir("compose_compiler")
    metricsDestination.set(outDir)
    reportsDestination.set(outDir)
  }
}

dependencies {
  implementation(project(":core"))
  implementation("androidx.sqlite:sqlite-framework:2.5.2")
  implementation("androidx.activity:activity-compose:1.10.1")
  implementation("androidx.compose.foundation:foundation:1.10.6")
  implementation("androidx.compose.ui:ui:1.10.6")
  implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
  implementation("androidx.profileinstaller:profileinstaller:1.4.1")
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
  implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
  testImplementation(kotlin("test"))
  testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}

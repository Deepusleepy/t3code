pluginManagement {
  repositories {
    google {
      mavenContent {
        includeGroupByRegex("androidx.*")
        includeGroupByRegex("com\\.android.*")
        includeGroupByRegex("com\\.google.*")
      }
    }
    mavenCentral()
    gradlePluginPortal()
  }
  plugins {
    id("com.android.application") version "8.13.2"
    id("com.android.test") version "8.13.2"
    id("androidx.baselineprofile") version "1.4.1"
    id("org.jetbrains.kotlin.android") version "2.2.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.0"
    id("org.jetbrains.kotlin.multiplatform") version "2.2.0"
    id("org.jetbrains.kotlin.jvm") version "2.2.0"
  }
}
dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    google {
      mavenContent {
        includeGroupByRegex("androidx.*")
        includeGroupByRegex("com\\.android.*")
        includeGroupByRegex("com\\.google.*")
      }
    }
    mavenCentral()
  }
}
rootProject.name = "FastAndroid"
include(":core")
include(":fakehost")
if (!providers.gradleProperty("coreOnly").isPresent) {
  include(":app")
  include(":baselineprofile")
}

// Markets: the DTA demo app (feature 081). Its own Gradle build: it consumes the DTA libraries like any app does
// (debugImplementation of dta-sidekick and dta-sidecar at -PdtaVersion; mavenLocal for a local build).
pluginManagement {
  repositories {
    google {
      content {
        includeGroupByRegex("androidx.*")
        includeGroupByRegex("com\\.android.*")
        includeGroupByRegex("com\\.google.*")
      }
    }
    mavenCentral()
    gradlePluginPortal()
  }
}

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    google {
      content {
        includeGroupByRegex("androidx.*")
        includeGroupByRegex("com\\.android.*")
        includeGroupByRegex("com\\.google.*")
      }
    }
    mavenCentral()
    // The just-built DTA libraries (CI and local builds publish them here under the build's version).
    mavenLocal { content { includeGroup("io.github.yamsergey") } }
  }
}

rootProject.name = "markets"

include(":app")

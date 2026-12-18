pluginManagement {
  // The plugin locks and verifies this build's own dependencies, built from the current sources.
  includeBuild("gradle/bootstrap")
  repositories {
    mavenCentral()
    gradlePluginPortal()
  }
}
plugins {
  id("dev.tilbrook.unified-dependency-verifier")
}
dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    mavenCentral()
  }
}

rootProject.name = "gradle-unified-dependency-verifier"
include("unified-dependency-verifier")
project(":unified-dependency-verifier").projectDir = File("plugin")

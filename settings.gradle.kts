pluginManagement {
  repositories {
    mavenCentral()
    gradlePluginPortal()
  }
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

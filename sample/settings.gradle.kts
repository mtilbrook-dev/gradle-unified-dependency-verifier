pluginManagement {
  includeBuild("..")
  repositories {
    google()
    mavenCentral()
    gradlePluginPortal()
  }
}
plugins {
  id("dev.tilbrook.unified-dependency-verifier")
}
dependencyResolutionManagement {
  repositories {
    google()
    mavenCentral()
  }
}
rootProject.name = "sample"
include("java-lib", "kotlin-lib", "kmp-lib", "android-lib")

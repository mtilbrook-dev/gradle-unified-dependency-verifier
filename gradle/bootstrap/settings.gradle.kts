// Builds the settings plugin from the sources in plugin/, so that the main build can apply it to itself. This build is
// resolved before the plugin exists, so its own dependencies are neither locked nor verified.
dependencyResolutionManagement {
  repositories {
    mavenCentral()
  }
}
rootProject.name = "bootstrap"

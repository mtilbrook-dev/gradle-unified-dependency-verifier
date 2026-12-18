import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
  `kotlin-dsl`
}

// The same sources as the published plugin. The module plugins are applied by class, so only the settings plugin needs
// an id.
sourceSets.main {
  kotlin.srcDir("../../plugin/src/main/kotlin")
}

gradlePlugin {
  plugins {
    create("unifiedDependencyVerifier") {
      id = "dev.tilbrook.unified-dependency-verifier"
      implementationClass = "dev.tilbrook.gradle.verifier.UnifiedDependencyVerifierPlugin"
    }
  }
}

tasks.withType<KotlinCompile>().configureEach {
  compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
}
tasks.withType<JavaCompile>().configureEach {
  sourceCompatibility = JavaVersion.VERSION_17.toString()
  targetCompatibility = JavaVersion.VERSION_17.toString()
}

import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
  `kotlin-dsl`
  alias(libs.plugins.gradle.plugin.publish)
}

group = "dev.tilbrook"
version = "0.1.0"

dependencies {
  testImplementation(libs.junit)
  testImplementation(libs.bouncycastle.pg)
  testImplementation(gradleTestKit())
}

@Suppress("UnstableApiUsage")
gradlePlugin {
  plugins {
    create("unifiedDependencyVerifier") {
      id = "dev.tilbrook.unified-dependency-verifier"
      implementationClass = "dev.tilbrook.gradle.verifier.UnifiedDependencyVerifierPlugin"
      displayName = "Unified Dependency Verifier"
      description =
        "One module.lockfile per module that drives both Gradle dependency locking and dependency verification"
      tags = listOf("dependency-locking", "dependency-verification", "security", "android", "kotlin-multiplatform")
    }
    fun moduleType(name: String, idSuffix: String, className: String, label: String) = create(name) {
      id = "dev.tilbrook.unified-dependency-verifier.$idSuffix"
      implementationClass = "dev.tilbrook.gradle.verifier.module.$className"
      displayName = "Unified Dependency Verifier: $label"
      description = "module.lockfile support for $label. Applied automatically by the settings plugin"
      tags = listOf("dependency-locking", "dependency-verification", "security")
    }
    moduleType("javaModuleLock", "java", "JavaModulePlugin", "Java modules")
    moduleType("kotlinJvmModuleLock", "kotlin-jvm", "KotlinJvmModulePlugin", "Kotlin/JVM modules")
    moduleType("kmpModuleLock", "kotlin-multiplatform", "KotlinMultiplatformModulePlugin", "Kotlin Multiplatform modules")
    moduleType("androidModuleLock", "android", "AndroidModulePlugin", "Android modules")
  }
}

tasks.withType<KotlinCompile>().configureEach {
  compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
}
tasks.withType<JavaCompile>().configureEach {
  sourceCompatibility = JavaVersion.VERSION_17.toString()
  targetCompatibility = JavaVersion.VERSION_17.toString()
}

tasks.withType<Test>().configureEach {
  maxHeapSize = "1g"
  // Gradle versions the functional tests run against, oldest supported first.
  systemProperty(
    "testedGradleVersions",
    providers.gradleProperty("testedGradleVersions").getOrElse("9.5.1,9.7.1,9.8.2,9.9.2"),
  )
}

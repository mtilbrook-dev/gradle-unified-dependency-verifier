import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
  `kotlin-dsl`
  alias(libs.plugins.gradle.plugin.publish)
  signing
}

group = "dev.tilbrook"
// Set by CI: <next>-SNAPSHOT after a merge to main, the real version for a manual release. Plain builds are snapshots,
// which the Plugin Portal rejects.
version = providers.gradleProperty("releaseVersion").getOrElse("0.1.0-SNAPSHOT")

dependencies {
  testImplementation(libs.junit)
  testImplementation(libs.bouncycastle.pg)
  testImplementation(gradleTestKit())
}

@Suppress("UnstableApiUsage")
gradlePlugin {
  website = "https://github.com/mtilbrook-dev/gradle-unified-dependency-verifier"
  vcsUrl = "https://github.com/mtilbrook-dev/gradle-unified-dependency-verifier.git"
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

publishing {
  // Snapshots go here because the Plugin Portal rejects them. Releases go to the Portal with publishPlugins.
  repositories {
    maven {
      name = "GitHubPackages"
      url = uri("https://maven.pkg.github.com/mtilbrook-dev/gradle-unified-dependency-verifier")
      credentials {
        username = providers.environmentVariable("GITHUB_ACTOR").orNull
        password = providers.environmentVariable("GITHUB_TOKEN").orNull
      }
    }
  }
  publications.withType<MavenPublication>().configureEach {
    pom {
      url = "https://github.com/mtilbrook-dev/gradle-unified-dependency-verifier"
      licenses {
        license {
          name = "MIT License"
          url = "https://opensource.org/licenses/MIT"
        }
      }
      developers {
        developer {
          id = "mtilbrook-dev"
          name = "Mitchell Tilbrook"
          url = "https://github.com/mtilbrook-dev"
        }
      }
      scm {
        url = "https://github.com/mtilbrook-dev/gradle-unified-dependency-verifier"
        connection = "scm:git:https://github.com/mtilbrook-dev/gradle-unified-dependency-verifier.git"
        developerConnection = "scm:git:ssh://git@github.com/mtilbrook-dev/gradle-unified-dependency-verifier.git"
      }
    }
  }
}

// The Plugin Publish plugin signs everything it publishes once the signing plugin is applied. CI passes the key as the
// signingKey, signingKeyId and signingPassword Gradle properties (ORG_GRADLE_PROJECT_* environment variables). Without a
// key nothing is signed and publishing fails, so a release can never go out unsigned. Building and testing do not sign.
signing {
  val key = providers.gradleProperty("signingKey").orNull
  if (!key.isNullOrBlank()) {
    useInMemoryPgpKeys(
      providers.gradleProperty("signingKeyId").orNull?.takeIf { it.isNotBlank() },
      key,
      providers.gradleProperty("signingPassword").orNull,
    )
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

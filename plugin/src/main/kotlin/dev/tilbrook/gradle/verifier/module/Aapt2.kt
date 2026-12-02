package dev.tilbrook.gradle.verifier.module

import org.gradle.api.Project
import org.gradle.api.Plugin
import java.util.Properties

internal object Aapt2 {
  /** The aapt2 that the applied Android Gradle Plugin downloads, without linking against AGP. */
  fun coordinates(project: Project): String? {
    val override = project.providers.gradleProperty("android.aapt2Version").orNull
    val version = override ?: bundledVersion(project) ?: return null
    return "com.android.tools.build:aapt2:$version:osx"
  }

  private fun bundledVersion(project: Project): String? {
    val plugin: Plugin<*> = project.plugins.findPlugin("com.android.base")
      ?: project.plugins.findPlugin("com.android.kotlin.multiplatform.library")
      ?: return null
    return try {
      val loader = plugin.javaClass.classLoader
      val owner = loader.loadClass("com.android.build.gradle.internal.res.Aapt2FromMaven")
      val properties = Properties()
      val stream = owner.getResourceAsStream("aapt2_version.properties") ?: return null
      stream.use(properties::load)
      val agp = loader.loadClass("com.android.Version").getField("ANDROID_GRADLE_PLUGIN_VERSION").get(null)
      "$agp-${properties.getProperty("aapt2Version")}"
    } catch (e: ReflectiveOperationException) {
      project.logger.warn("Could not determine the aapt2 version of the applied Android Gradle Plugin: $e")
      null
    }
  }
}

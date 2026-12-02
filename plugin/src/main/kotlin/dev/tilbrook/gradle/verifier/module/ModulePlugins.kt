package dev.tilbrook.gradle.verifier.module

import org.gradle.api.Plugin
import org.gradle.api.Project

/** Contributes one [ModuleType] to a module. The settings plugin applies the right ones. */
abstract class ModuleTypePlugin internal constructor(internal val type: ModuleType) : Plugin<Project> {
  override fun apply(project: Project) {
    project.pluginManager.apply(ModuleLockBasePlugin::class.java)
    project.plugins.getPlugin(ModuleLockBasePlugin::class.java).addType(type)
  }
}

class JavaModulePlugin : ModuleTypePlugin(ModuleType.JAVA)

class KotlinJvmModulePlugin : ModuleTypePlugin(ModuleType.KOTLIN_JVM)

class KotlinMultiplatformModulePlugin : ModuleTypePlugin(ModuleType.KOTLIN_MULTIPLATFORM)

class AndroidModulePlugin : ModuleTypePlugin(ModuleType.ANDROID) {
  override fun apply(project: Project) {
    super.apply(project)
    // AGP keeps aapt2 in a detached configuration that nobody else can see or resolve ahead of time.
    project.plugins.getPlugin(ModuleLockBasePlugin::class.java).addTooling {
      Aapt2.coordinates(project)?.let(::listOf).orEmpty()
    }
  }
}

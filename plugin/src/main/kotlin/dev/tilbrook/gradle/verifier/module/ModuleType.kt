package dev.tilbrook.gradle.verifier.module

/**
 * What a kind of module considers a classpath. Only these configurations are version locked. Every
 * other resolvable configuration is tooling, whose files are verified without pinning versions.
 */
enum class ModuleType(val id: String, internal val triggers: List<String>, private val classpaths: Regex) {
  // Ordered by precedence: a Kotlin module also applies the Java plugin, an Android one often Kotlin.
  KOTLIN_MULTIPLATFORM(
    "kotlin-multiplatform",
    listOf("org.jetbrains.kotlin.multiplatform"),
    Regex(".*(CompileClasspath|RuntimeClasspath|CompileKlibraries|CInterop|[pP]rocessorClasspath|[aA]nnotationProcessor)"),
  ),
  ANDROID(
    "android",
    listOf("com.android.base", "com.android.kotlin.multiplatform.library"),
    Regex(".*(CompileClasspath|RuntimeClasspath|[pP]rocessorClasspath|[aA]nnotationProcessor)"),
  ),
  KOTLIN_JVM(
    "kotlin-jvm",
    listOf("org.jetbrains.kotlin.jvm"),
    Regex("(.*[cC]ompileClasspath|.*[rR]untimeClasspath|.*[pP]rocessorClasspath|.*[aA]nnotationProcessor|kaptClasspath_.*)"),
  ),
  JAVA(
    "java",
    listOf("java-base"),
    Regex(".*([cC]ompileClasspath|[rR]untimeClasspath|[aA]nnotationProcessor)"),
  ),
  ;

  fun isClasspath(configuration: String): Boolean = classpaths.matches(configuration)

  companion object {
    /** Recorded for modules that apply none of the supported plugins, typically the root project. */
    const val NONE = "none"
  }
}

plugins { id("org.jetbrains.kotlin.jvm") }
val os = System.getProperty("os.name").let {
  when {
    it.startsWith("Mac") -> "macos"
    it.startsWith("Windows") -> "windows"
    else -> "linux"
  }
}
val arch = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "arm64" else "x64"
val host = "$os-$arch"
dependencies {
  implementation(project(":java-lib"))
  implementation(platform("com.squareup.okhttp3:okhttp-bom:5.1.0"))
  implementation("com.squareup.okhttp3:okhttp")
  // Like compose.desktop.currentOs: a module name that depends on the host.
  runtimeOnly("org.jetbrains.compose.desktop:desktop-jvm-$host:1.8.2")
}

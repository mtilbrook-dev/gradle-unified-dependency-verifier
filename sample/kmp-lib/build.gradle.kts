plugins { id("org.jetbrains.kotlin.multiplatform") }
kotlin {
  jvm()
  js { nodejs() }
  sourceSets.commonMain.dependencies {
    implementation("com.squareup.okio:okio:3.16.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
  }
}

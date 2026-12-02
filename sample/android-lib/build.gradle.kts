plugins { id("com.android.library") }
android {
  namespace = "sample.android"
  compileSdk = 36
  defaultConfig { minSdk = 24 }
}
dependencies {
  implementation(project(":kotlin-lib"))
  implementation("androidx.core:core-ktx:1.16.0")
}

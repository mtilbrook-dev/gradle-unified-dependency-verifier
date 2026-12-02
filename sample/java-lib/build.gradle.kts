plugins { `java-library` }
configurations.configureEach {
  resolutionStrategy.dependencySubstitution {
    // Declared as commons-logging, resolved as jcl-over-slf4j.
    substitute(module("commons-logging:commons-logging")).using(module("org.slf4j:jcl-over-slf4j:2.0.17"))
  }
}
dependencies {
  api("com.google.guava:guava:33.4.8-jre")
  implementation("commons-logging:commons-logging:1.3.5")
  // Resolved as 2.0.17 because of the constraint.
  implementation("org.slf4j:slf4j-api:2.0.9")
  constraints { implementation("org.slf4j:slf4j-api:2.0.17") }
  // A native library that is published as one classifier per host.
  runtimeOnly("io.netty:netty-transport-native-kqueue:4.2.7.Final:osx-aarch_64")
  testImplementation("junit:junit:4.13.2")
}

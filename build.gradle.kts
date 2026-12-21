plugins {
  kotlin("jvm") version "2.1.0"
  kotlin("plugin.compose") version "2.1.0"
  `java-library`
  `maven-publish`
}

group = "com.wiyarmir"
version = "0.1.0-SNAPSHOT"

repositories {
  mavenCentral()
  google()
}

kotlin { jvmToolchain(21) }

dependencies {
  // Pure-JVM Compose runtime; the androidx artifact throws NotImplementedError off Android.
  api("org.jetbrains.compose.runtime:runtime:1.7.1")
  api("com.slack.circuit:circuit-runtime-presenter:0.25.0")
  api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
  implementation("app.cash.molecule:molecule-runtime:2.0.0")

  testImplementation(kotlin("test"))
  testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
  testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
  useJUnitPlatform()
  testLogging { showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

publishing {
  publications { create<MavenPublication>("maven") { from(components["java"]) } }
}

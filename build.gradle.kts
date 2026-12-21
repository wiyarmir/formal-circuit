import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

plugins {
  kotlin("jvm") version "2.5.0"
  kotlin("plugin.compose") version "2.5.0"
  id("dev.detekt") version "2.0.0-alpha.7"
  id("com.vanniktech.maven.publish") version "0.37.0"
  `java-library`
}

group = providers.gradleProperty("GROUP").get()
version = providers.gradleProperty("VERSION_NAME").get()

repositories {
  mavenCentral()
  google()
}

java {
  sourceCompatibility = JavaVersion.VERSION_21
  targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
  explicitApi()
  compilerOptions {
    jvmTarget.set(JvmTarget.JVM_21)
    freeCompilerArgs.add("-Xjdk-release=21")
  }
  @OptIn(ExperimentalAbiValidation::class)
  abiValidation()
}

detekt {
  buildUponDefaultConfig = true
  config.setFrom(files("detekt.yml"))
}

dependencies {
  // Pure-JVM Compose runtime; the androidx artifact throws NotImplementedError off Android.
  api("org.jetbrains.compose.runtime:runtime:1.13.0")
  api("com.slack.circuit:circuit-runtime-presenter:0.40.0")
  api("io.arrow-kt:arrow-core:2.4.0")
  api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
  implementation("app.cash.molecule:molecule-runtime:2.3.0")

  detektPlugins("dev.detekt:detekt-rules-ktlint-wrapper:2.0.0-alpha.7")

  testImplementation(kotlin("test"))
  testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
  testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
  useJUnitPlatform()
  testLogging {
    showStandardStreams = true
    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
  }
}

mavenPublishing {
  publishToMavenCentral(automaticRelease = true)
  if (
    providers.gradleProperty("signingInMemoryKey").isPresent ||
    providers.environmentVariable("ORG_GRADLE_PROJECT_signingInMemoryKey").isPresent
  ) {
    signAllPublications()
  }
}

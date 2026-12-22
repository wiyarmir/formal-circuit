import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.detekt)
  alias(libs.plugins.maven.publish)
  `java-library`
}

group = providers.gradleProperty("GROUP").get()
version = providers.gradleProperty("VERSION_NAME").get()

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
  config.setFrom(rootProject.files("detekt.yml"))
}

dependencies {
  // Pure-JVM Compose runtime; the androidx artifact throws NotImplementedError off Android.
  api(libs.compose.runtime)
  api(libs.circuit.runtime.presenter)
  api(libs.arrow.core)
  api(libs.coroutines.core)
  implementation(libs.circuit.retained)
  implementation(libs.compose.runtime.saveable)
  implementation(libs.molecule.runtime)

  detektPlugins(libs.detekt.ktlint)

  testImplementation(kotlin("test"))
  testImplementation(libs.junit.jupiter)
  testRuntimeOnly(libs.junit.platform.launcher)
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

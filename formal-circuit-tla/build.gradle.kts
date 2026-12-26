import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.net.URI
import java.security.MessageDigest

plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.detekt)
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
}

detekt {
  buildUponDefaultConfig = true
  config.setFrom(rootProject.files("detekt.yml"))
}

val tlaVersion = "1.8.0"
val tlaUrl = "https://github.com/tlaplus/tlaplus/releases/download/v$tlaVersion/tla2tools.jar"
val tlaSha256 = "9b36e67cd0e1200c7c9cb7cb33ee3b23ace9df55d15e90a9a939f04a5a771ea1"
val tlaJarFile = layout.buildDirectory.file("tla/tla2tools-$tlaVersion.jar")

val downloadTlaTools by tasks.registering {
  inputs.property("tlaUrl", tlaUrl)
  inputs.property("tlaSha256", tlaSha256)
  outputs.file(tlaJarFile)
  doLast {
    val target = tlaJarFile.get().asFile
    target.parentFile.mkdirs()
    fun sha256(file: java.io.File): String {
      val digest = MessageDigest.getInstance("SHA-256")
      file.inputStream().use { input ->
        val buf = ByteArray(8192)
        while (true) {
          val n = input.read(buf)
          if (n <= 0) break
          digest.update(buf, 0, n)
        }
      }
      return digest.digest().joinToString("") { "%02x".format(it) }
    }
    if (!target.exists() || sha256(target) != tlaSha256) {
      URI(tlaUrl).toURL().openStream().use { input ->
        target.outputStream().use { output -> input.copyTo(output) }
      }
      val actual = sha256(target)
      check(actual == tlaSha256) { "SHA-256 mismatch for $tlaUrl: expected $tlaSha256, got $actual" }
    }
  }
}

dependencies {
  api(project(":formal-circuit"))
  detektPlugins(libs.detekt.ktlint)

  testImplementation(kotlin("test"))
  testImplementation(libs.junit.jupiter)
  testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
  dependsOn(downloadTlaTools)
  inputs.file(tlaJarFile)
  useJUnitPlatform()
  systemProperty("formalCircuit.tla2toolsJar", tlaJarFile.get().asFile.absolutePath)
  testLogging {
    showStandardStreams = true
    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
  }
}

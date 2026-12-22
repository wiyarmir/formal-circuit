dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    mavenCentral()
    google()
  }
}

rootProject.name = "formal-circuit-root"

include(
  ":formal-circuit",
  ":formal-circuit-tla",
)

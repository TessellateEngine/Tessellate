pluginManagement {
  repositories {
    google {
      content {
        includeGroupByRegex("com\\.android.*")
        includeGroupByRegex("com\\.google.*")
        includeGroupByRegex("androidx.*")
      }
    }
    mavenCentral()
    gradlePluginPortal()
  }
}

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    google()
    mavenCentral()
  }
}

rootProject.name = "Tessellate"

include(":app")
include(":core")
include(":desktop")
include(":headless")
include(":luakt")
include(":karmi")
include(":karmi-codegen")
include(":cborealis")

project(":app").projectDir = file("game/app")
project(":core").projectDir = file("game/core")
project(":desktop").projectDir = file("game/desktop")
project(":headless").projectDir = file("game/headless")
project(":luakt").projectDir = file("deps/luakt")
project(":karmi").projectDir = file("deps/karmi")
project(":karmi-codegen").projectDir = file("deps/karmi-codegen")
project(":cborealis").projectDir = file("deps/cborealis")


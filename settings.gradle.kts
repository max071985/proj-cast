pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        exclusiveContent {
            forRepository {
                maven("https://jitpack.io")
            }
            filter {
                includeGroupByRegex("com\\.github\\.[Tt]eam[Nn]ew[Pp]ipe.*")
            }
        }
    }
}

rootProject.name = "proj-cast"
include(":tv-receiver")
include(":phone-companion")

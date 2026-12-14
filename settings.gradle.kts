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
        // Vendored DaVoice SDK artifacts (AARs fetched via Git LFS batch API)
        maven { url = uri("$rootDir/libs") }
    }
}

rootProject.name = "AndroidCopilot"
include(":app")

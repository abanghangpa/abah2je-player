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
        // NewPipe Extractor (YouTube) is published through JitPack
        maven(url = "https://jitpack.io")
    }
}

rootProject.name = "abah2jer"
include(":app")

// YouTube engine from MeeTube / SmartTube (git submodules MediaServiceCore + SharedModules, MIT) and
// MeeTube's SABR streaming module (GPL-3.0). Used on Android 7+; older devices keep NewPipe Extractor.
val engineExt = (gradle as ExtensionAware).extensions.extraProperties
engineExt["sharedModulesRoot"] = file("SharedModules")
engineExt["sharedModulesConstants"] = file("SharedModules/constants.gradle")
engineExt["mediaServiceCoreRoot"] = file("MediaServiceCore")
apply(from = "SharedModules/core_settings.gradle")
apply(from = "MediaServiceCore/core_settings.gradle")
include(":sabr-media3")

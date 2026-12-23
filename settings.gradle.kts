pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

val localDeliveryRepository = providers.gradleProperty("contentDeliveryMavenRepository").orNull
val deliverySource = providers.gradleProperty("contentDeliverySource").orNull

if (deliverySource != null) {
    includeBuild(deliverySource) {
        dependencySubstitution {
            substitute(module("in.reelsaga:content-delivery-media3")).using(project(":player-media3"))
            substitute(module("in.reelsaga:content-delivery-webrtc-android")).using(project(":transport-webrtc-android"))
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        if (deliverySource == null) exclusiveContent {
            forRepository {
                maven {
                    name = "ReelSagaContentDelivery"
                    url = uri(localDeliveryRepository
                        ?: "https://raw.githubusercontent.com/reelsaga/player-pool-sdk/maven")
                }
            }
            filter { includeModuleByRegex("in[.]reelsaga", "content-delivery-.*") }
        }
    }
}

rootProject.name = "player-pool-kmp"
include(":sdk")

plugins {
    kotlin("multiplatform") version "2.4.0" apply false
    id("com.android.kotlin.multiplatform.library") version "9.2.1" apply false
}

val deliveryMirror = providers.gradleProperty("contentDeliveryMavenRepository")
val deliveryVersion = libs.versions.contentDelivery.get()

tasks.register<Sync>("stageLocalConsumerRepository") {
    group = "publishing"
    description = "Assemble the local Player Pool Maven repository and its pinned delivery dependencies."
    dependsOn(":sdk:publishAllPublicationsToStagingRepository")
    from(layout.buildDirectory.dir("maven"))
    from(deliveryMirror)
    into(layout.buildDirectory.dir("consumer-maven"))
    doFirst {
        val repository = deliveryMirror.orNull?.let(::file)
        check(repository?.resolve("in/reelsaga/content-delivery-media3/$deliveryVersion")?.isDirectory == true) {
            "Set contentDeliveryMavenRepository to the local mirror containing Content Delivery $deliveryVersion."
        }
    }
}

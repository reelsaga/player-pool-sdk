import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
    kotlin("multiplatform")
    id("com.android.kotlin.multiplatform.library")
    `maven-publish`
}

group = "in.reelsaga"
version = "0.1.0-alpha.4"

kotlin {
    explicitApi()
    android {
        namespace = "com.reelsaga.playback.pool"
        compileSdk = 36
        minSdk = 24
        withHostTestBuilder {}
        withDeviceTestBuilder {}.configure {
            applicationId = "com.reelsaga.playback.pool.test"
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        }
        compilerOptions { jvmTarget.set(JvmTarget.JVM_11) }
    }

    val pooledPlayback = XCFramework("PooledPlayback")
    listOf(iosArm64(), iosSimulatorArm64(), iosX64()).forEach { target ->
        target.binaries.framework {
            baseName = "PooledPlayback"
            isStatic = true
            pooledPlayback.add(this)
        }
    }

    sourceSets {
        androidMain.dependencies {
            implementation(libs.content.delivery.webrtc.android)
            implementation(libs.content.delivery.media3)
            implementation(libs.ktor.client.okhttp)
            implementation(libs.kotlinx.coroutines.android)
            api(libs.androidx.media3.exoplayer)
            implementation(libs.androidx.media3.exoplayer.hls)
        }
        getByName("androidDeviceTest").dependencies {
            implementation(libs.androidx.test.runner)
            implementation(libs.androidx.test.junit)
            implementation(libs.androidx.media3.ui)
        }
        commonTest.dependencies { implementation(kotlin("test")) }
    }
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        artifactId = if (name == "kotlinMultiplatform") "player-pool-sdk" else "player-pool-sdk-${name.lowercase()}"
        pom {
            name = "ReelSaga Player Pool SDK"
            description = "Bounded native player reuse for Kotlin Multiplatform mobile applications"
            url = "https://github.com/reelsaga/player-pool-sdk"
            licenses {
                license {
                    name.set("Apache License, Version 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                }
            }
            scm {
                url.set("https://github.com/reelsaga/player-pool-sdk")
            }
        }
    }
    repositories {
        maven {
            name = "Staging"
            url = rootProject.layout.buildDirectory.dir("maven").get().asFile.toURI()
        }
    }
}

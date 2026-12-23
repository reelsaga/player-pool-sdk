# Player Pool KMP

Player Pool KMP gives Android and iOS feeds a shared API for native player reuse. Use one `PlayerPool` per playback scene, and one `PlaybackSession` per playback screen. The latest visible session owns playback while the scene is foregrounded. The pool keeps the selected item and up to three nearby items prepared according to scroll direction. The default capacity is two. The host supplies authorized media, owns the native video view, and decides when playback starts.

| Platform | Native engine | Package |
| --- | --- | --- |
| Android | Media3 ExoPlayer, including HLS | Android variant of the KMP Maven module |
| iOS | AVPlayer, including native HLS playback | Kotlin/Native Maven variants or the static `PooledPlayback.xcframework` |

## Install in a KMP app

Add the public Maven directory to `dependencyResolutionManagement.repositories` in `settings.gradle.kts`, alongside Google and Maven Central.

```kotlin
maven("https://raw.githubusercontent.com/reelsaga/player-pool-sdk/maven") {
    content { includeModuleByRegex("in[.]reelsaga", "(player-pool-sdk|content-delivery)(-.*)?") }
}
```

Declare one Gradle dependency in the module that owns playback. For KMP, add it to `commonMain`. An Android-only application can use the same `implementation` line in its module's `dependencies` block.

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("in.reelsaga:player-pool-sdk:0.1.0-alpha.5")
        }
    }
}
```

The Android runtime resolves the [Media3 and WebRTC delivery adapters](https://github.com/reelsaga/content-delivery-sdk) transitively. The iOS variant uses AVFoundation through Kotlin/Native.

### Build from source

With local checkouts of Player Pool KMP and Content Delivery KMP, build against the Content Delivery source without GitHub Packages credentials.

```sh
./gradlew -PcontentDeliverySource=../content-delivery-sdk :sdk:assembleAndroidMain :sdk:compileKotlinIosSimulatorArm64
```

Set `ANDROID_HOME` for the Android build.

## Drive playback from the feed

Call the pool and session methods on the platform's main thread. Create the pool at scene scope, open a session when the playback screen starts, and retain both across view recompositions or updates.

- Pass the ordered feed to `submit(items, selectedIndex)` using stable, unique item IDs. Use `select(index, direction)` when the next cell settles. Resubmit if the authorized URL or clip changes.
- Forward the scene's foreground state to `pool.setForeground(...)` and the screen's visibility to `session.setVisible(...)`. Use `session.play()` and `session.pause()` for playback intent. Both visibility and an attached surface are required for playback. Backgrounding releases the native players and keeps the last position for the same selection.
- Retain the binding returned by `attachVideo` and close it when that cell's view is detached or disposed. Bind the visible selected cell's view as the feed moves. Close the session when its screen is discarded and close the pool when its scene is destroyed.
- Use `session.snapshot()` for position, error and playback state. Position and buffered position are relative to the clip start. Use `seekTo(...)`, `setSpeed(...)` and `retry()` for controls. A previously selected item can restart when it leaves the retained window.
- Call `pool.resize(1)` or `pool.setPreloadingEnabled(false)` under memory or data pressure. Reapply the preferred capacity or preload state when conditions recover. Preparation and buffering behavior depend on the native engine and the asset.

## Android setup

Use Android API 24 or newer and compile SDK 36 or newer. For network streams, declare `android.permission.INTERNET` in the host manifest. Use `SurfaceView` or `TextureView`, including through Compose's `AndroidView`. Call the Media3-annotated entry points from code opted into `UnstableApi`.

```kotlin
import android.content.Context
import android.view.TextureView
import androidx.media3.common.util.UnstableApi
import com.reelsaga.playback.pool.*

@UnstableApi
class FeedPlayback(context: Context) : AutoCloseable {
    val pool = createAndroidPlayerPool(context)
    val session = pool.openSession()
    private var binding: PlaybackSurfaceBinding? = null

    fun showVideo(view: TextureView, authorizedUrl: String) {
        binding?.close()
        binding = session.attachVideo(view)
        session.submit(listOf(PlaybackItem("episode-1", authorizedUrl, PlaybackFormat.HLS)), 0)
        session.setVisible(true)
        session.play()
    }

    fun hideVideo() {
        session.setVisible(false)
        binding?.close()
        binding = null
    }

    override fun close() {
        hideVideo()
        session.close()
        pool.close()
    }
}
```

Forward the host lifecycle to `pool.setForeground(...)`. For hosts with their own HTTP stack or Media3 item configuration, pass `AndroidPlaybackSources` with a `DataSource.Factory` and a `MediaItem` builder. The app owns signed URLs, request headers, the media entitlement and any DRM setup. Existing Media3 hosts can attach a `PlayerView` with `session.attachVideoPlayer { view.player = it }`, and use `session.currentAndroidPlayer()` for the active player's analytics listeners or track selector. Use the session for playback and call `close()` on the view binding when it is disposed. The pool owns the player lifetime.

Pass `configurePlayer` to preserve host settings such as audio focus, decoder fallback and buffer sizes. A host-supplied `AndroidPlaybackSources.mediaSource` receives the SDK-selected data-source factory and owns MediaSource configuration, including applying any clip or subtitles.

### Delivery policy inside the SDK

Applications hand the pool playable items with authorized URLs. The Android factory accepts optional `AndroidPeerDelivery` configuration for HTTPS playback. The SDK requests the trusted catalog, manages its short-lived peer grant, sets up WebRTC, and verifies received segments. A publisher grant and explicit upload consent let the selected session seed its verified cache through `AndroidPeerSeeding`. Unavailable or ineligible peer delivery uses the host's existing Media3 source. The standard factory plays through the authorized origin when peer delivery is disabled.

See [Internet peer playback](docs/INTERNET_PEER_PLAYBACK.md) for the catalog contract, shared content libraries, configuration, and validation. Internet peer playback requires a publisher's peer services before rollout.

[Media3 ExoPlayer guide](https://developer.android.com/media/media3/exoplayer/hello-world)

## iOS setup

Use an iOS deployment target of 15.0 or newer. KMP hosts create the pool with `createIosPlayerPool()` in `iosMain` and attach the visible cell's `AVPlayerLayer` through the same session API.

For a Swift or Objective-C app, add the generated `sdk/build/XCFrameworks/release/PooledPlayback.xcframework` to the Xcode app target under **Frameworks, Libraries, and Embedded Content**, choose **Do Not Embed** for the static framework, and import `PooledPlayback`. The XCFramework has an arm64 iOS device slice and arm64 and x86_64 simulator slices. A KMP app with its own exported iOS framework can instead call the pool from Kotlin and expose playback through its own Swift-facing wrapper.

```swift
import AVFoundation
import PooledPlayback

@MainActor
final class FeedPlayback {
    private let pool = IosPlayerPoolKt.createIosPlayerPool(maxPlayers: 2)
    private lazy var session = pool.openSession()
    private var binding: PlaybackSurfaceBinding?

    func showVideo(in layer: AVPlayerLayer, authorizedURL: URL) {
        binding?.close()
        binding = session.attachVideo(layer: layer)
        let item = PlaybackItem(id: "episode-1", url: authorizedURL.absoluteString,
                                format: .hls, clip: nil)
        session.submit(items: [item], selectedIndex: 0, direction: .forward)
        session.setVisible(visible: true)
        session.play()
    }

    func setForeground(_ foreground: Bool) {
        pool.setForeground(foreground: foreground)
    }

    func hideVideo() {
        session.setVisible(visible: false)
        binding?.close()
        binding = nil
    }

    func close() {
        hideVideo()
        session.close()
        pool.close()
    }
}
```

Drive `setForeground` from the scene lifecycle. Place the layer in a `UIView` and size it in `layoutSubviews`, or host that same view through `UIViewRepresentable` in SwiftUI. The host configures `AVAudioSession`, interruption behavior and any App Transport Security policy. Use HTTPS for network playback. Supply `createIosPlayerPool(maxPlayers:makeItem:)` when the host needs to build a fresh `AVPlayerItem` from an authorized asset, including its resource loader or content key handling. The iOS engine currently plays through AVFoundation. Peer-assisted delivery through this pool is available on Android.

[AVPlayer item management](https://developer.apple.com/documentation/avfoundation/avplayer/replacecurrentitem%28with%3A%29)

## Local checks

The build uses Gradle 9.5.1, Kotlin 2.4.0, AGP 9.2.1 and JDK 21. Set `ANDROID_HOME` or configure `sdk.dir` locally. Use macOS with Xcode for iOS builds.

```sh
./gradlew :sdk:testAndroidHostTest :sdk:iosSimulatorArm64Test
```

Run the SDK-owned peer playback fixture with the same running Android emulator and iOS simulator. The Content Delivery checkout provides the synthetic HLS fixture, local signaling and coturn harness.

```sh
ANDROID_SERIAL=emulator-5554 tools/verify-peer-playback.sh ../content-delivery-sdk direct
```

Use `auto-relay` as the second argument to exercise local TURN fallback.

See [project progress](docs/PROJECT_PROGRESS.md) for observed verification and remaining device coverage.

## License

[Apache License 2.0](LICENSE). Third-party dependencies retain their upstream licenses.

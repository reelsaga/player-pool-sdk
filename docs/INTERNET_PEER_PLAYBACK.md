# Internet peer playback

The trusted catalog is a publisher-approved record of clear HLS segments eligible for peer delivery. It provides the exact URL and byte range, expected length and SHA-256 hash for each segment. The SDK checks the bytes before handing them to Media3. The publisher's backend governs access to each video and issues a short-lived signaling grant for the catalog's segment keys.

Publishers that share a content library can use the same immutable asset version, rendition, namespace, segment ID, offset, length and hash. Their playback and segment URLs can differ. The namespace governs which publishers intentionally share a swarm. Each publisher can authorize its own users or allow anonymous playback and peer delivery for public titles.

## Android configuration

Use the existing pool dependency. Configure the pool once, and keep passing authorized playback URLs through `PlaybackItem`.

```kotlin
val pool = createAndroidPlayerPool(
    context = context,
    peerDelivery = AndroidPeerDelivery(
        catalogEndpoint = publisherCatalogUrl,
        authorizationToken = { currentPublisherSessionToken() },
        hasDownloadConsent = { settings.peerDownloadsAllowed },
        onVerifiedPeerSegment = { transfer ->
            metrics.recordVerifiedPeerBytes(transfer.bytes, transfer.relayed)
        },
    ),
)
```

Use `INTERNET` in the host manifest. The SDK merges `ACCESS_NETWORK_STATE` and checks for validated network access and consent before contacting the catalog. An anonymous public library can omit `authorizationToken`. Leave peer delivery disabled until a publisher endpoint and consent flow are available. Android starts catalog loading during selected playback, so startup and warmed items can use the existing source while the catalog loads. Android peer downloads require an unmetered connection. The iOS pool continues to use AVPlayer with the host's authorized source.

### Android seeding

Provide `AndroidPeerSeeding` as `AndroidPeerDelivery.seeding` and supply current user consent through `hasUploadConsent`. Player Pool can offer only approved segments that it has already loaded and verified during playback. The publisher must return a seeding grant and give the signaling token permission to advertise and serve the approved segment keys. Selection, pause, grant expiry and consent changes govern the active seed session. Callbacks can run on a background thread. `onUploadedBytes` reports cumulative transmitted bytes for the active grant.

Seeding defaults to unmetered networks. To allow cellular uploads, request separate user consent through `hasMeteredUploadConsent` and choose a bounded `maxSessionUploadBytes`. Download permissions use the actual unmetered network check. Playback callers continue to supply the same authorized video URL.

## Publisher catalog contract

Configure a fixed HTTPS endpoint. The SDK sends `POST` with `{"version":1,"playlistUrl":"…"}` and an `Authorization: Bearer …` header when the host supplies a current session credential. The endpoint checks the caller's right to watch the requested playlist and content policy. Public titles can use a publisher allowlist. The service can return `204` or a denial for titles without a peer grant. Treat URLs in request and response bodies as confidential, since they can carry short-lived CDN credentials. The SDK disallows redirects and bounds the response to 1 MiB.

| Response field | Expected value |
| --- | --- |
| `version`, `clearHls` | `1` and `true` for supported, shareable clear HLS. Exclude encrypted streams, DRM, playlists and keys from the segment list. |
| `playlistUrl`, `expiresAtMillis` | Exact requested playback URL and a grant expiry within five minutes. |
| `identity` | Immutable `asset`, `version` and publisher-approved swarm `namespace`. |
| `segments` | One to 2,048 segment records with `url`, `rendition`, `id`, `offset`, `length`, `wholeObject` and the lowercase hex `sha256`. Set `wholeObject` only for a complete segment object with offset zero. |
| `signalingOrigin`, `signalingToken` | HTTPS origin for the Content Delivery `/v2/rtc` protocol and an expiring device credential scoped to the approved segment keys. |
| `ice` | `urls` with an explicit TURN endpoint, short-lived `username` and `credential`, and `estimatedRelayCostPerGiB`. |
| `originCostPerGiB` | Publisher's positive origin delivery estimate. The delivery engine admits a relayed connection when its estimated cost is below the origin estimate. |
| `peerTimeoutMillis` | Optional peer attempt cap from 25 to 5,000 ms, defaulting to 2,000 ms. The SDK also limits the attempt to the remaining playback buffer after reserving time for the authorized origin. |
| `allowDownloads`, `allowSeeding` | Grant roles. Peer downloads default to `true`. Seeding defaults to `false` and requires a scoped upload token plus the host's upload consent. A seed grant can set `allowDownloads` to `false` and load its seed bytes through the authorized origin. |

A publisher needs a seed on a separate internet connection for an internet playback check. Authorize the seed for the same rendition, record its upload and the receiver's verified byte count, and confirm playback reaches the corresponding segment. Record whether ICE selected a direct route or TURN. Run the origin-only baseline with the same video and keep local, internet, and physical-device results distinct.

# Verification and rollout status

The Android emulator and iOS simulator exchanged verified bytes over direct ICE and local TURN with the generated HLS fixture. Media3 played the peer-fed fixture. The Android SDK supports receiving and, with scoped publisher grants and upload consent, seeding verified segments during playback. The iOS pool uses AVPlayer with the host's origin.

An authorized publisher trailer reached the Android emulator from ReelSaga running on physical Samsung and OnePlus phones over direct ICE, with matching 275,796-byte uploads and verified downloads. These source-build pilots used cellular on the seed phone and Wi-Fi at the emulator, a test-only software HEVC decoder at the emulator, and local HTTPS catalog and signaling over USB. Hosted publisher services and an internet TURN fallback remain separate deployment work. See the [internet peer playback guide](INTERNET_PEER_PLAYBACK.md).

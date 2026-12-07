# Public Android preview verification — 0.4.29 / build 36

## What ships

- Public application source and signed release APKs for `arm64-v8a`, `x86_64` and universal. See the root [manifest](../release-manifest.json) and [checksums](../SHA256SUMS.txt).
- Third-party soundboard recordings and their playback action are excluded. Four separate synthetic references support speech synthesis and ship with their [provenance](../app/src/main/assets/licenses/voices/synthetic-references-README.md).
- The pinned Pocket TTS archive carries CC-BY-4.0. Its original README is retained unmodified; [sherpa-onnx's upstream correction](https://github.com/k2-fsa/sherpa-onnx/commit/1157b620ac645a2d53e651a6e11e3fa7b9aafd84) confirms its non-commercial sentence was stale. The attribution and license ship with each APK.
- Build inputs remain pinned. Signing keys, machine configuration, generated weights and private test receipts are not in the source snapshot.

## Candidate checks

- All three APKs passed native library and model byte checks, signature verification and 16 KiB native-library alignment. Each had zero `assets/soundboard/` members and no Android `INTERNET` permission. The signer matches the public 0.4.13 APK.
- Android 13 x86_64 emulator: Home 15/15, button actions 24/24, stability controls 5/5 and storage controls 3/3. The latter two used the separate acceptance package. The exact signed x86_64 APK installed, launched, and matched the local SHA-256 on readback.
- Host checks included Omi BLE, capture, composition and companion-policy checks. Native Whisper was rebuilt reproducibly for both supported ABIs. The static site regression passed 18 checks.

This is scoped emulator and host evidence, not a full test-suite result or certification on a physical phone or wearable. BLE radio range, real haptics, screen-off recovery and all-day endurance remain unverified for this build.

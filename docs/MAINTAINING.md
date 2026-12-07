# Maintaining the feature guide

GitHub Pages serves this directory from `main` at https://five0nit.github.io/NotTheOmiAIApp/ . It is plain HTML/CSS with local assets; no install step, framework, client-side JavaScript, analytics or external fonts.

## Files
- `index.html`: feature guide, version availability, setup, privacy, FAQ and metadata.
- `styles.css`: responsive layout, keyboard focus, print and reduced-motion styles.
- `favicon.svg`, `social.png`: original branding assets; no device screenshots or personal data.
- `.nojekyll`: serve files directly.
- `../tests/pages/check_site.py`: dependency-free content, link, asset, privacy and metadata checks.

## Edit and verify
1. Read the current public release and source version separately. Do not imply a development feature is in an older downloadable APK.
2. Verify features against the corresponding app code. Feature areas: MainActivity, LibraryBrowser, LibraryDates, Recordings, OmiSettingsActivity, ButtonActions, OmiCaptureService, OmiBle, NotificationVibrations and OmiNotificationListener. Later-build feature descriptions do not mean those source files are published at that version.
3. Update version badges, availability date, setup and metadata together. Link to an exact release: preview releases may not resolve via `/releases/latest`.
4. Run `python3 tests/pages/check_site.py` from the repository root.
5. Serve `docs/` on loopback, then verify desktop, tablet, 390px and 320px mobile layouts, keyboard navigation, the native FAQ disclosures, anchors and all outbound links. Check both document and text bounds for overflow. Recheck with JavaScript disabled; this site needs none.
6. Scan only the intended public changes for secrets, personal identifiers and private paths. Do not import device receipts or screenshots from a private development checkout.
7. Commit only documentation and its tests. Verify the Pages build and fetch the live HTML/CSS/images; compare their hashes with the commit before announcing publication.

## Release boundaries documented here

- Public application source and signed preview: 0.4.29 / build 36. The feature guide downloads the ARM64 APK; other ABIs are on the release page.
- Keep direct APK links, README, JSON-LD and regression expectations aligned. Verify the exact release assets before advancing download links.
- Third-party soundboard recordings are not distributed. The offline speech synthesizer uses separate synthetic reference voices.
- Keep preview status distinct from stable. Never conflate static, host or emulator verification with wearable, locked-phone or all-day endurance acceptance.

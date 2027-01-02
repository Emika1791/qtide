# Qtide 1.7.8 — Release draft

**Release date:** 2027-01-03
**Baseline:** `v1.7.7`
**Target:** `main`

Qtide 1.7.8 improves Amazon/Apple quality handling and reduces local-server cold-start latency after an Android or OEM process restart.

## Fixed

- Amazon quality requests now normalize correctly before MPD representation selection.
- Amazon Widevine session-limit enforcement no longer opens one session beyond the configured limit.
- Amazon and Apple service names are reported correctly in core metadata and diagnostics.
- Amazon Hi-Res and Lossless requests retain distinct quality tiers.
- Apple cache keys use the effective quality when a track is lossily downgraded.
- Tidal, Qobuz and Deezer provider sessions now have bounded startup warm-up paths when credentials are present. Tidal and Deezer populate their real in-memory session caches; Qobuz prepares its local token/app-pair session state.

## Changed

- The local server enters foreground before binding and retains `START_STICKY` behavior for OS/OEM process restarts.
- Runtime warm-up runs after the socket is available, so `/manifest.json` is not blocked by Python or provider initialization.
- Apple and Amazon Chaquopy modules are loaded in the background only when an existing session/credential is present.
- Backend providers and the protocol layer share one OkHttp client and connection pool.
- Warm-up is idempotent, bounded to approximately 2.5 seconds, and isolated so one provider failure does not stop the server or other providers.
- No startup warm-up performs catalog search, stream resolve, full-track download, or audio decoding.

## Verification

- `:core:compileKotlin` passed.
- `git diff --check` passed.
- Full app tests could not run in the sandbox because Android SDK is unavailable.
- Existing core test compilation still has unrelated `TrackMatcherTest`/Tidal test symbol errors.
- No physical Vivo/Android device test was available; Android Force Stop remains outside app control.

## Release metadata warning

This is intentionally a **draft**. The current tree has `QtideVersion.MANIFEST` and the user-agent at `1.7.8`, but `app/build.gradle.kts` still reports `versionName = "1.7.4"`. Do not publish the APK until the app version metadata is made consistent.

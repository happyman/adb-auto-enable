# SDK 30 build

This branch (`sdk30`) backports adb-auto-enable to Android 11+ (API 30):
minSdk/targetSdk are 30, mDNS discovery has a legacy path for API < 34,
and boot configuration retries 5 times.

## Building with GitHub Actions

The `Build SDK 30 APK` workflow (`.github/workflows/build-apk.yml`) runs on
every push to `sdk30`, on manual dispatch, and on `v*-sdk30*` tags. The APK
is uploaded as a workflow artifact; a tag also creates a GitHub Release.

Signing uses the `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and
`KEY_PASSWORD` repository secrets. Without them the workflow falls back to
a debug APK (applicationId suffix `.debug`).

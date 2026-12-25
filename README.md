# Course Downloader

An Android app that downloads direct file links (MP4, PDF, audio) for offline viewing.
Use it for openly licensed material or files you own. It does not handle DRM, logins, or
streaming playlists (HLS/DASH).

## Features
- Resume with HTTP Range and If-Range, so a changed server file is never spliced together
- Exponential backoff for network errors, 408, 429 and 5xx
- 1, 2 or 4 parallel downloads
- Pause, resume, retry and cancel
- Files kept in app-private storage, with optional copy to Downloads (Android 10+)
- Metrics log per run (time, bytes, speed, retries, failure reason), shareable as CSV

## Layout
- `core/` - download engine, queue and metrics in plain Kotlin, with mock-server tests
- `app/` - WorkManager foreground worker and Compose UI (minSdk 26, targetSdk 35)

## Build
    ./gradlew :core:test :app:assembleDebug

Or download the `debug-apk` artifact from the latest run under **Actions**.

## Benchmarking
Delete earlier copies, clear the metrics, choose a parallel setting, queue the same links,
then share the CSV. Speed is bytes received divided by the elapsed time of that run.

## Limits
- Links must be `https`.
- Android 15 and later limit this kind of background work to 6 hours per day.

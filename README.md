# Badminton Scheduler (Android)

The Badminton Doubles Scheduler as an offline Android app: player registry, skill-balanced schedules with equal games for everyone, scores, standings, fees and penalties, all-time leaderboard, print / PDF, and backup files. It runs the same single self-contained HTML page as the browser version.

**Moving your data over:** in the browser version, Sessions → Export data; send the .json file to the phone; in the app, Sessions → Import data.

## Download

Latest APK: https://github.com/gpguba/BadmintonScheduler/releases/latest/download/BadmintonScheduler.apk

Every push to `main` builds a new APK with GitHub Actions and publishes it as a release. Each build installs over the previous one and keeps the app's data.

## Updating the scheduler

Replace `app/src/main/assets/index.html` with the new version of the page (GitHub's web upload is fine) and commit to `main`. Nothing else needs to change.

## What the Android wrapper adds

`MainActivity` serves the page from `https://appassets.androidplatform.net/` (a host Android reserves for app content) and injects `assets/android-shim.js` before the page's scripts, so things that work in Chrome also work in the app:

- `alert` / `confirm` / `prompt` dialogs (delete, complete, reopen, import)
- file inputs (Import data)
- downloads from `blob:` / `data:` links (Export data) → saved to **Downloads**, with a Share button
- `window.print` (Print / Save as PDF) → Android's print screen
- `wa.me`, `whatsapp://`, Google Sheets and other outside links → open in their own app
- `navigator.share` (text and files), `navigator.clipboard.writeText`, `navigator.wakeLock`
- status and navigation bars take the page's colours
- Back closes the Share view; at the top level it sends the app to the background instead of closing it, so a session in progress stays open

The page makes no network calls. If a later version adds some (e.g. Google Apps Script), they go straight to the network as in a browser.

## Layout

- `app/src/main/assets/index.html` — the scheduler (single self-contained page)
- `app/src/main/assets/android-shim.js` — browser features WebView lacks
- `app/src/main/java/.../MainActivity.java` — WebView host
- `app/src/main/java/.../ShareProvider.java` — hands exported files to the share sheet
- `app/scheduler.keystore` — signing key, kept in the repo so each build installs over the previous one (not a secret; don't reuse it for anything else)

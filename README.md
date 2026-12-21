# Midnight Backup (Android)

An Android app that **backs up a folder you choose to Google Drive automatically every day at a time you choose (default 00:00, midnight)**, keeps only the **last 10 backups** on Drive (deleting the oldest before each new upload), and is engineered to use almost **zero battery** when nothing has changed.

Backups land in a folder called **`AutoBackup`** on your Drive as ZIP files named like `backup-20261221-000500.zip`.

## How it works

At your chosen backup time (default midnight) the app wakes up (via Android's [WorkManager](https://developer.android.com/topic/libraries/architecture/workmanager) — no alarms, no background service, no polling) and:

1. **Re-arms tomorrow's scheduled run first**, so the schedule survives failures and reboots.
2. **Fingerprint-checks your folder** (path + size + modification time of every file — a few seconds of local listing, no file contents read).
   - **Nothing changed → stop.** No network, no ZIP, no upload. This is the common case and costs effectively nothing.
   - **Something changed → continue.**
3. Makes sure the `AutoBackup` folder exists on Drive.
4. Packs the folder into a ZIP (already-compressed media like photos/videos is stored, not re-compressed, to save CPU).
5. **Retention: checks how many backups are on Drive. If there are already 10, the oldest one is deleted.** Then the new backup is uploaded, bringing the total back to exactly 10 — always your 10 most recent nights.
6. Uploads with Drive's **resumable upload** protocol in 8 MB chunks. If the upload is interrupted (Wi-Fi drop, phone off), the next retry asks Drive how many bytes it already has and **resumes from there** instead of starting over.
7. Remembers the folder fingerprint so future unchanged days are skipped at step 2. The app's Status card shows the last backup's time and size.

You can also press **“Run backup now”** in the app any time — it forces a fresh snapshot (and the same keep-last-10 rotation).

## Battery-efficiency design

- **WorkManager constraints, not alarms:** the scheduled job only runs on unmetered Wi-Fi (configurable), with battery not low, and — by default — only when the phone is **idle**, optionally only while charging. Android executes it inside the overnight maintenance window alongside other apps' work, instead of waking the phone specifically for us.
- **No persistent anything:** no foreground service, no boot receiver, no wake locks, no periodic polling. The app's process does not exist between runs.
- **Change detection before network:** unchanged folder = zero radios-on time.
- **Resumable uploads + cached ZIP:** a failed night doesn't waste the megabytes already uploaded.
- **Smart ZIP levels:** photos/videos/archives are stored uncompressed (they wouldn't shrink anyway), saving CPU.
- **Bounded retries:** exponential backoff, at most 5 attempts per night, then it waits for tomorrow.

> **About “exactly 12:00”:** the window opens at your chosen backup time (default 00:00). With *“only when idle”* enabled, Android may start the job a little later, once you’ve put the phone down — that’s deliberate and is what makes it nearly free on battery. If the phone is off or busy at that time, the job runs at the next suitable moment and re-arms for the next day. Exact-to-the-second execution would require exact alarms, which Android restricts precisely because they drain battery and get deferred by Doze anyway. **“Run backup now” is exempt from all of this:** it is an expedited job that starts immediately, foreground or background.

## Privacy

- Uses the **`drive.file`** OAuth scope: the app can only access files **it created** — the `AutoBackup` folder. It cannot see, list or touch anything else in your Drive.
- Your folder stays on your phone; only the ZIP snapshots are uploaded.
- No analytics, no ads, no third-party servers. Drive talks happen directly between your phone and Google.

## Setup

### 1. Get the APK

**Option A — GitHub Actions (no Android Studio needed):**
This repo has a workflow (`.github/workflows/build-apk.yml`) that builds a debug APK on every push. Download it directly from the rolling release (always the newest build; installs as an update over previous builds since the signing key is fixed): **https://github.com/mewsono/tetsforbkp/releases/download/latest/app-debug.apk** — or via the **Actions** tab → latest **“Build APK”** run → **`midnight-backup-debug-apk`** artifact → unzip → install `app-debug.apk`. Allow “install from unknown sources” for your browser/file manager if prompted. Because it's a debug-signed personal build, that's expected for sideloading your own app.

**Option B — Android Studio:**
Open the project in Android Studio (it will offer to create the Gradle wrapper — accept, Gradle 8.9), then **Run** on your phone/emulator, or **Build → Build APK(s)**.

### 2. Create a Google Cloud OAuth client (one time, ~5 minutes)

Sign-in uses your own Google Cloud project, so the app works with your account:

1. Go to [Google Cloud Console](https://console.cloud.google.com/) → create/open a project.
2. **APIs & Services → Library → enable “Google Drive API.”**
3. **APIs & Services → OAuth consent screen:** choose *External*, fill in an app name/support email, add your own Google account as a **test user** (until you publish the consent screen, only listed test users can sign in — that's fine for personal use).
4. **APIs & Services → Credentials → Create credentials → OAuth client ID → Android:**
   - **Package name:** `com.mewsono.midnightbackup`
   - **SHA-1 certificate fingerprint:** this project uses a **fixed personal debug signing key** (`app/debug.keystore`, committed on purpose) for every build — in CI and locally — so the SHA-1 **never changes**. Register this one SHA-1 for all builds:
     `18:1A:F2:0C:A4:11:08:74:BA:34:CD:92:44:05:EC:AE:99:E8:57:C3`
     (Builds from before this fixed key existed used a fresh GitHub-runner key each time. If you still run one of those APKs, its SHA-1 is printed on its Actions run page Summary as `APK signing SHA-1: …` — register that value for that install, or simply update to the latest build and use the fixed SHA-1 above. Each CI run also prints the APK's SHA-1 in its Summary, which should now always match the value above.)
     - If you delete `app/debug.keystore` and build locally, Android falls back to your own machine key at `%USERPROFILE%\.android\debug.keystore` (Windows) or `~/.android/debug.keystore` (macOS/Linux); get that SHA-1 via `keytool -list -v -keystore <file> -alias androiddebugkey` (password `android`; `keytool` is bundled with Android Studio's JBR and with any JDK) or Android Studio's **`signingReport`** Gradle task, and register it too.
     - **Security note:** `debug.keystore` is a *debug-only* key for this personal sideload app (password `android`) — never reuse it for a published/Play Store app, and consider keeping this repository private.
   - If you later build a *release* APK signed with your own key, register that key's SHA-1 as well (you can add multiple Android clients).
5. Save. **No `google-services.json` is needed** for this app (it doesn't use Firebase or ID tokens — only the Drive scope via the Android OAuth client above).

> Skipping step 4 is the #1 cause of “sign-in failed (10)” (`DEVELOPER_ERROR`). If sign-in fails, re-check the package name and SHA-1, and that your account is listed as a test user on the consent screen.

### 3. First use in the app

1. Open **Midnight Backup** → **Sign in with Google** → pick your account → allow the “see files created by this app” permission.
2. **Choose folder** → browse to the folder you want backed up (e.g. `Internal storage/DCIM/Camera` or any folder) → *Use this folder* → allow access. Android remembers this permission across reboots.
3. (Optional) adjust the switches — defaults are the most battery-efficient: Wi-Fi only + idle only.
4. Press **Run backup now** once to verify everything works. Watch the **Run log** at the bottom of the screen; you should see the ZIP being packed, the retention check, and the upload progress. A notification confirms completion.
5. Forget about it. From now on, it runs at your chosen time by itself.

## Settings

| Setting | Default | Effect |
| --- | --- | --- |
| Backup time | 00:00 | Daily scheduled time (local time), changeable in the app via “Change time”. |
| Wi-Fi only | On | Never uploads over mobile data. Off = any connected network. |
| Only when phone is idle | On | Waits for a device-idle moment (cheapest on battery; may start shortly after your backup time). |
| Only while charging | Off | Waits for the charger. Turn on if you charge overnight and want guaranteed power, accepting the job may run later. |

The “keep last 10” count is a single constant: `Prefs.KEEP_COUNT` in
`app/src/main/java/com/mewsono/midnightbackup/Prefs.kt` — change it and rebuild if you ever want a different number.

## Troubleshooting

- **Nothing ran at the scheduled time:** open the app — the **Run log** shows what happened. Common causes: *idle-only* is on and the phone was in use (it runs later), the phone was off (it runs at the next suitable moment), Wi-Fi was off (it waits for Wi-Fi), or battery saver postponed it. Do **not** whitelist the app from battery optimization — WorkManager is designed to work within Doze; whitelisting defeats the battery savings.
- **“Saved folder is no longer accessible”:** Android revoked the folder permission (e.g. folder moved/deleted, or storage reset). Open the app and choose the folder again.
- **App crashes when tapping “Choose folder…”:** install the newest build from the Actions tab (picker-launch and WorkManager failures are now caught and explained instead of crashing, and any remaining crash writes its stack trace into the in-app **Run log**). If it still crashes, open the app, scroll to **Run log**, and copy the `Error in …` / `CRASH …` lines together with your phone model and Android version — that trace pinpoints the exact cause on your device. Also make sure your phone's Files/Documents app isn't disabled.
- **Sign-in fails (error 10 / DEVELOPER_ERROR):** missing/wrong Android OAuth client — re-check package name `com.mewsono.midnightbackup` and your build's SHA-1 (see Setup step 2), and that you're a consent-screen test user.
- **Backup failed with HTTP 403:** open the Run log — the message includes Drive's exact reason. `storageQuotaExceeded` means your Google Drive storage is full (free up space at drive.google.com → Storage, then tap “Run backup now”). `rateLimitExceeded` is temporary and retries automatically. `parentNotAfolder` means something named *AutoBackup* in your Drive is a file, not a folder — rename/delete that file in the Drive app (newer builds verify the folder's mimeType, log what they find, and auto-create a real folder if needed).
- **Sign-in fails for your account only:** until the OAuth consent screen is published, only listed *test users* can sign in. Add your account under **APIs & Services → OAuth consent screen → Test users**.
- **Uploads seem to restart from 0:** they shouldn't — resumable sessions persist. If Drive expires a session after several days offline, one fresh start is unavoidable.
- **Drive storage fills up:** 10 full ZIPs of your folder ≈ 10× the folder size. If your folder is huge, back up a smaller folder or trim `KEEP_COUNT`.

## Project structure

```
app/src/main/java/com/mewsono/midnightbackup/
├── MainActivity.kt     Single-screen UI (account, folder, switches, status, log)
├── BackupWorker.kt     The scheduled job: fingerprint → ZIP → retention → upload
├── Scheduler.kt        Next-run scheduling (custom daily time) + WorkManager constraints
├── DriveClient.kt      Google Drive API v3 REST client (resumable uploads)
├── BackupEngine.kt     Folder walk via SAF, cheap fingerprint, streaming ZIP
├── Auth.kt             Google Sign-In + drive.file OAuth tokens
├── Retention.kt        Pure “keep newest N” policy (unit-tested)
├── MidnightCalc.kt     Pure next-run date math (unit-tested)
├── Prefs.kt            Settings + pending-upload state
├── BackupLog.kt        On-screen run log (+ byte formatter)
└── Notify.kt           Completion/failure notifications
```

Unit tests (`RetentionTest`, `MidnightCalcTest`) run on the JVM: `gradle testDebugUnitTest`.

## Requirements

- Android 8.0+ (API 26+)
- A Google account with Drive enabled, and enough Drive storage for ~10 snapshots of the chosen folder
- JDK 17 + Gradle 8.9 + Android SDK 35 to build (or just use the GitHub Actions APK)

## Limitations (by design)

- Each changed night uploads a full ZIP snapshot of the folder (that’s what makes “keep last 10 snapshots” simple and restorable). The nightly fingerprint check avoids uploading when nothing changed, and interrupted uploads resume — but a small change in a huge folder still re-uploads the whole ZIP. If your folder is many GB and changes constantly, keep that in mind.
- Change detection uses file size + modification time, not a full content hash, to avoid reading every byte nightly (same-size edits with identical timestamps could be missed until something else changes).
- Restoring is manual for now: download a `backup-*.zip` from the `AutoBackup` Drive folder and unzip it.

## License

MIT — do whatever you like with it.

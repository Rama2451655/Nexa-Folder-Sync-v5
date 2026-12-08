# Triovision FolderSync (OneDrive)

Android app: sign in to OneDrive, paste a destination path, pick one or many local folders,
tap **Upload**. Files stream straight to OneDrive - nothing is stored or copied on the phone.

## 1. One-time Azure setup (fixes AADSTS500011)
Entra ID -> App registrations -> app `8fbd7beb-945c-4e8b-b7b8-c83c950f890d`

1. **Authentication -> Add a platform -> Mobile and desktop applications**
   (NOT "Android", NOT "Single-page application").
2. Under *Custom redirect URIs* enter exactly: `folderbridge://auth` -> Configure -> Save.
3. **Advanced settings -> Allow public client flows = Yes** -> Save.
4. **API permissions** (Microsoft Graph, delegated): `Files.ReadWrite`, `offline_access`, `User.Read`.
5. **Supported account types**: if you sign in with both work and personal accounts choose
   "any organizational directory and personal Microsoft accounts". If the app is single-tenant,
   set `TENANT` in `app/build.gradle.kts` to your Tenant ID instead of `common`.

Client ID / tenant / redirect URI live in `app/build.gradle.kts` (`buildConfigField`).

## 2. Build the APK
**Android Studio:** File -> Open this folder -> wait for Gradle sync ->
Build -> Build APK(s). Output: `app/build/outputs/apk/debug/app-debug.apk`.

**No Android Studio:** push this folder to a GitHub repo; the workflow in
`.github/workflows/build.yml` builds the APK (Actions -> latest run -> Artifacts).

## 3. Using the app
1. **Sign in** to OneDrive (once; the session is kept, encrypted).
2. Type or paste the OneDrive destination, e.g. `Documents/Projects/Site1` (blank = OneDrive root).
   Every folder you upload is created *inside* that path, keeping its own name.
3. **Select folders**: pick a location once, then every sub-folder shows as a card with a check box.
   Tick as many as you want (like selecting photos in a gallery), tap the arrow on a card to go
   deeper (ticks are kept), **Select all** ticks everything on the current screen, then **Done**.
4. **Upload**. Live progress, speed and ETA; **Cancel upload** stops it.
   Optional switch: *Skip files already in OneDrive* (same name and size) - re-runs and retries
   only send what is missing.

## Why it is fast
- Many files upload at the same time (12 tiny-file lanes, 4 medium-file lanes, 2 large-file lanes, HTTP/2).
- Folders are scanned with one query per folder instead of one per file, and in parallel.
- All OneDrive folders are created up front, 20 per request.
- Files up to 60 MB go as one streaming PUT (fewest round trips); bigger ones in ~16 MiB chunks; the sign-in token is cached in memory.
- Real speed is still limited by your phone's upload bandwidth.

## Technical notes
- OAuth 2.0 authorization code + PKCE, no client secret. Tokens in EncryptedSharedPreferences.
- Files up to 60 MB: one streaming PUT. Larger: Graph upload session in ~16 MiB chunks.
- Automatic retry/back-off for network errors, HTTP 429 and 5xx; one shared token refresh on 401.
- Existing files with the same name in OneDrive are replaced.
- Android's folder picker cannot select a storage root or the Download folder; pick a subfolder
  inside it and tick the folders you need.
- Uploads run in a foreground service: you can lock the screen, switch apps or close the app. Progress and Cancel are in the notification.

## v2.1 - speed, stability and UI polish
**Smoothness (no lag / frozen screen)**
- UI refresh loop is adaptive (300 ms while uploading, 800 ms idle) and only touches a view when its value changed.
- Typing in the path fields no longer rebuilds the folder list on every key (debounced, saved on leaving the screen).
- Duplicate finder draws 20 groups at a time ("Show more"), loads thumbnails 4 at a time with a memory cache, and scans OneDrive folders in parallel.
- Folder picker: entrance animation plays once per folder instead of on every scroll; cached colours; no flicker.
- Notification updates limited to 1 per second; token store warms up in the background at app start.

**Correctness**
- Upload verification is now one folder listing per OneDrive folder (not one request per file) and still checks every file's size.
- "Skip files already in OneDrive" is on by default and only skips a file when the size matches AND OneDrive's copy is newer than the phone's copy.
- Skipped files now count as verified (a re-run no longer reports "finished with problems").
- A media change during Auto-Sync queues behind the running sync instead of cancelling it.
- Auto-Sync no longer clears your manually chosen Monitored Folders, and no longer re-creates every OneDrive folder on every run.
- Failed large uploads no longer leave their bytes counted in the progress bar.

**UI**
- One consistent dark Obsidian theme (picker cards were white in light mode before).
- Smooth screen transitions, expand/collapse of the path editor, tab slide-fade, Sync/Cancel cross-fade, GPU-layered card animations.

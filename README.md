<p align="center">
  <img src="assets/store_icon_512.png" alt="Get a Job icon" width="96" height="96" />
</p>

<h1 align="center">Get a Job</h1>

<p align="center">
  Track Bangladesh government job circulars, applications, deadlines, and job documents on Android.
</p>

<p align="center">
  <a href="https://github.com/mJNayim/get-a-job/releases/latest">Latest Release</a> ·
  <a href="https://keep.bg5.net/get-a-job/">Website</a> ·
  <a href="https://keep.bg5.net/get-a-job/privacy/">Privacy Policy</a> ·
  <a href="https://keep.bg5.net/get-a-job/terms/">Terms</a> ·
  <a href="https://keep.bg5.net/get-a-job/support/">Support</a>
</p>

---

## Overview

Get a Job is an independent Android app that helps job seekers follow public circulars from Teletalk Alljobs, track applications and exam dates, store portal logins encrypted on-device, and keep job documents organized.

Get a Job is not affiliated with Teletalk Bangladesh Limited or any government agency.

## Interface Language & Requirements

- **Interface language:** English only. (The app recognizes and processes Bengali text inside public job circulars and scanned PDFs via on-device OCR, but the app interface itself is English.)
- **Supported devices:** Android 8.0 (API 26) or newer, **ARM64 (`arm64-v8a`)**.

## Features

- **Daily circular checks** — Monitors public Alljobs listings on a configurable schedule with grouped notifications for new matching posts.
- **Post-level filtering** — Filters individual posts by vacancy count (supports numerals in Bangla and English circular text) and include/exclude keywords.
- **One-post application rule checks** — Examines circular PDFs (including scanned Bengali circulars via on-device OCR) and highlights evidence when a circular restricts applicants to one post.
- **Application tracking** — Follow each job from saved through applied, admit card, written exam, viva, and result, including a 72-hour fee payment countdown.
- **Reusable applicant profile & media checks** — Store personal, address, and education details for reference, and check photos (`300×300` JPG/PNG, max `100 KB`) and signatures (`300×80` JPG/PNG, max `50 KB`) against Alljobs upload requirements.
- **Document organization** — Save and categorize Circulars, Applicant Copies, and Admit Cards with smart import review.
- **Optional Google Drive integration** — Store readable job documents in a `Get a Job` folder and optional app-data backups in a separate private `Get a Job Backups` folder.

## Backups

Get a Job offers two independent backup options:

- **Portable File Backup** — Exports a portable, **unencrypted** backup file (`.gajbackup`) with no Google account, internet connection, password, or encryption key required. Restore works offline on any compatible Android device. **Anyone with access to the file can read its contents**, including saved portal logins, personal profile details, jobs, and settings — store and transfer it carefully. Older encrypted or account-bound backup files are clearly identified during restore and are never silently treated as unencrypted.
- **Google Drive Backup** — Separate cloud backup saved inside a private `Get a Job Backups` folder in your own Google Drive with no Recovery Key or passphrase required. **Not app-layer encrypted:** it may include saved portal logins and personal profile details and relies on your Google account security, Drive sharing permissions, and Google's encryption in transit and at rest. **Do not share the `Get a Job Backups` folder** or download backup files to untrusted devices. Uploaded documents remain separately stored as readable files in `Get a Job`.

## Download & Installation

1. Open the [latest stable release](https://github.com/mJNayim/get-a-job/releases/latest).
2. Download the ARM64 release APK (`getajob-v*-arm64-v8a-release.apk`).
3. Optional: verify its SHA-256 checksum against `SHA256SUMS.txt` or `release-manifest.json` attached to the release.
4. Open the APK on your Android device and approve installation from your browser or file manager if prompted.

## In-App Updates

Get a Job checks this repository's [GitHub Releases](https://github.com/mJNayim/get-a-job/releases) anonymously — no GitHub account is required:

- Automatic checks run periodically in the background when enabled, with a manual check option in **More → Updates**.
- When a newer stable release is available, a notification appears with an **Update** action.
- Downloads are restricted to this repository's official HTTPS release assets and verified for integrity, compatibility, and signing certificate before the Android installer opens.

## Privacy

On-device application records, portal logins, and profile details stay encrypted locally in the app's database. There are **no ads or in-app analytics** and no developer-operated accounts or servers. **Portable File Backup** exports are **unencrypted** and readable by anyone with access to the file. **Google Drive Backup** is **not** app-layer encrypted and depends on your Google account security and Drive sharing permissions, as described above. Read the full [Privacy Policy](https://keep.bg5.net/get-a-job/privacy/) and [Terms](https://keep.bg5.net/get-a-job/terms/).

## Build & Test (Developers)

Requires **JDK 21** and **Android SDK Platform 36** (`minSdk 26`, `targetSdk 35`), with `sdk.dir` configured in a gitignored `local.properties`.

```powershell
# Run unit tests
.\gradlew.bat testDebugUnitTest

# Build debug APK
.\gradlew.bat assembleDebug
```

To configure release signing locally, create a gitignored `keystore.properties` file containing `storeFile`, `storePassword`, `keyAlias`, and `keyPassword`. Never commit keystores, signing passwords, OAuth secrets, backup files, or `local.properties`.

If you build your own signed APK and want to use optional Google Drive sign-in, register your APK's package name (`com.getajob.tracker`) and signing certificate SHA-1 in your own Google Cloud Console Android OAuth client with the Google Drive API enabled.

## Reporting Issues & Support

- **Bugs and feature requests:** Open an issue on [GitHub Issues](https://github.com/mJNayim/get-a-job/issues) with your Android version, app version, and steps to reproduce.
- **Privacy or security reports:** Email [mjnayim@gmail.com](mailto:mjnayim@gmail.com).

Never attach passwords, Teletalk User IDs, NID numbers, SMS messages, or personal backup files to public issues or emails.

## License

All rights reserved. No open-source license has been added to this repository.

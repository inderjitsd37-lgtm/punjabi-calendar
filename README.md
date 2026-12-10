# ਪੰਜਾਬੀ ਕੈਲੰਡਰ · Punjabi Calendar

An offline-first **Nanakshahi & Gregorian Punjabi Calendar** available both as an **installable PWA** (GitHub Pages) and a lightweight **Android `.apk`** (built automatically via GitHub Actions).

## Features
- **Nanakshahi + Gregorian Calendar** — toggle between Gregorian Month view and Desi Month (Chet–Phagan) view.
- **Gurmukhi (ਪੰਜਾਬੀ) & English** instant language switch.
- **Sangrand, Puranmashi (🌕), Massya (🌑)** with IST peak timings.
- **Gurpurabs & Punjabi Festivals** — Vaisakhi, Lohri, Maghi, Basant Panchami, Holi, Hola Mohalla, Teeyan, Rakhri, Dussehra, Karwa Chauth, Bandi Chhor Divas / Diwali, Guru Nanak Dev Ji Gurpurab, and all major Gurpurabs.
- **Date Converter** — Gregorian ↔ Nanakshahi (Desi) date converter.
- **Personal Notes & Reminders** — saved locally on your device.
- **Reminder notifications** (Android) for Gurpurabs, festivals, Sangrand and your notes — also a day before, no internet needed.
- **Home-screen widget** (Android) with today's Desi date and the next Gurpurab.
- **Local time abroad** — Sankranti / Puranmashi / Massya moments also shown in the phone's own time zone.
- **Gurpurab history**, **On this day in Sikh & Punjab history**, and a link to **today's Hukamnama Sahib (SGPC)**.
- **Yearly Jantri** — save as PDF or print.
- **Calendar feeds** for Google Calendar / iPhone / Outlook (`calendar/*.ics`, rebuilt by the Pages workflow).
- **Backup & restore** of notes and settings.
- **Live Update** (Android) — the newest page from GitHub Pages is used without a new APK.
- **4 languages**: ਪੰਜਾਬੀ, English, हिन्दी, شاہمکھی — and adjustable text size.

## Releasing (maintainer notes)
- `APP_VERSION` / `APP_BUILD` in `index.html` = the web page version; `versionCode` / `versionName` in `android/app/build.gradle` = the APK.
- `version.json` → `version` / `build` / `apkUrl` describe the **APK** (old app versions read these); `webVersion` / `webBuild` describe the **page** for Live Update; `minNativeBuild` = the oldest APK `versionCode` the page works with. Only raise `build` after the release APK exists.
- A page change that needs new Android code must raise `<meta name="min-native-build">` in `index.html` and `minNativeBuild` in `version.json`.

## How to Publish on GitHub
1. Push this repository to GitHub (`main` branch).
2. **Live Web App (PWA):** Go to **Settings → Pages → Build and deployment → Source: GitHub Actions**. Within ~1 minute your app is live at `https://<your-username>.github.io/<repo-name>/` — open it in Chrome on Android and tap **Install**.
3. **Download Android APK:** Go to the **Actions** tab → open the latest **Build Android APK** run → download **PunjabiCalendar-APK** (`PunjabiCalendar.apk`) and install on Android.
4. **Public APK Release Link:** Push a version tag (`git tag v1.0.0 && git push origin v1.0.0`) to automatically create a public **GitHub Release** with `PunjabiCalendar.apk` attached!

# ਪੰਜਾਬੀ ਕੈਲੰਡਰ · Punjabi Calendar

An offline-first **Nanakshahi & Gregorian Punjabi Calendar** available both as an **installable PWA** (GitHub Pages) and a lightweight **Android `.apk`** (built automatically via GitHub Actions).

## Features
- **Nanakshahi + Gregorian Calendar** — toggle between Gregorian Month view and Desi Month (Chet–Phagan) view.
- **Gurmukhi (ਪੰਜਾਬੀ) & English** instant language switch.
- **Sangrand, Puranmashi (🌕), Massya (🌑)** with IST peak timings.
- **Gurpurabs & Punjabi Festivals** — Vaisakhi, Lohri, Maghi, Basant Panchami, Holi, Hola Mohalla, Teeyan, Rakhri, Dussehra, Karwa Chauth, Bandi Chhor Divas / Diwali, Guru Nanak Dev Ji Gurpurab, and all major Gurpurabs.
- **Date Converter** — Gregorian ↔ Nanakshahi (Desi) date converter.
- **Personal Notes & Reminders** — saved locally on your device.

## How to Publish on GitHub
1. Push this repository to GitHub (`main` branch).
2. **Live Web App (PWA):** Go to **Settings → Pages → Build and deployment → Source: GitHub Actions**. Within ~1 minute your app is live at `https://<your-username>.github.io/<repo-name>/` — open it in Chrome on Android and tap **Install**.
3. **Download Android APK:** Go to the **Actions** tab → open the latest **Build Android APK** run → download **PunjabiCalendar-APK** (`PunjabiCalendar.apk`) and install on Android.
4. **Public APK Release Link:** Push a version tag (`git tag v1.0.0 && git push origin v1.0.0`) to automatically create a public **GitHub Release** with `PunjabiCalendar.apk` attached!

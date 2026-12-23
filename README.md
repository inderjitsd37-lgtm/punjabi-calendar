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
- **Live Update signing:** after every change to `index.html`, run `tools/sign-page.sh` (on the maintainer's phone, where the private key lives) and commit `index.html.sig`. `tools/verify-page.sh` checks the signature with the public key inside the app; GitHub runs it on every pull request ("Check Live Update signature") and before every Pages deploy, so an unsigned page is never published. Never commit or share the private key.
- `APP_VERSION` / `APP_BUILD` in `index.html` = the web page version; `versionCode` / `versionName` in `android/app/build.gradle` = the APK.
- `version.json` → `version` / `build` / `apkUrl` describe the **APK** (old app versions read these); `webVersion` / `webBuild` describe the **page** for Live Update; `minNativeBuild` = the oldest APK `versionCode` the page works with. Only raise `build` after the release APK exists.
- After every change to `index.html`, raise `APP_BUILD`, `webBuild` and the cache name in `sw.js` together: phones ignore a page whose build is not higher. `node tools/check-page-version.js` checks this, and GitHub runs it on every pull request.
- A page change that needs new Android code must raise `<meta name="min-native-build">` in `index.html` and `minNativeBuild` in `version.json`.
- Every pull request builds a test APK: open the PR's **Checks → Build Android APK → Artifacts → PunjabiCalendar-TEST**. It installs as a separate app, "Punjabi Calendar TEST", with its own data. Uninstall an older test app first if Android refuses the new one. It cannot test the in-app APK update, and Live Update should be turned off in its Settings when testing page changes.
- Only `release.yml` is meant to use the signing key, in the protected `release` environment. `tools/check-signing-guard.js` catches common mistakes, such as a signing secret in another workflow or a removed certificate check. It is not a complete security boundary: its known bypasses are listed at the top of that file. Review every change under `.github/` and `tools/` by hand.

### One-time signing setup (BEFORE pushing any release tag)
1. In **Settings → Environments**, create an environment named `release`. Add yourself as a **required reviewer**, and under **Deployment branches and tags** allow only the tag pattern `v*`. If a tag is pushed before this exists, GitHub creates the environment without protection.
2. Add all four secrets to that environment, not to the repository: `PROD_ANDROID_KEYSTORE_BASE64`, `PROD_ANDROID_KEYSTORE_PASSWORD`, `PROD_ANDROID_KEY_ALIAS`, `PROD_ANDROID_KEY_PASSWORD`.
3. Run a protected trial release: tag a commit on `main` that contains `release.yml` with a `-test` tag that matches `versionName` (for example `v1.7.1-test`), approve it, and check that the APK is signed and published as a pre-release. Install it on a test phone and open it once with no internet.
4. Do **not** delete the old repository-level signing secrets (`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`) until that trial succeeds. Then you **must** delete them, before the final release. Until they are gone, a `v*` tag on an older commit still runs the old workflow, which signs and publishes without approval.

### Release checklist (APK)
0. Check that the one-time signing setup above is complete. Do not push a release tag before it is.
1. Merge the pull request into `main` (the page goes live on GitHub Pages; Live Update reaches APKs that have it). Wait until phones run the new page through Live Update without problems **before** building an APK with it: if the page built into an APK cannot start, Live Update cannot repair that phone.
   - Check `versionCode` in `android/app/build.gradle` on that commit. It must be higher than in every APK published before, including `-test` ones. The release workflow checks `versionName` but **not** `versionCode`.
2. Tag that commit on `main` and push the tag: `git tag v1.5.0 && git push origin v1.5.0`. The tag must match `versionName`. Then open **Actions → Release signed APK**, check the tag and commit, and approve the `release` deployment. Wait until the workflow has attached `PunjabiCalendar.apk` to the release. Install that APK, check its version, and open it once with no internet.
3. Only then update `version.json`: `version`, `build` (= `versionCode`), `apkUrl`, `releaseUrl`, `date`, titles and notes. Now older apps offer the update.
4. Tags with a dash (`v1.6.0-test`) are published as pre-releases automatically, so they are never "latest".

### If a published page is broken
- **Pause it first:** set only `webBuild` in `version.json` back to the last good build and merge that. No new signature is needed. Phones that do not have the bad page yet will not download it; phones that already have it, and the website, are not changed. The page check shows a warning while Live Update is paused.
- **Then publish a corrected page with the next number:** if 25 is bad, use 26 for `APP_BUILD` and `webBuild`, rename the cache in `sw.js`, and sign `index.html` again with the same key. Never reuse 25: a phone that marked it as bad does not accept that number again.
- **Do not raise `min-native-build` or `minNativeBuild`** in a corrected page, or older APKs stay on the broken one.
- A Live Update page that cannot start is dropped after two failed starts, and the app goes back to the page inside the APK. A page that starts but has a bug stays until the higher build arrives. Phones check at startup, at most once every 6 hours, or from Settings.
- If an announced **APK** is bad, put the previous `version`, `build`, `apkUrl` and `releaseUrl` back in `version.json` to stop offering it. Phones that already installed it need an APK with a higher `versionCode`.

### Security
- Turn on two-factor login for the GitHub account and protect the `main` branch: whoever can push to `main` can change the page every installed app runs (Live Update).
- The Android WebView blocks all network and file access for the page itself; updates and downloads go through Java only.

## How to Publish on GitHub
1. Push this repository to GitHub (`main` branch).
2. **Live Web App (PWA):** Go to **Settings → Pages → Build and deployment → Source: GitHub Actions**. Within ~1 minute your app is live at `https://<your-username>.github.io/<repo-name>/` — open it in Chrome on Android and tap **Install**.
3. **Install the Android app:** download `PunjabiCalendar.apk` from [GitHub Releases](https://github.com/inderjitsd37-lgtm/punjabi-calendar/releases/latest). Do not install APKs from the **Actions** tab: they are test builds.
4. **Publish a new APK:** follow the release checklist above. Pushing a version tag and approving it creates a public **GitHub Release** with `PunjabiCalendar.apk` attached.

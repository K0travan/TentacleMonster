# Custom MangaFire Extension for DropSauce / Mihon

An English-only (`en`) Mihon/Keiyoushi-compatible extension for `https://mangafire.to`, configured to build via GitHub Actions and publish an HTTPS extension repository to GitHub Pages for **DropSauce's sandboxed extension installer**.

## Project Structure

- `src/en/mangafire/build.gradle.kts` — Extension metadata (`name`, `versionCode`, `contentWarning`, `lang = "en"`, `baseUrl`, `deeplink`).
- `src/en/mangafire/src/eu/kanade/tachiyomi/extension/en/mangafire/`
  - `MangaFire.kt` — Main `KeiSource` implementation (popular, latest, search, details, chapters/volumes, pages, and preferences).
  - `VrfSigner.kt` — Signs `/api/*` requests with the `vrf` query parameter required by MangaFire.
  - `ChallengeSolverInterceptor.kt` + `assets/solver.html` — Handles MangaFire's shape-selecting WAF captcha (`waf_pass`) via WebView + OpenCV.js when enabled in extension settings.
  - `Dto.kt` — JSON response DTOs and mappers (`SManga`, `SChapter`).
  - `Filters.kt` — Search filters (content rating, type, genres, themes, status, year, min chapters, sort).
- `.github/workflows/build-and-publish.yml` — Compiles the release APK and deploys `index.json`, `index.min.json`, `repo.json`, icon, and APK to GitHub Pages.
- `.github/scripts/build_pages.py` — Generates the DropSauce/Mihon repository indexes and extracts the APK's SHA-256 signing fingerprint.

## How DropSauce Sandbox Works

When **Private/Sandbox Install** is enabled in DropSauce, DropSauce:
1. Requires an **HTTPS** repository URL (`index.json` or `index.min.json`).
2. Downloads the signed extension APK (targeting Mihon extension lib ABI `1.4`–`1.6`; this build uses `1.6`).
3. Copies and verifies the signed APK inside DropSauce's private app storage (`filesDir/exts/<packageName>.ext`) and loads it dynamically without installing it as a system Android app.
4. Enforces matching signing certificates when updating an already-installed sandbox extension (so configuring a persistent signing key secret is strongly recommended).

## Setup & Deployment

### 1. Push to GitHub

Create a new GitHub repository and push this project to the `main` branch.

### 2. Enable GitHub Pages

In your GitHub repository:
1. Open **Settings → Pages**.
2. Under **Build and deployment → Source**, select **GitHub Actions**.

### 3. Configure a Persistent Signing Key (Recommended)

Without a persistent signing key, GitHub Actions falls back to an ephemeral debug keystore on each run, which means updates won't match the previous APK's signature in DropSauce's sandbox.

Generate a keystore once on your machine (or anywhere with `keytool`):

```bash
keytool -genkeypair -v \
  -keystore signingkey.jks \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -alias mangafire
```

Base64-encode `signingkey.jks`:

```bash
base64 -w 0 signingkey.jks
```

Add these **4 Repository Secrets** under **Settings → Secrets and variables → Actions**:
- `SIGNING_KEY` — Base64 output of `signingkey.jks`
- `ALIAS` — Key alias (e.g. `mangafire`)
- `KEY_STORE_PASSWORD` — Keystore password
- `KEY_PASSWORD` — Key password

*(Keep `signingkey.jks` safe and never commit it to Git — `*.jks` is already in `.gitignore`.)*

### 4. Run the Workflow

Push a commit to `main` (or run **Actions → Build and Deploy Extension Repo → Run workflow**).

### 5. Install in DropSauce Sandbox

1. Open DropSauce and ensure sandbox/private extension installation is enabled in settings.
2. Go to **Settings → Extensions (Extension Stores) → `+`**.
3. Paste your GitHub Pages store URL:
   ```
   https://<your-github-username>.github.io/<your-repo-name>/index.json
   ```
   *(Or `.../index.min.json` for the legacy index format.)*
4. Search for **MangaFire** in the catalog and tap **Install**.

## Customizing the Extension

- **Change version when releasing an update:** Bump `versionCode` in `src/en/mangafire/build.gradle.kts`.
- **Avoid source ID conflicts with Keiyoushi:** This extension uses package `eu.kanade.tachiyomi.extension.en.mangafire` (distinct from Keiyoushi's `.all.mangafire`). If you want a separate MangaFire entry in DropSauce that doesn't share the same `sourceId` as Keiyoushi's English MangaFire, set a different `name` (e.g., `"MangaFire Custom"`) or `versionId = 2` inside the `source { ... }` block in `src/en/mangafire/build.gradle.kts`.

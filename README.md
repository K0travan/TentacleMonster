# TentacleMonster Extensions

A multi-extension repository for **DropSauce** (sandbox & system installs) and **Mihon** / Tachiyomi-compatible readers. Every extension placed under `src/<lang>/<name>/` is automatically compiled, signed, and published to GitHub Pages inside one unified extension store.

## Repository URL for DropSauce

Add this store URL in **DropSauce → Settings → Extensions (Extension Stores) → `+`**:

```
https://k0travan.github.io/TentacleMonster/index.json
```

*(Legacy format also available at `https://k0travan.github.io/TentacleMonster/index.min.json`.)*

## Included Extensions

- `src/en/mangafire` — **MangaFire** (`en`, `https://mangafire.to`, `/api/v2` + HMAC `vrf` + AES-256-GCM decryption + optional WebView WAF challenge solver).

## Project Structure

- `src/<lang>/<name>/` — Individual extensions (automatically discovered by `settings.gradle.kts` and CI).
- `core/`, `compiler/`, `stub/`, `lint-rules/`, `common/` — Shared Keiyoushi/Mihon extension SDK and KSP compiler (`extensionLib = 1.6`, compatible with DropSauce `1.4`–`1.6`).
- `.github/workflows/build-and-publish.yml` — Dynamically builds every `src/*/*/build.gradle.kts` extension on push to `main` and deploys the combined repository to GitHub Pages.
- `.github/scripts/build_pages.py` — Collects all built APKs and icons and generates `index.json`, `index.min.json`, `repo.json`, and `index.html`.

## How to Add a New Extension

1. Create a directory `src/<lang>/<ext_name>/` (for example, `src/en/mysite/`).
2. Add `src/<lang>/<ext_name>/build.gradle.kts`:
   ```kotlin
   import io.github.keiyoushi.gradle.api.ContentWarning

   plugins {
       alias(kei.plugins.extension)
   }

   keiyoushi {
       name = "MySite"
       versionCode = 1
       contentWarning = ContentWarning.SAFE

       source {
           lang = "en"
           baseUrl = "https://example.com"
       }
   }
   ```
3. Add your Kotlin source class under `src/<lang>/<ext_name>/src/eu/kanade/tachiyomi/extension/<lang>/<ext_name>/MySite.kt`:
   ```kotlin
   package eu.kanade.tachiyomi.extension.en.mysite

   import keiyoushi.annotation.Source
   import keiyoushi.source.KeiSource
   // ...

   @Source
   abstract class MySite : KeiSource() {
       // Implement getPopularMangaList, getLatestMangaList, getSearchMangaList,
       // getMangaUpdate, getPageList, etc.
   }
   ```
4. *(Optional)* Add custom launcher icons at `src/<lang>/<ext_name>/res/mipmap-xxxhdpi/ic_launcher.png` (falls back to `core`'s default icon if omitted).
5. Push to `main` — GitHub Actions will build **all** extensions in `src/` and update `index.json` automatically.

## Persistent Signing Key (Recommended for Updates)

Without a persistent keystore secret, GitHub Actions falls back to an ephemeral debug key on each run, which requires uninstalling and reinstalling extensions in DropSauce's sandbox when updating.

Generate a keystore once and add these **4 Repository Secrets** under **Settings → Secrets and variables → Actions**:
- `SIGNING_KEY` — Base64 output of `base64 -w 0 signingkey.jks`
- `ALIAS` — Key alias
- `KEY_STORE_PASSWORD` — Keystore password
- `KEY_PASSWORD` — Key password

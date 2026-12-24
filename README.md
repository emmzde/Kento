# Kento

A native Android chat client for language models. You bring the API key, or point it at a server you run. Kento has no accounts and no server of its own: requests go from the phone straight to the provider, and the history stays on the phone.

[Download the APK](https://github.com/emmzde/Kento/releases/latest) · [Add to Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fapp%2F%7B%22id%22%3A%22dev.kento.app%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Femmzde%2FKento%22%2C%22author%22%3A%22emmzde%22%2C%22name%22%3A%22Kento%22%7D) · [What's new in 1.0](docs/release-1.0.0.en.md) · [По-русски](docs/release-1.0.0.ru.md)

Android 8.0+, ARM. English and Russian.

<p align="center">
  <img src="docs/screenshots/welcome.png" width="200" alt="Welcome screen">
  <img src="docs/screenshots/chat.png" width="200" alt="A chat">
  <img src="docs/screenshots/web-search.png" width="200" alt="An answer with web sources">
  <img src="docs/screenshots/branches.png" width="200" alt="Second version of an answer">
</p>

## Install

Take `Kento.apk` from [Releases](https://github.com/emmzde/Kento/releases/latest). Compare its SHA-256 with the one in the release notes if you want to be sure of the file.

**Coming from the 0.6.0 APK on GitHub?** That one was signed with a debug key, so Android will not install 1.0.0 over it. Save a backup in 0.6.0 (Settings → Backup), uninstall it, install 1.0.0 and restore the backup. API keys are not part of a backup; enter them again.

## Start

1. **Settings → Connections → Add connection.** Pick a provider or enter your own address, then paste the key. On a phone `127.0.0.1` is the phone itself, not your computer.
2. **Check connection**, then choose a model.
3. Write a message. Your provider bills you for requests, including retries, comparisons and background work such as chat titles.

## What it does

- **Branches.** Edit a question or retry an answer and the old version stays. Send one question to two or three models and continue with the answer you like.
- **Web search** through DuckDuckGo without a key, or Tavily, Brave, Serper, Exa and SearXNG. Kento opens the pages, and every answer keeps its sources.
- **Files.** Photos, PDF, DOCX, text, code, audio. OCR runs on the phone.
- **Voice.** Dictation (Android, offline Whisper or a cloud service), read-aloud and a voice mode.
- **Memory.** Facts about you live in a dossier you can read, edit and delete. Temporary chats leave nothing behind.
- **Assistants, prompt templates, MCP servers and skills**, with a permission for every tool.
- **Spending** by provider, model, chat and kind of request, with daily and monthly limits. Estimates are marked as estimates.
- **Rendering.** Markdown, tables, code, LaTeX and Mermaid, all offline. Export to Markdown, JSON or PDF.
- **Backups** with an optional password, an app lock, and a page that lists what goes to which service.

<p align="center">
  <img src="docs/screenshots/attachments.png" width="200" alt="Attachments and actions">
  <img src="docs/screenshots/connections.png" width="200" alt="List of providers">
  <img src="docs/screenshots/spending.png" width="200" alt="Spending and limits">
  <img src="docs/screenshots/settings.png" width="200" alt="Settings">
</p>

## Providers

| Service | How it was tested |
|---|---|
| Gemini, Groq, OpenRouter, Refuseless | Real accounts: model list, streaming, a tool call (24 December 2026) |
| Tavily, Wikipedia, reading web pages | Real requests |
| DuckDuckGo | Recorded and simulated pages; the test network does not resolve its address |
| OpenAI, Anthropic, DeepSeek, Mistral, Ollama | Recorded and simulated responses only |
| Qwen, Kimi, GLM, MiniMax, xAI, Fireworks, Cerebras, DeepInfra, Nebius, SiliconFlow | Addresses and request format from their documentation |
| LM Studio, llama.cpp, vLLM, LocalAI, Jan | Same |
| Your own address, One API, New API, LiteLLM Proxy, HTTP and SOCKS5 proxies | Simulated servers |
| Brave, Serper, Exa, image generation, OpenAI Realtime, Gemini Live, cloud speech, MCP | Simulated servers |

If something you use does not work, [open an issue](https://github.com/emmzde/Kento/issues).

Model limits and prices that a provider does not publish come from [models.dev](https://models.dev/) and [LiteLLM](https://github.com/BerriAI/litellm).

## Privacy

- Keys and connection settings are encrypted with a key from Android Keystore. Chats are in a regular database inside the app's private storage.
- A message goes to the provider together with the recent history, attachments and facts it needs. Search engines get only the query. Pages are loaded directly, so sites see your IP address.
- No analytics and no crash reporting. The error log stays on the phone until you share it.
- A backup without a password is a plain ZIP: anyone with the file can read it.

[Details](PRIVACY.md) · [Security](SECURITY.md) · [Contributing](CONTRIBUTING.md) · [Changelog](CHANGELOG.md)

## Project structure

```
Kento/
├── app/                    entry point: MainActivity, navigation, welcome screen
│   └── src/androidTest/    UI journeys against MockWebServer, Room migration tests
├── core/
│   ├── text/               i18n: tr("…") lookups, English strings
│   └── ui/                 theme, shared Compose components, icons
├── llm/                    provider protocols and compatibility profiles, independent of Android
├── data/                   everything below the UI
│   ├── db/                 Room entities, DAOs, migrations (schemas in data/schemas)
│   ├── net/                provider clients, streaming, catalogues, usage and failover
│   ├── tools/              tool-call loop between the model and local tools
│   ├── web/                search engines, page fetch and extraction, web tools
│   ├── memory/             context layout, chat summaries, dossier, memory_search
│   ├── media/              OCR, PDF, audio, Whisper, image generation, gallery
│   ├── settings/           DataStore settings, encrypted key storage
│   ├── backup/             export / import
│   └── cpp/                JNI bridge to whisper.cpp
├── feature/
│   ├── chat/               chat screen, composer, streaming Markdown, history drawer
│   └── settings/           settings pages, dossier editor, error journal
└── tools/                  emulator launcher and test scripts (PowerShell), bench helpers
```

Dependencies go one way: `feature/*` → `data` → `:llm` and `core/*`. `app` wires them together.

Stack: Kotlin 2.2, Jetpack Compose (Material 3), Room 2.8 + KSP, DataStore, OkHttp, kotlinx.serialization,
WorkManager, CommonMark, jsoup, PDFBox, Tesseract4Android, whisper.cpp.

## Building

Requirements:

- JDK 17
- Android Studio with AGP 8.13 support, or the command-line SDK with platform 36
- NDK 26.3.11579264 and CMake 3.22.1 (SDK Manager → SDK Tools)

```sh
git clone https://github.com/emmzde/Kento.git
cd Kento
cp local.properties.example local.properties   # set sdk.dir, or let Android Studio create it
./gradlew assembleDebug
```

The APK ends up in `app/build/outputs/apk/debug/`. On Windows use `gradlew.bat`. The first build downloads the
whisper.cpp sources and English and Russian OCR data, then verifies their pinned SHA-256 hashes.
The optional Whisper speech model is a separate in-app download, not part of the APK.

Other build types:

- `assembleQa` — debuggable package for instrumentation. Do not use its speed to judge the optimized release.
- `assembleTrial` — local ARM performance build with release optimizations and the debug signing key. **Kento Trial** (`dev.kento.app.trial`) has its own storage, separate from Kento and Kento QA. It is not a public release. Use synthetic test data.
- `assemblePreview` — minified emulator build signed with the debug key. Unlike Trial, it uses the main application ID and cannot update a release signed with a different certificate.
- `assembleRelease` — minified; signed only if `KENTO_KEYSTORE` or `~/.kento/keystore.properties` points to a
  keystore (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`), unsigned otherwise.

On Windows, `Kento.cmd` boots an emulator, installs the preview build and opens the app.

### Tests and release checks

```sh
./gradlew -Pkento.skipSigning=true testDebugUnitTest :llm:test lintDebug
./gradlew -Pkento.skipSigning=true :app:assembleQa :app:assembleQaAndroidTest
./gradlew -Pkento.skipSigning=true :app:connectedQaAndroidTest
```

Use a disposable emulator for the instrumentation suite. QA uses a separate application ID (`dev.kento.app.qa`) and synthetic accounts. Dedicated destructive QA tests, system dialogs, screenshots and performance measurements require explicit test arguments. Do not run test setup against a personal installation.

On Windows, `tools\Test-Kento.ps1 -Unit` runs all JVM suites. For Android, `tools\Test-Kento.ps1 -Serial emulator-5554` targets a selected test emulator. These checks opt out of loading release signing properties. The helper intentionally builds native code only for the selected test ABI; use a normal `assembleQa` without ABI overrides to build a cross-device QA APK.

Live tests are skipped by default. They can incur real charges. The optional public OpenRouter catalog check uses `KENTO_VERIFY_PUBLIC_CATALOG=1` and sends no key. Never include a real `.env`, signing key, conversation backup or raw private log in a commit or bug report.

The Android workflow runs JVM tests, debug assembly and lint on pull requests and main. Tags additionally build an unsigned verification APK and SHA-256 file. Signing stays local. The release asset name is `Kento.apk`; an unsigned CI artifact is not an update for an existing signed installation.

Before handing off any APK on Windows, check the **packaged** manifest, signer, supported libraries and bundled assets. These checks do not install or publish anything:

```powershell
.\gradlew.bat "-Pkento.skipSigning=true" :app:assembleQa
.\tools\Test-KentoPackage.ps1 -Variant qa -Apk .\app\build\outputs\apk\qa\app-qa.apk
.\gradlew.bat "-Pkento.skipSigning=true" :app:assembleTrial
.\tools\Test-KentoPackage.ps1 -Variant trial -Apk .\app\build\outputs\apk\trial\app-trial.apk
.\tools\Test-KentoPackage.ps1 -Apk .\dist\Kento.apk -Reference .\dist\Kento-0.6.0-release.apk
```

Android rejects `testOnly` APKs opened through the normal installer. Do not distribute an emulator-only build even if it worked during instrumentation. The separate **Kento QA** app is for controlled testing with synthetic data. Use a verified, signed release for personal accounts.

## License

[MIT](LICENSE). Bundled components retain their own licenses. See [speech, OCR and model directory notices](data/src/main/assets/licenses) and the notices distributed with the offline renderer.

# Contributing to Kento · Как помочь проекту

Bug reports, tests, translations and focused pull requests are welcome in Russian or English.
Можно писать по-русски или по-английски. Для сообщения об ошибке выберите русский шаблон,
укажите версию приложения и Android, шаги и ожидаемый результат. Не прикладывайте ключи,
переписку, резервные копии и полные журналы.

## Report a problem

1. Search [existing issues](https://github.com/emmzde/Kento/issues) first. For a new report, choose
   [English](https://github.com/emmzde/Kento/issues/new?template=bug_en.md) or
   [Русский](https://github.com/emmzde/Kento/issues/new?template=bug_ru.md).
2. Give the shortest reproducible example, Kento and Android versions, model/provider if relevant,
   and what changed since the last known working build. Use synthetic inputs.
3. Inspect and redact every attachment. The issue is public. For a possible security problem
   use [SECURITY.md](SECURITY.md), not the public bug template.

## Work locally

Use JDK 17, Android SDK platform 36 and build tools 36.0.0, NDK 26.3.11579264 and CMake 3.22.1.
Let Android Studio create `local.properties` or copy `local.properties.example` and set the SDK
directory. The first build fetches pinned native sources and OCR assets. No provider key or release
keystore is required. Use the included wrapper (`gradlew.bat` instead of `./gradlew` on Windows).

```sh
./gradlew :app:assembleDebug
./gradlew --continue :llm:test testDebugUnitTest lintDebug
```

Use a disposable emulator with **no personal data** for the QA package. Instrumented tests may
replace fixture settings and delete test data. Do not target a phone containing the user’s chats.

```sh
./gradlew :app:connectedQaAndroidTest
```

For a fast iteration on tools or research, use just the local fixtures:

```sh
./gradlew :data:testDebugUnitTest --tests 'dev.kento.data.tools.*' --tests 'dev.kento.data.web.DeepResearchTest'
```

Keep live and benchmark opt-ins off. Do not send real prompts, tokens, files, or provider calls
in a normal test run. Reproduce protocol issues with a minimal sanitized fixture and MockWebServer.
Do not include `.env`, `local.properties`, signing files, APKs or device logs in your change.

## Before opening a pull request

- Keep changes scoped. Explain user-visible behavior, relevant tradeoffs and any migration.
  Link the issue and describe how to verify the result. List the tests you ran, failures and
  anything left untested; distinguish mock coverage from live provider checks.
- Put provider wire logic in `llm`, persistence and integrations in `data`, shared components in
  `core` and screen logic in `feature`. Keep provider-specific response fields bound to their
  original connection and model. Do not add unapproved external calls or default-on telemetry.
- For a Room schema change, add a migration, export the updated schema and test an upgrade with
  existing data. Do not replace migration errors with destructive recreation.
- Add UI text through `tr` in Russian and provide matching English entries, preserving placeholders.
  Check both languages, accessibility labels, dark theme, narrow widths and keyboard visibility.
  Use invented content for any screenshots.
- Document the license, origin, version and integrity check for new binary or model assets.
  The project is [MIT-licensed](LICENSE); third-party notices must stay intact.
- Keep the default workflow safe: an ordinary contribution does not require a release tag,
  publication credentials or signing material.

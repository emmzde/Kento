# Kento: обновления и проверка файла

[English instructions](#english) · [Заметки 1.0.0](release-1.0.0.ru.md) · [Release notes](release-1.0.0.en.md)

## На телефоне

1. Откройте [GitHub Releases проекта](https://github.com/emmzde/Kento/releases) и проверьте номер стабильного выпуска. Для 1.0 и последующих выпусков имя файла одно: `Kento.apk`. В старых выпусках встречаются другие имена.
2. Сравните SHA-256 файла с контрольной суммой именно этого выпуска. Для обновления поверх старой версии также нужна прежняя подпись. APK 0.6.0 с GitHub был подписан отладочным ключом, поэтому 1.0.0 на него не встанет: [что делать](release-1.0.0.ru.md#если-у-вас-стоит-060-с-github). В остальных случаях, если Android отказывается обновлять приложение, не удаляйте его: после удаления локальные чаты и ключи могут быть потеряны.
3. При встроенной проверке Kento запрашивает сведения о последнем стабильном выпуске у GitHub. GitHub видит IP-адрес. Еженедельная проверка по умолчанию выключена. Kento не устанавливает APK самостоятельно.

### Через Obtainium

[Добавить Kento в Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fapp%2F%7B%22id%22%3A%22dev.kento.app%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Femmzde%2FKento%22%2C%22author%22%3A%22emmzde%22%2C%22name%22%3A%22Kento%22%7D) или вручную укажите источник `https://github.com/emmzde/Kento` на экране добавления приложения. Ссылка открывает страницу-переходник Obtainium. Проверьте адрес репозитория и пакет `dev.kento.app` до подтверждения.

Оставьте предварительные выпуски выключенными. Если нужно отсеять дополнительные варианты APK, укажите фильтр имени `^Kento\.apk$`. Для выпусков до 1.0 он не подходит. Автоматические установки в Obtainium регулируются настройками самого Obtainium.

Эта сборка не распространяется через IzzyOnDroid. У каталога есть отдельные [правила для ИИ-приложений](https://izzyondroid.org/docs/general/AppInclusionPolicy/#ai-policy).

## English

1. Check the latest stable version on the [project's Releases page](https://github.com/emmzde/Kento/releases). The asset name for 1.0 and later is `Kento.apk`. Older assets may have different names.
2. Compare the download's SHA-256 with that release's checksum. In-place upgrades also require the same signing certificate. The 0.6.0 APK from GitHub was signed with a debug key, so 1.0.0 cannot go over it: [what to do](release-1.0.0.en.md#if-you-have-060-from-github). In any other case, if Android rejects the update, do not uninstall the existing app: doing so can erase local data and keys.
3. Kento's own update check requests the latest stable release from GitHub, which sees your IP address. Weekly checks are off by default. Kento does not install an APK itself.

[Add Kento to Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fapp%2F%7B%22id%22%3A%22dev.kento.app%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Femmzde%2FKento%22%2C%22author%22%3A%22emmzde%22%2C%22name%22%3A%22Kento%22%7D) via the Obtainium redirect page, or paste `https://github.com/emmzde/Kento` into Add App. Check the repository and the package `dev.kento.app` before confirming. Keep prereleases off. If a release has multiple APKs, the filename filter `^Kento\.apk$` selects the 1.0+ release asset. This filter excludes older asset names. Obtainium manages its own automatic installation settings.

## Release verification

Run these read-only checks in the download directory. The second command uses Android SDK Build Tools.

```powershell
Get-FileHash -Algorithm SHA256 -LiteralPath .\Kento.apk
apksigner verify --print-certs .\Kento.apk
```

The file hash changes with each build. Compare the signer certificate's SHA-256 to a trusted previous APK, not to the new file hash.

Before tagging, check that the artwork matches the current build, `fastlane/metadata/android/{en-US,ru-RU}/changelogs/12.txt` matches version code 12, and the release includes the signed APK, checksum and notes. After publication:

- Verify `https://github.com/emmzde/Kento/releases/latest/download/Kento.apk` resolves to the correct release asset.
- A stable tag such as `v1.0.0` should be newer than `0.6.0`, equal to `1.0.0` and older than `1.0.1`. A missing APK must not yield a fabricated download link.
- Check Obtainium detects the package, version and signature before authorizing an install. No release tag, upload or store request is performed by these instructions.

IzzyOnDroid is **not** a supported distribution channel for this build. See [the repository's AI policy](https://izzyondroid.org/docs/general/AppInclusionPolicy/#ai-policy).

References: [GitHub asset links](https://docs.github.com/en/repositories/releasing-projects-on-github/linking-to-releases), [Obtainium links](https://wiki.obtainium.imranr.dev/deep_links/), [APK filtering](https://wiki.obtainium.imranr.dev/sources/), [fastlane metadata](https://docs.fastlane.tools/actions/supply/).

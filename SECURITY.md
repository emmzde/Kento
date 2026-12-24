# Security policy · Безопасность

## Report privately

Do not describe a suspected vulnerability in a public issue, pull request, screenshot or
review. Open [Kento’s Security tab](https://github.com/emmzde/Kento/security) and use
**Report a vulnerability** if available. If that option is missing, ask the maintainer for
a private channel in a public issue **without any details about the problem**. Wait for that
channel before sending the report. See [GitHub’s private reporting guide](https://docs.github.com/en/code-security/security-advisories/guidance-on-reporting-and-writing-information-about-vulnerabilities/privately-reporting-a-security-vulnerability).

Include the Kento version, Android version, affected feature, expected versus observed
behavior and likely impact. Use a made-up account and invented examples. Never send actual
API keys, tokens, credentials, signing material, chat databases, unredacted logs or backups.
Do not test against other people’s accounts, devices or services.

If a secret was exposed, revoke it at the issuing service first. Removing it from the app
or editing an issue cannot revoke copies. Check the provider’s usage history before
configuring a replacement. Use the latest signed release when verifying a fix; the project
does not promise backports for old builds.

## Что отправить

Если вы заметили проблему с безопасностью, не описывайте её в открытом issue или PR.
На [вкладке Security](https://github.com/emmzde/Kento/security) выберите **Report a vulnerability**,
если кнопка доступна. Иначе публично попросите приватный канал связи без описания проблемы.
Дождитесь ответа и передайте детали лично.

Укажите версии Kento и Android, затронутую функцию, ожидаемое и фактическое поведение,
возможные последствия. Покажите пример с вымышленными данными. Не отправляйте ключи, токены,
пароли, переписку, базы данных, полные журналы или резервные копии. Проверяйте только на своих
устройствах и тестовых учётных записях.

Если ключ уже раскрыт, отзовите его у провайдера и проверьте расход. Простого удаления ключа
из приложения или сообщения недостаточно.

## Trust boundaries

- **Storage.** Android Keystore protects the key used to encrypt the settings profile with
  AES-GCM. That profile includes configured API keys, MCP headers and access tokens.
  This is not database encryption. Chats, attachments and locally generated files require
  the protection of the device and its screen lock. Files you share or save outside the app
  may remain after deleting the chat or app.
- **Network.** A configured model receives the context needed for its request. Search engines,
  web pages, transcription and image services, and enabled MCP servers have separate destinations.
  Only connect endpoints you trust. Use HTTPS; local HTTP endpoints are not encrypted.
  See [the privacy notice](PRIVACY.md) before enabling optional features.
- **Tools.** Review the server, tool and arguments before approving a call. A remote server’s
  read-only annotation is a claim, not a guarantee. Treat model output, imported skills
  and retrieved pages as untrusted. Skill scripts do not run. An explicit confirmation is
  required for external actions after reading external content in the same reply.
- **Distribution.** Use developer-signed APKs from [project releases](https://github.com/emmzde/Kento/releases).
  Do not replace a trusted app with an unrelated build to sidestep a signature mismatch.
  Build and CI artifacts are not a substitute for the developer-signed release.

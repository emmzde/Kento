# Kento 1.0 · Privacy and data flows

[По-русски](#ru)

Kento is an Android client. It does not require a Kento account or route your conversations through a Kento server. **Local history does not mean local inference.** Each service you select can process and retain what you send under its own terms. A gateway may forward requests to other companies. A local chat server is an option, not a model bundled in the app.

Before sending sensitive content, check **Settings → Privacy** and the connections assigned to each model role. Check the current chat, assistant and fallback as well. A connection proxy is not a VPN for the whole app. Services can see network information such as an IP address, the requested URL and relevant headers. Use HTTPS. If you choose HTTP on a local network, other parties on that network may be able to read the traffic, including credentials.

## What can leave your device

| When | Recipient and data |
| --- | --- |
| Send a message | The selected model receives your message, instructions and the relevant part of the current branch. This can include a summary, assistant or skill instructions, selected facts from memory, time, attachment content, search results and tool output. Comparing models sends context to several destinations. If fallback is enabled, another connection can receive the request when the first fails before the answer starts. |
| Generate titles, summaries or memory | The background role can receive excerpts of a conversation, including for fact extraction when memory is enabled. This can run after you leave the chat. A separate role can mean a different provider. |
| Attach a file or use the camera | Kento works with private copies. It can extract text, run English/Russian OCR or transcribe audio locally. The model may receive text, a transcript, filenames, photo metadata, images or an entire PDF, depending on the request and model. Local OCR does not keep the extracted text out of a message. Image generation and editing send the prompt and any reference images to their assigned service. Downloading a result can contact a separate image host. |
| Dictate or talk | Local recognition uses an available on-device Android recognizer or a downloaded Whisper model. Choosing to download Whisper contacts Hugging Face for model files, not for transcription. With cloud recognition configured, the speech service receives recorded audio and may receive a short hint from earlier dictation. Its connection test sends half a second of synthetic silence and may be billed. |
| Read aloud or start a voice session | System reading uses an installed offline Android voice. Cloud reading sends the cleaned answer text to the speech synthesis service in parts. In ordinary voice mode, the recognized text becomes a message in the current chat. A separate Gemini Live or OpenAI Realtime session streams audio to that service until stopped, without importing the open chat history. Opening the voice screen via the assistant, tile or widget does not itself start recording. The device's speech engines are separate software. |
| Search, open links or research | The search engine (DuckDuckGo, Brave, Tavily, Serper, Exa or your SearXNG server) receives a query and applicable filters. A query generated from a conversation can include personal information. Wikipedia may also receive queries. Hosts of pages, site icons and access rules receive web requests. For a missing page, the Internet Archive may receive its URL. Search results and page excerpts can be sent back to the model. DuckDuckGo's browser view can store cookies. |
| Use external tools or skills | An enabled MCP server receives requests, tool arguments and configured authorization. Tool results can return to the model. Review permissions, including actions you allowed without further prompts. OAuth may open the authorization service in a browser. Importing a skill from GitHub contacts GitHub. Its instructions can become model context. |

A temporary chat is excluded from normal history, memory extraction and user backups. The app uses working storage and removes temporary conversations on exit or during recovery. **It is not an anonymous session.** Service requests, usage totals, caches and diagnostic records can still exist.

## Connections, updates and reports

- The app can refresh a configured provider's available models when the list is stale. Connection, balance and compatibility checks contact the selected service. Probes with synthetic test content can incur charges.
- Manually refreshing the built-in model information contacts [models.dev](https://models.dev/api.json) and GitHub's raw content service for model information, pricing and licenses. This is separate from downloading a provider's model list.
- App update checks query the [latest GitHub release](https://api.github.com/repos/emmzde/Kento/releases/latest) manually or, if you opt in, weekly. The weekly check is off by default. The check does not send chats or provider keys and does not install an update.
- A report link can open GitHub in your browser with app and Android version information. The app does not automatically attach the local journal. Review reports, copied logs and screenshots before sharing them.

## What stays on the device

- **Settings and credentials:** the profile book in DataStore is encrypted with AES-GCM using a key in Android Keystore. It includes configured service keys, proxy credentials and tool authorization. Loss of the device key can prevent recovery of the settings.
- **Conversation data:** Room stores chats, branches, reasoning, references, research steps, facts, folders, tags, usage and cost records, indexes and caches. Private files include attachment copies, drafts, images and downloaded speech models. These are **not** covered by the settings encryption. Kento does not separately encrypt the chat database or media.
- **Diagnostics:** an app-private, unencrypted error journal rotates at about 256 KiB. Encrypted request history keeps a rolling seven-day reliability window (up to 512 attempts), including model, endpoint, timings, errors and usage. Enabling detailed request logging can retain excerpts of requests and replies (up to 24 records, 12,000 characters each). Clearing the excerpts does not erase aggregate statistics. Known secrets are masked, not all personal information. Cleanup is not an instant deletion guarantee.
- **Device controls:** the app lock uses Android authentication, not a password for the chat database. Screen capture protection is a separate switch. Kento disables automatic Android backup and excludes app data from its backup and transfer rules. Your own exports are outside those rules.

## Copies and deletion

The default backup is a **readable ZIP**. Optional password protection uses PBKDF2-HMAC-SHA256 and AES-256-GCM. Kento cannot recover the password. Copies include ordinary chats and branches, attachments and file drafts, memory, usage and selected settings. Service keys, proxy sign-in details, custom authentication headers, OAuth credentials, diagnostic logs and downloaded models are excluded. Masking known secrets cannot sanitize arbitrary free text or files. Restore only archives you trust. Existing chats are kept. Enter credentials again and review imported addresses and proxies.

Chat exports, memory exports, shared files, clipboard contents and gallery copies can be read by the destination you select, including a cloud storage provider. Deleting a chat does not necessarily erase saved facts, logs, statistics or these copies. Review them separately.

**Settings → Privacy → Delete all data** requires two confirmations. It stops work, removes the settings key and asks Android to clear Kento's local data, including chats, attachments, logs and downloaded models. The app closes. If necessary, clear Kento's storage in Android settings. Neither action deletes original files, external copies or a provider's records. Revoke keys and tool access with their issuers.

<a id="ru"></a>

# Kento 1.0 · Конфиденциальность и передача данных

Kento работает без аккаунта Kento и не пересылает переписку через собственный сервер. **Локальная история не означает, что модель отвечает на телефоне.** У каждого выбранного сервиса свои правила хранения и обработки данных. Шлюз может передавать запросы другим компаниям. Можно подключить свой локальный сервер, но сама чат-модель в приложение не встроена.

Перед отправкой личных данных откройте **Настройки → Конфиденциальность**. Проверьте роли моделей, настройки чата и ассистента, запасное подключение. Прокси подключения не действует на всё приложение. Сервису видны сетевые данные, включая IP-адрес, запрошенный URL и заголовки. Используйте HTTPS. При HTTP в локальной сети другие участники сети могут прочитать трафик, в том числе ключи.

## Что может уйти с телефона

| Действие | Кому и что передаётся |
| --- | --- |
| Сообщение | Модель получает текст, инструкции и нужную часть текущей ветки. В контекст могут попасть сводка, настройки ассистента, инструкции навыка, факты из досье, время, содержимое вложений, результаты поиска и инструментов. При сравнении моделей контекст уходит нескольким получателям. Если настроен резерв и первый сервис не начал ответ, запрос может уйти на запасное подключение. |
| Заголовки, сводки и память | Фоновая модель может получить фрагменты переписки, в том числе для извлечения фактов при включённой памяти. Это возможно после выхода из чата. У фоновой роли может быть другой провайдер. |
| Файлы и камера | Kento работает с собственными копиями. Текст документов, распознавание русского и английского текста на снимках и расшифровка аудио могут обрабатываться локально. В зависимости от запроса и возможностей модели ей передаются текст, расшифровка, названия файлов, метаданные фото, изображения или целый PDF. Локальное распознавание не исключает отправку результата модели. Сервис создания или правки изображений получает описание и выбранные фотографии. Готовая картинка может загружаться с другого сайта. |
| Диктовка | Без облачной роли используется доступный локальный распознаватель Android или скачанный Whisper. При скачивании модели Kento обращается к Hugging Face за файлами, не передавая запись. Облачный распознаватель получает запись и может получить короткую подсказку из предыдущей диктовки. Проверка отправляет полсекунды искусственной тишины и может быть платной. |
| Озвучка и голосовой разговор | Для системной озвучки нужен установленный офлайн-голос Android. Облачный синтез получает очищенный текст ответа по частям. В обычном диалоге распознанная фраза становится сообщением текущего чата. Отдельный сеанс Gemini Live или OpenAI Realtime передаёт звук выбранному сервису до остановки, без истории открытого чата. Само открытие экрана через помощника, плитку или виджет не включает запись. Речевые службы Android являются отдельными программами. |
| Поиск, чтение ссылок и исследование | Поисковик (DuckDuckGo, Brave, Tavily, Serper, Exa или ваш SearXNG) получает запрос и применимые фильтры. Если запрос составлен по разговору, он может содержать личные данные. Запросы могут уходить и в Википедию. Сайты получают запросы страниц, значков и правил доступа. Адрес исчезнувшей страницы может передаваться в Internet Archive. Выдержки из страниц и результаты могут вернуться модели. Браузерное окно DuckDuckGo может сохранять cookie. |
| Внешние инструменты и навыки | Включённый MCP-сервер получает запросы, аргументы инструментов и настроенные данные авторизации. Результаты могут уйти модели. Проверьте разрешения, особенно действия без повторного вопроса. При OAuth в браузере может открыться сервис авторизации. Импорт навыка из GitHub обращается к GitHub. Инструкции навыка могут попасть в контекст модели. |

Временные чаты не попадают в обычную историю, извлечение фактов и резервные копии. Kento использует рабочее хранилище и удаляет временные беседы при выходе или при восстановлении после сбоя. **Это не анонимный режим:** у сервисов могут остаться запросы, а на устройстве могут сохраниться расходы, кэши и диагностические записи.

## Подключения, обновления и отчёты

- Kento может обновлять устаревший список моделей у настроенного провайдера. Проверки подключения, баланса и совместимости обращаются к соответствующему сервису. Пробы на тестовых данных могут стоить денег.
- Ручное обновление встроенного справочника обращается к [models.dev](https://models.dev/api.json) и к GitHub за данными моделей, ценами и лицензиями. Это не то же самое, что загрузка списка моделей подключения.
- Проверка версии запрашивает [последний релиз GitHub](https://api.github.com/repos/emmzde/Kento/releases/latest) вручную или раз в неделю, если вы это включили. По умолчанию еженедельная проверка выключена. Переписка и ключи провайдеров при этом не отправляются. Проверка не устанавливает новую версию.
- Ссылка на отчёт может открыть GitHub в браузере с версиями Kento и Android. Журнал автоматически не прикладывается. Перед отправкой просмотрите текст, скопированные логи и снимки экрана.

## Что хранится на телефоне

- **Настройки и учётные данные.** Книга профилей в DataStore зашифрована AES-GCM с ключом в Android Keystore. В ней находятся ключи сервисов, авторизация прокси и инструментов. При потере ключа устройства настройки могут стать недоступными.
- **Содержимое бесед.** В Room хранятся чаты, ветки, рассуждения, ссылки, ход исследований, факты, папки, теги, расходы, индексы и кэши. В закрытом каталоге приложения находятся копии вложений, черновики, картинки и скачанные речевые модели. Шифрование настроек **не распространяется** на эти данные. Отдельного шифрования базы чатов и файлов в Kento нет.
- **Диагностика.** Локальный журнал ошибок не зашифрован. При размере около 256 КиБ он обновляется. Зашифрованная история хранит недавние попытки запросов за семь дней (до 512), включая модель, адрес, время, ошибки и расход. Если включить подробное журналирование, сохраняются фрагменты запросов и ответов (до 24 записей по 12 000 символов). Очистка фрагментов не стирает статистику. Маскируются известные ключи, а не все личные данные. Устаревшие записи могут удаляться не сразу.
- **Защита устройства.** Блокировка приложения использует проверку личности средствами Android, а не пароль для базы. Запрет снимков экрана включается отдельно. Kento отключает автоматическое резервирование Android и исключает свои данные из системных правил копирования и переноса. Ваши собственные выгрузки этими правилами не защищены.

## Копии и удаление

Обычная резервная копия представляет собой **читаемый ZIP**. По желанию можно включить защиту паролем (PBKDF2-HMAC-SHA256 и AES-256-GCM). Восстановить забытый пароль нельзя. Копия включает обычные чаты с ветками, вложения и файловые черновики, досье, расход и часть настроек. Ключи сервисов, логин и пароль прокси, пользовательские заголовки авторизации, учётные данные OAuth, журналы и скачанные модели не переносятся. Маскировка известных ключей не может очистить произвольный текст и файлы. Восстанавливайте только доверенные архивы. Уже имеющиеся чаты сохраняются. Введите ключи заново и проверьте адреса и настройки прокси.

Выгрузки чатов и досье, отправленные файлы, буфер обмена и картинки в галерее доступны выбранному получателю, в том числе облачному хранилищу. Удаление чата не обязательно очищает сохранённые факты, журналы, статистику и такие копии. Проверьте их отдельно.

**Настройки → Конфиденциальность → Удалить все данные** требует двух подтверждений. Kento останавливает работу, убирает ключ настроек и запрашивает у Android очистку локальных данных, включая чаты, вложения, журналы и скачанные модели. Приложение закрывается. При необходимости очистите хранилище Kento через настройки Android. Оригиналы файлов, внешние копии и сведения у провайдеров не удаляются. Ключи и доступ инструментов отзывайте в самих сервисах.

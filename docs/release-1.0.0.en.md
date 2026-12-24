# Kento 1.0.0

[По-русски](release-1.0.0.ru.md) · Android 8.0+, ARM

Version 0.6 worked with one provider. Now you can connect as many as you like: OpenAI, Anthropic, Gemini, DeepSeek, OpenRouter, Groq, Mistral, Ollama, about twenty more ready-made addresses, or your own server.

## If you have 0.6.0 from GitHub

That APK was signed with a debug key, so 1.0.0 cannot be installed over it:

1. In 0.6.0 open Settings → Backup and save the file.
2. Uninstall 0.6.0 and install `Kento.apk`.
3. Restore the backup. API keys are not in it, so enter them again.

Later versions will install over 1.0.0.

## What's new

- **Branches.** Edit a question or retry an answer and the previous version stays. One question can go to two or three models at once.
- **Tidier chats.** Folders, tags, an archive, search across the history and inside a chat. A temporary chat stays out of the history, the dossier and backups.
- **Spending** by provider, model, chat and kind of request, with daily and monthly limits.
- **Sources.** Each answer shows the pages Kento opened. Deep research makes a plan, runs several searches and checks the quotes.
- **Tools.** MCP servers, skills and a calculator, each with its own permission.
- **Assistants and templates.** Every assistant has its own instructions, model and memory. Insert templates with `/`.
- **Voice.** Read-aloud and a voice mode, Quick Settings tiles, a widget, and Kento as the default assistant.
- **Files.** DOCX, text and code in addition to PDF, photos and audio. Kento is in the system share menu.
- **Privacy.** An app lock, password-protected backups and a list of what goes where.
- **Looks.** A new typeface and refreshed screens, Mermaid diagrams, export to Markdown, JSON and PDF.

## Fixed since 0.6.0

- The app closed when a reply was stopped right after sending.
- Searching the chat list could close the app on texts with the letter “İ”.
- A very large number in the answer limit turned into one token.
- The backup and dossier pages closed the app on phones without a system file picker.
- With a light system theme the app opened with a white flash.

## Good to know

Kento has no chat model of its own; you need a provider or a server. Gemini, Groq, OpenRouter and Refuseless were tested with real accounts, the others with recorded responses: see [the list in the README](../README.md#providers). Battery use, the microphone and the assistant gesture depend on the phone.

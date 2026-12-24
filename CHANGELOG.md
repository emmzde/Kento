# Changelog

## 1.0.0 · 2026-12-24

[Release notes](docs/release-1.0.0.en.md) · [Что нового](docs/release-1.0.0.ru.md).

### Chat and models

- Keep multiple encrypted connections and choose models separately for chat, background work, images and voice.
- Add Chat Completions, Responses, Messages, Gemini and Ollama protocols, regional presets, local servers and manual profiles. The README lists what was tested against real accounts.
- Save edits and alternate replies as branches. Compare responses, switch models mid-chat, and browse folders, tags, archived chats and search results.
- Add assistants, skills and prompt templates with variables. Set memory preferences for individual chats or use temporary chats.
- Show context, response timing, usage and cost by connection, model or conversation. Set daily and monthly spending limits.

### Tools, media and Android

- Add permission-aware tools, MCP connections, multi-step research and source cards with verifiable quotes.
- Render diagrams offline and preview HTML in isolation. Export a chat as Markdown, JSON or PDF.
- Receive Android shares, browse saved media and import documents. Add speech playback, voice conversations, a Quick Settings tile, a widget and an assistant entry point.
- Keep the OLED redesign, Nunito Sans and the Russian and English interface.

### Privacy, upgrades and delivery

- Add an app lock, screenshot protection, a per-destination privacy summary and a two-confirmation reset.
- Offer encrypted backups and read earlier backup formats. Migrate Room schemas through version 13 and settings to a multi-connection book.
- Add manual and opt-in weekly update checks. Keep release signing local and the public APK name stable for Obtainium.
- Add Android CI, device tests, issue templates and release metadata in two languages.

### Fixes since 0.6.0

- Keep the app running when a reply is stopped before Android has started its background service, and when the shared page renderer dies.
- Search the chat list safely in texts with letters that grow in lower case, such as “İ”.
- Read an oversized answer limit as “as long as possible” instead of one token.
- Report a missing system file picker on the backup and memory pages instead of closing the app.
- Keep the root cause of an error in the local journal.
- Open on black instead of a white flash when the system theme is light.

## 0.6.0

Last published baseline for the 1.0 upgrade. See [the 0.6.0 release](https://github.com/emmzde/Kento/releases/tag/v0.6.0).

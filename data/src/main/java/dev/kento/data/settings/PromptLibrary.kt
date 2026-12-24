package dev.kento.data.settings

import kotlinx.serialization.json.*
import java.util.UUID

/** Portable prompt-only format. External IDs are never trusted as local primary keys. */
object PromptLibrary {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    fun validate(prompt: PromptTemplate): Boolean = prompt.name.isNotBlank() && prompt.name.length <= 100 &&
        prompt.name.none(Char::isISOControl) && prompt.text.isNotBlank() && prompt.text.length <= 64_000 &&
        prompt.variables().size <= 40
    fun import(raw: String): List<PromptTemplate> {
        require(raw.length <= 2 * 1024 * 1024)
        val root = json.parseToJsonElement(raw)
        val list = if (root is JsonArray) root else {
            require(root.jsonObject["version"]?.jsonPrimitive?.int == 1)
            root.jsonObject.getValue("prompts").jsonArray
        }
        require(list.size in 1..500)
        return list.map { item ->
            val obj = item.jsonObject
            val title = obj.getValue("name").jsonPrimitive.also { require(it.isString) }
            val text = obj.getValue("text").jsonPrimitive.also { require(it.isString) }
            PromptTemplate(UUID.randomUUID().toString(), title.content.trim(), text.content).also { require(validate(it)) }
        }.distinctBy { it.name to it.text }
    }
    fun export(book: ProfileBook): String {
        val prompts = book.prompts
        require(prompts.size in 1..500 && prompts.all(::validate))
        val secrets = book.secrets()
        require(prompts.none { p -> secrets.any { it in p.text || it in p.name } })
        return json.encodeToString(buildJsonObject {
            put("version", 1)
            putJsonArray("prompts") {
                for (p in prompts) addJsonObject { put("name", p.name); put("text", p.text) }
            }
        })
    }
    fun merge(current: List<PromptTemplate>, imported: List<PromptTemplate>): List<PromptTemplate> {
        val keys = current.mapTo(mutableSetOf()) { it.name to it.text }
        val added = imported.filter { keys.add(it.name to it.text) }
        require(current.size + added.size <= 500)
        return current + added
    }
}

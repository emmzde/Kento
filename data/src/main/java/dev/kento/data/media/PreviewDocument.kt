package dev.kento.data.media

import org.jsoup.Jsoup

/** A static copy. CSP goes before any model content; the host enforces the same rules independently. */
fun previewDocument(source: String, external: Boolean): String {
    require(source.length <= 700_000)
    val document = Jsoup.parse(source)
    document.outputSettings().prettyPrint(false)
    document.select("script, noscript, meta, base, iframe, frame, frameset, object, embed, applet, portal, template, foreignObject, audio, video").remove()
    document.select("form").unwrap()
    val https = if (external) " https:" else ""
    document.select("link").forEach { if (!external || !it.attr("rel").equals("stylesheet", true)) it.remove() }
    for (node in document.allElements) {
        for (attr in node.attributes().asList().toList()) {
            val key = attr.key.lowercase()
            val value = attr.value.trim()
            if (key.startsWith("on") || key in setOf("target", "download", "ping", "srcdoc", "srcset", "autofocus", "action", "formaction", "xlink:href"))
                node.removeAttr(key)
            if (key == "src" || key == "href") {
                val anchor = node.normalName() == "a" && key == "href"
                val allow = if (anchor) value.startsWith("https://", true) || value.startsWith("http://", true)
                    else external && value.startsWith("https://", true) || value.startsWith("data:image/", true) || value.startsWith("#")
                if (!allow) node.removeAttr(key)
            }
        }
    }
    val csp = "default-src 'none'; base-uri 'none'; form-action 'none'; frame-src 'none'; object-src 'none'; " +
        "style-src 'unsafe-inline'$https; img-src data:$https; font-src data:$https; connect-src 'none'; script-src 'none'"
    return "<!doctype html><html><head><meta charset=\"utf-8\">" +
        "<meta http-equiv=\"Content-Security-Policy\" content=\"$csp\"><meta name=\"referrer\" content=\"no-referrer\">" +
        "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
        document.head().html() + "</head>" + document.body().outerHtml() + "</html>"
}

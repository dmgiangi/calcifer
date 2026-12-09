package io.calcifer.hibi.demo

import android.app.LocaleManager
import android.content.Context
import android.icu.text.MessageFormat
import android.util.JsonReader
import android.util.JsonToken
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.text.FieldPosition
import java.util.Locale

internal const val HIBI_CATALOG_SCHEMA = 1
internal const val HIBI_CATALOG_MAX_BYTES = 64 * 1024
private val catalogKey = Regex("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+")
private val argumentName = Regex("[A-Za-z][A-Za-z0-9_]*")

internal fun selectHibiLocale(context: Context): String {
    val manager = context.getSystemService(LocaleManager::class.java)
    val override = manager.applicationLocales
    val system = manager.systemLocales
    return selectHibiLocale(List(override.size(), override::get), List(system.size(), system::get))
}

internal fun selectHibiLocale(override: List<Locale>, preferences: List<Locale>): String =
    override.ifEmpty { preferences }.firstNotNullOfOrNull { locale ->
        locale.language.takeIf { it == "it" || it == "en" }
    } ?: "en"

internal class HibiTemplate(private val pattern: String) {
    val arguments: Map<String, HibiArgumentKind> = TemplateContract(pattern).parse()

    fun format(locale: Locale, values: Map<String, Any>): String {
        require(values.keys == arguments.keys) { "Hibi message arguments do not match its catalog" }
        require(arguments.all { (name, type) -> type != HibiArgumentKind.Plural || values[name] is Number })
        return MessageFormat(pattern, locale).format(values, StringBuffer(), FieldPosition(0)).toString()
    }
}

internal enum class HibiArgumentKind { Plain, Plural }

/** Validate the v1 subset before passing a pattern to ICU. Nested plurals are not supported. */
private class TemplateContract(private val text: String) {
    private var index = 0
    private val arguments = mutableMapOf<String, HibiArgumentKind>()

    fun parse(): Map<String, HibiArgumentKind> {
        require(text.isNotBlank() && text.indices.none { at ->
            val ch = text[at]
            ch == '\u0000' ||
                (ch.isHighSurrogate() && text.getOrNull(at + 1)?.isLowSurrogate() != true) ||
                (ch.isLowSurrogate() && text.getOrNull(at - 1)?.isHighSurrogate() != true)
        })
        message(inPlural = false)
        return arguments.toMap()
    }

    private fun message(inPlural: Boolean) {
        while (index < text.length) {
            when (text[index++]) {
                '{' -> argument(inPlural)
                '}' -> {
                    require(inPlural)
                    return
                }
                '\'' -> {
                    val next = text.getOrNull(index)
                    require(next != '\'' && next != '{' && next != '}' && !(inPlural && next == '#'))
                }
            }
        }
        require(!inPlural)
    }

    private fun argument(inPlural: Boolean) {
        val name = identifier()
        val kind = if (consume('}')) HibiArgumentKind.Plain else {
            require(!inPlural && consume(',') && identifier() == "plural" && consume(','))
            val forms = mutableSetOf<String>()
            while (!consume('}')) {
                val selector = identifier()
                require((selector == "one" || selector == "other") && forms.add(selector) && consume('{'))
                val start = index
                message(inPlural = true)
                require((start until index - 1).any { !text[it].isWhitespace() })
            }
            require(forms.size == 2)
            HibiArgumentKind.Plural
        }
        val previous = arguments.put(name, kind)
        require(previous == null || previous == kind)
    }

    private fun space() {
        while (index < text.length && text[index] in " \t\r\n") index++
    }

    private fun consume(char: Char): Boolean {
        space()
        if (text.getOrNull(index) != char) return false
        index++
        return true
    }

    private fun identifier(): String {
        space()
        val match = requireNotNull(argumentName.matchAt(text, index))
        index += match.value.length
        return match.value
    }
}

internal class HibiCatalogSnapshot(
    val locale: String,
    val revision: Long,
    val templates: Map<String, HibiTemplate>,
) {
    private val formatLocale = Locale.forLanguageTag(locale)

    fun format(message: HibiMessage): String = checkNotNull(templates[message.key]) {
        "Hibi catalog is missing the app-owned message ${message.key}"
    }.format(formatLocale, message.arguments)
}

/** A downloaded catalog can omit existing keys, but cannot change their argument contracts. */
internal fun parseHibiCatalog(bytes: ByteArray, expectedLocale: String, bundled: HibiCatalogSnapshot? = null): HibiCatalogSnapshot {
    require(expectedLocale == "it" || expectedLocale == "en")
    require(bytes.size in 1..HIBI_CATALOG_MAX_BYTES && (bundled == null || bundled.locale == expectedLocale))
    val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    val templates = bundled?.templates?.toMutableMap() ?: mutableMapOf()
    var locale: String? = null
    var schema: Long? = null
    var revision: Long? = null
    val fields = mutableSetOf<String>()
    JsonReader(StringReader(text)).use { json ->
        json.beginObject()
        while (json.hasNext()) {
            val field = json.nextName()
            require(fields.add(field))
            when (field) {
                "locale" -> {
                    require(json.peek() == JsonToken.STRING)
                    locale = json.nextString()
                }
                "schemaVersion" -> schema = json.positiveInteger()
                "revision" -> revision = json.positiveInteger()
                "messages" -> {
                    val seen = mutableSetOf<String>()
                    json.beginObject()
                    while (json.hasNext()) {
                        val key = json.nextName()
                        require(seen.add(key) && json.peek() == JsonToken.STRING)
                        val pattern = json.nextString()
                        val original = bundled?.templates?.get(key)
                        if (bundled == null || original != null) {
                            require(catalogKey.matches(key))
                            val template = HibiTemplate(pattern)
                            require(original == null || template.arguments == original.arguments)
                            templates[key] = template
                        }
                    }
                    json.endObject()
                    require(seen.isNotEmpty())
                }
                else -> error("Unexpected Hibi catalog field")
            }
        }
        json.endObject()
        require(json.peek() == JsonToken.END_DOCUMENT)
    }
    require(locale == expectedLocale && schema == HIBI_CATALOG_SCHEMA.toLong() && "messages" in fields)
    return HibiCatalogSnapshot(expectedLocale, requireNotNull(revision), templates.toMap())
}

private fun JsonReader.positiveInteger(): Long {
    require(peek() == JsonToken.NUMBER)
    return requireNotNull(nextString().toLongOrNull()).also { require(it > 0) }
}

internal fun InputStream.readHibiCatalogBytes(): ByteArray {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) return bytes.toByteArray()
        require(bytes.size() + count <= HIBI_CATALOG_MAX_BYTES)
        bytes.write(buffer, 0, count)
    }
}

internal object HibiBundledCatalogs {
    private val snapshots = mutableMapOf<String, HibiCatalogSnapshot>()

    @Synchronized
    fun get(context: Context, locale: String): HibiCatalogSnapshot = snapshots.getOrPut(locale) {
        val bytes = context.assets.open("hibi-localization/$locale.json").use { it.readHibiCatalogBytes() }
        parseHibiCatalog(bytes, locale)
    }
}

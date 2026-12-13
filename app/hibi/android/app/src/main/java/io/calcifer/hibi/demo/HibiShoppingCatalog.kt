package io.calcifer.hibi.demo

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader
import java.math.BigDecimal
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

internal const val HIBI_SHOPPING_MANIFEST_LIMIT = 256 * 1024
private const val SHOPPING_JSON_LIMIT = 2 * 1024 * 1024
private const val SHOPPING_SVG_LIMIT = 64 * 1024
internal val hibiShoppingDigest = Regex("[a-f0-9]{64}")
private val catalogId = Regex("[a-z][a-z0-9]*(?:-[a-z0-9]+)*")
private val iconPath = Regex("icons/([a-z][a-z0-9]*(?:-[a-z0-9]+)*)\\.svg")
private val positiveInteger = Regex("[1-9][0-9]*")
private val decimal = Regex("(?:0|[1-9][0-9]*)(?:\\.[0-9]{1,3})?")
private val whitespace = Regex("[\\p{Z}\\s]+")
private val corePaths = setOf("products.json", "locales/it.json", "locales/en.json")

internal fun shoppingDigest(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal data class ShoppingCatalogFile(val path: String, val digest: String) {
    private val isIcon = iconPath.matches(path)
    val limit get() = if (isIcon) SHOPPING_SVG_LIMIT else SHOPPING_JSON_LIMIT
    val mediaType get() = if (isIcon) "image/svg+xml" else "application/json"
}

internal class ShoppingManifest(val revision: Long, val files: List<ShoppingCatalogFile>) {
    companion object {
        fun read(bytes: ByteArray): ShoppingManifest {
            require(bytes.size in 1..HIBI_SHOPPING_MANIFEST_LIMIT)
            val manifest = readShoppingJson(bytes).fields(setOf("schemaVersion", "revision", "files"))
            require(manifest.integer("schemaVersion") == 1L)
            val revision = manifest.integer("revision")
            val files = manifest.list("files").map { entry ->
                val file = entry.fields(setOf("path", "sha256"))
                val path = file.string("path")
                val hash = file.string("sha256")
                require(path in corePaths || iconPath.matches(path))
                require(hibiShoppingDigest.matches(hash))
                ShoppingCatalogFile(path, hash)
            }
            val paths = files.map { it.path }.toSet()
            require(paths.size == files.size && paths.containsAll(corePaths))
            return ShoppingManifest(revision, files)
        }
    }
}

internal data class ShoppingPreset(val amount: BigDecimal, val unit: String) {
    fun label(locale: String): String {
        val decimal = amount.stripTrailingZeros().toPlainString()
        val number = if (locale == "it") decimal.replace('.', ',') else decimal
        val singular = amount.compareTo(BigDecimal.ONE) == 0
        val measure = when {
            unit == "gram" -> "g"
            locale == "it" && singular -> "pezzo"
            locale == "it" -> "pezzi"
            singular -> "piece"
            else -> "pieces"
        }
        return "$number $measure"
    }
}

internal data class ShoppingCatalogProduct(
    val id: String,
    val name: String,
    val icon: ShoppingCatalogIcon?,
    val presets: List<ShoppingPreset>,
)

internal sealed interface ShoppingChoice {
    val name: String

    data class Catalog(val product: ShoppingCatalogProduct) : ShoppingChoice {
        override val name get() = product.name
    }

    data class Manual(override val name: String) : ShoppingChoice
}

internal fun shoppingChoices(snapshot: ShoppingCatalogSnapshot?, locale: String, query: String): List<ShoppingChoice> =
    if (query.isBlank()) emptyList() else snapshot?.choices(locale, query) ?: listOf(ShoppingChoice.Manual(query))

internal class ShoppingCatalogSnapshot private constructor(
    val revision: Long,
    private val locales: Map<String, Map<String, SearchEntry>>,
) {
    private class SearchEntry(val product: ShoppingCatalogProduct, val names: List<String>) {
        fun rank(query: String): Int = when {
            query in names -> 0
            names.any { it.startsWith(query) } -> 1
            names.any { query in it } -> 2
            else -> 3
        }
    }

    fun product(locale: String, id: String?): ShoppingCatalogProduct? = locales[locale]?.get(id)?.product

    fun choices(locale: String, query: String): List<ShoppingChoice> {
        val normalized = shoppingSearchText(query)
        if (normalized.isEmpty()) return emptyList()
        val matches = locales[locale].orEmpty().values.map { it to it.rank(normalized) }
            .filter { (_, rank) -> rank < 3 }
            .sortedWith(compareBy({ it.second }, { it.first.names.first() }, { it.first.product.id }))
        val (exact, partial) = matches.partition { it.second == 0 }
        return buildList {
            exact.forEach { add(ShoppingChoice.Catalog(it.first.product)) }
            add(ShoppingChoice.Manual(query))
            partial.forEach { add(ShoppingChoice.Catalog(it.first.product)) }
        }
    }

    companion object {
        fun read(manifest: ShoppingManifest, bytes: (ShoppingCatalogFile) -> ByteArray): ShoppingCatalogSnapshot {
            val files = manifest.files.associate { file ->
                val data = bytes(file)
                require(data.size in 1..file.limit && shoppingDigest(data) == file.digest)
                file.path to data
            }
            val icons = files.entries.mapNotNull { (path, data) ->
                iconPath.matchEntire(path)?.let { it.groupValues[1] to readShoppingIcon(data) }
            }.toMap()
            val document = readShoppingJson(files.getValue("products.json")).fields(setOf("schemaVersion", "products"))
            require(document.integer("schemaVersion") == 1L)
            val products = document.list("products").map { record ->
                record.fields(setOf("id"), setOf("iconId", "quickQuantities"))
            }
            val ids = products.map { it.id("id") }.toSet()
            require(ids.size == products.size)
            val locales = listOf("it", "en").associateWith { locale ->
                val names = readShoppingJson(files.getValue("locales/$locale.json")).fields(ids)
                products.associate { record ->
                    val id = record.id("id")
                    val labels = names.getValue(id).fields(setOf("name"), setOf("aliases"))
                    val name = labels.string("name")
                    val aliases = if ("aliases" in labels) labels.list("aliases").map { it as String } else emptyList()
                    require(name.isNotBlank() && aliases.all(String::isNotBlank))
                    val presets = if ("quickQuantities" in record) record.list("quickQuantities").map { preset ->
                        val entry = preset.fields(setOf("amount", "unit"))
                        val amount = (entry.getValue("amount") as ShoppingNumber).text
                        val unit = entry.string("unit")
                        require(decimal.matches(amount) && unit in setOf("piece", "gram"))
                        val value = amount.toBigDecimal()
                        require(value.signum() > 0 && value <= BigDecimal("999999.999"))
                        ShoppingPreset(value, unit)
                    } else emptyList()
                    val icon = if ("iconId" in record) icons.getValue(record.id("iconId")) else null
                    id to SearchEntry(ShoppingCatalogProduct(id, name, icon, presets),
                        (listOf(name) + aliases).map(::shoppingSearchText))
                }
            }
            return ShoppingCatalogSnapshot(manifest.revision, locales)
        }
    }
}

private fun shoppingSearchText(value: String): String =
    whitespace.replace(Normalizer.normalize(value, Normalizer.Form.NFC).trim(), " ").lowercase(Locale.ROOT)

private data class ShoppingNumber(val text: String)

private fun readShoppingJson(bytes: ByteArray): Any = JsonReader(StringReader(Charsets.UTF_8.newDecoder()
    .decode(java.nio.ByteBuffer.wrap(bytes)).toString())).use { reader ->
    val value = reader.value(0)
    require(reader.peek() == JsonToken.END_DOCUMENT)
    value
}

private fun JsonReader.value(depth: Int): Any {
    require(depth < 12)
    return when (peek()) {
        JsonToken.BEGIN_OBJECT -> {
            beginObject()
            val fields = linkedMapOf<String, Any>()
            while (hasNext()) {
                val key = nextName()
                require(key !in fields)
                fields[key] = value(depth + 1)
            }
            endObject()
            fields
        }
        JsonToken.BEGIN_ARRAY -> {
            beginArray()
            val items = buildList { while (hasNext()) add(value(depth + 1)) }
            endArray()
            items
        }
        JsonToken.STRING -> nextString()
        JsonToken.NUMBER -> ShoppingNumber(nextString())
        else -> throw IllegalArgumentException("Unsupported Shopping catalog JSON value")
    }
}

@Suppress("UNCHECKED_CAST")
private fun Any.fields(required: Set<String>, optional: Set<String> = emptySet()): Map<String, Any> {
    val fields = this as Map<String, Any>
    require(fields.keys.containsAll(required) && fields.keys.all { it in required || it in optional })
    return fields
}

private fun Map<String, Any>.string(key: String) = getValue(key) as String
private fun Map<String, Any>.id(key: String) = string(key).also { require(catalogId.matches(it)) }
private fun Map<String, Any>.list(key: String) = (getValue(key) as List<*>).filterNotNull()
private fun Map<String, Any>.integer(key: String): Long {
    val text = (getValue(key) as ShoppingNumber).text
    require(positiveInteger.matches(text))
    return text.toLong().also { require(it <= 9_007_199_254_740_991L) }
}

package io.calcifer.hibi.demo

import android.content.Context
import android.util.AtomicFile
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

internal interface ShoppingCatalogFetcher {
    suspend fun shoppingManifest(etag: String?): HibiCatalogDownload?
    suspend fun shoppingObject(digest: String, limit: Int, media: String): ByteArray?
}

private data class VerifiedShoppingCatalog(val snapshot: ShoppingCatalogSnapshot, val etag: String?)

private fun InputStream.shoppingBytes(limit: Int): ByteArray = readNBytes(limit + 1).also {
    require(it.isNotEmpty() && it.size <= limit)
}

private class BundledShoppingCatalog(input: InputStream) {
    val manifest: ByteArray
    val files: Map<String, ByteArray>

    init {
        val data = mutableMapOf<String, ByteArray>()
        ZipInputStream(input).use { zip ->
            val entry = zip.nextEntry
            require(entry?.name == "manifest.json")
            manifest = zip.shoppingBytes(HIBI_SHOPPING_MANIFEST_LIMIT)
            val limits = ShoppingManifest.read(manifest).files.groupBy { it.digest }
                .mapValues { (_, entries) -> entries.minOf { it.limit } }
            while (true) {
                val asset = zip.nextEntry ?: break
                val digest = asset.name.removePrefix("objects/")
                require(asset.name == "objects/$digest" && digest !in data)
                data[digest] = zip.shoppingBytes(limits.getValue(digest))
            }
            require(data.keys == limits.keys)
        }
        files = data
    }

    fun read() = VerifiedShoppingCatalog(
        ShoppingCatalogSnapshot.read(ShoppingManifest.read(manifest)) { files.getValue(it.digest) },
        "\"sha256-${shoppingDigest(manifest)}\"",
    )
}

private class ShoppingCatalogCache(directory: File) {
    private val objects = directory.resolve("objects")
    private val active = AtomicFile(directory.resolve("active"))

    private fun objectFile(file: ShoppingCatalogFile) = AtomicFile(objects.resolve(file.digest))

    fun readObject(file: ShoppingCatalogFile): ByteArray? = runCatching {
        objectFile(file).openRead().use { it.shoppingBytes(file.limit) }.also {
            require(shoppingDigest(it) == file.digest)
        }
    }.getOrNull()

    fun writeObject(file: ShoppingCatalogFile, bytes: ByteArray) {
        require(bytes.size in 1..file.limit && shoppingDigest(bytes) == file.digest)
        objectFile(file).replace { it.write(bytes) }
    }

    fun read(): VerifiedShoppingCatalog? = runCatching {
        DataInputStream(active.openRead()).use { input ->
            val etag = input.readUTF().usableHibiEtag()
            val length = input.readInt()
            require(length in 1..HIBI_SHOPPING_MANIFEST_LIMIT)
            val bytes = ByteArray(length).also(input::readFully)
            require(input.read() == -1)
            val snapshot = ShoppingCatalogSnapshot.read(ShoppingManifest.read(bytes)) { file ->
                requireNotNull(readObject(file))
            }
            VerifiedShoppingCatalog(snapshot, etag)
        }
    }.getOrNull()

    fun install(manifest: ByteArray, etag: String?) {
        active.replace { output ->
            val data = DataOutputStream(output)
            data.writeUTF(etag.orEmpty())
            data.writeInt(manifest.size)
            data.write(manifest)
            data.flush()
        }
    }
}

private inline fun AtomicFile.replace(write: (java.io.FileOutputStream) -> Unit) {
    val stream = startWrite()
    try {
        write(stream)
        finishWrite(stream)
    } catch (failure: Exception) {
        failWrite(stream)
        throw failure
    }
}

internal class HibiShoppingCatalogUpdates(
    directory: File?,
    private val openBundled: () -> InputStream,
    private val transport: ShoppingCatalogFetcher?,
) {
    private val cache = directory?.let(::ShoppingCatalogCache)
    private val singleRefresh = Mutex()
    private var current: VerifiedShoppingCatalog? = null
    private var bundled: BundledShoppingCatalog? = null
    var snapshot: ShoppingCatalogSnapshot? by mutableStateOf(null)
        private set

    suspend fun revalidate() {
        if (!singleRefresh.tryLock()) return
        try {
            if (current == null) {
                val starting = withContext(Dispatchers.IO) {
                    bundled = runCatching { BundledShoppingCatalog(openBundled()) }.getOrNull()
                    val available = runCatching { bundled?.read() }.getOrNull()
                    if (available == null) bundled = null
                    val cached = cache?.read()
                    if (cached != null && cached.snapshot.revision >= (available?.snapshot?.revision ?: 0L)) cached
                    else available
                }
                current = starting
                snapshot = starting?.snapshot
            }
            val source = transport ?: return
            val store = cache ?: return
            val previous = current
            val updated = withContext(Dispatchers.IO) {
                val download = source.shoppingManifest(previous?.etag) ?: return@withContext null
                val manifest = ShoppingManifest.read(download.bytes)
                if (manifest.revision <= (previous?.snapshot?.revision ?: 0L)) return@withContext null
                for (file in manifest.files) {
                    if (store.readObject(file) != null) continue
                    val bytes = bundled?.files?.get(file.digest)
                        ?: source.shoppingObject(file.digest, file.limit, file.mediaType)
                        ?: return@withContext null
                    store.writeObject(file, bytes)
                }
                val next = ShoppingCatalogSnapshot.read(manifest) { file -> requireNotNull(store.readObject(file)) }
                store.install(download.bytes, download.etag)
                VerifiedShoppingCatalog(next, download.etag)
            }
            if (updated != null) {
                current = updated
                snapshot = updated.snapshot
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A failed refresh never replaces the visible snapshot.
        } finally {
            singleRefresh.unlock()
        }
    }
}

internal val LocalHibiShoppingCatalog = staticCompositionLocalOf<HibiShoppingCatalogUpdates?> { null }

private var activityShoppingCatalog: HibiShoppingCatalogUpdates? = null

internal fun hibiShoppingCatalog(context: Context, useNetwork: Boolean): HibiShoppingCatalogUpdates {
    if (useNetwork) activityShoppingCatalog?.let { return it }
    val application = context.applicationContext
    val origin = BuildConfig.HIBI_API.takeIf { useNetwork && it.isNotEmpty() }
    val directory = origin?.let { application.filesDir.resolve("hibi-shopping/${shoppingDigest(it.toByteArray())}") }
    return HibiShoppingCatalogUpdates(directory, { application.assets.open("hibi-shopping-catalog.zip") },
        origin?.let { HibiCatalogTransport(application, it) }).also {
        if (useNetwork) activityShoppingCatalog = it
    }
}

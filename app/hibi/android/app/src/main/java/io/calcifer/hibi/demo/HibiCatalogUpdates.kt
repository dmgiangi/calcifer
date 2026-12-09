package io.calcifer.hibi.demo

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.coroutines.coroutineContext

internal class HibiCachedCatalog(val snapshot: HibiCatalogSnapshot, val etag: String?)

internal class HibiCatalogCache(private val directory: File, origin: String) {
    private val originId = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(origin.toByteArray(Charsets.UTF_8)))

    private fun file(locale: String) = directory.resolve(originId).resolve("v$HIBI_CATALOG_SCHEMA-$locale.catalog")

    fun read(bundle: HibiCatalogSnapshot): HibiCachedCatalog? = try {
        DataInputStream(file(bundle.locale).inputStream()).use { input ->
            val validator = input.readUTF().ifEmpty { null }
            require(validator == validator.usableHibiEtag())
            HibiCachedCatalog(parseHibiCatalog(input.readHibiCatalogBytes(), bundle.locale, bundle), validator)
                .takeIf { it.snapshot.revision > bundle.revision }
        }
    } catch (_: Exception) {
        null
    }

    // Worker-only reconciliation waits for any writer that was already committing when superseded.
    @Synchronized
    fun latest(bundle: HibiCatalogSnapshot): HibiCachedCatalog? = read(bundle)

    @Synchronized
    fun install(
        bundle: HibiCatalogSnapshot,
        candidate: HibiCatalogSnapshot,
        response: HibiCatalogDownload,
        ensureActive: () -> Unit,
    ) {
        ensureActive()
        val previous = read(bundle)
        if (candidate.revision <= (previous?.snapshot?.revision ?: bundle.revision)) return
        val target = file(bundle.locale).toPath()
        Files.createDirectories(target.parent)
        val pending = Files.createTempFile(target.parent, "catalog-", ".tmp")
        try {
            FileOutputStream(pending.toFile()).use { file ->
                val output = DataOutputStream(file)
                output.writeUTF(response.etag.usableHibiEtag().orEmpty())
                output.write(response.bytes)
                output.flush()
                file.fd.sync()
            }
            ensureActive()
            Files.move(pending, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(pending)
        }
    }
}

/** Main-confined selection; transport, validation of responses and writes run on the worker. */
internal class HibiCatalogUpdates(
    private val bundled: (String) -> HibiCatalogSnapshot,
    private val cache: HibiCatalogCache?,
    private val fetcher: HibiCatalogFetcher?,
    private val scope: CoroutineScope,
    private val worker: CoroutineDispatcher = Dispatchers.IO,
) {
    private var current by mutableStateOf<HibiCachedCatalog?>(null)
    private var inFlight: Job? = null
    val snapshot: HibiCatalogSnapshot get() = checkNotNull(current).snapshot

    fun select(locale: String): Boolean {
        if (current?.snapshot?.locale == locale) return false
        inFlight?.cancel()
        inFlight = null
        val bundle = bundled(locale)
        current = cache?.read(bundle) ?: HibiCachedCatalog(bundle, null)
        return true
    }

    fun revalidate(): Job? {
        val fetcher = fetcher ?: return null
        val cache = cache ?: return null
        inFlight?.takeIf { it.isActive }?.let { return it }
        val starting = checkNotNull(current)
        val bundle = bundled(starting.snapshot.locale)
        inFlight = scope.launch {
            val updated = withContext(worker) {
                val writerContext = coroutineContext
                val base = cache.latest(bundle)?.takeIf { it.snapshot.revision > starting.snapshot.revision } ?: starting
                try {
                    fetcher.fetch(bundle.locale, base.etag)?.let { response ->
                        val candidate = parseHibiCatalog(response.bytes, bundle.locale, bundle)
                        if (candidate.revision > base.snapshot.revision) {
                            cache.install(bundle, candidate, response, writerContext::ensureActive)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // A bad or failed response cannot change the usable local revision.
                }
                cache.latest(bundle)?.takeIf { it.snapshot.revision > starting.snapshot.revision }
            }
            if (updated != null && current === starting) current = updated
        }
        return inFlight
    }
}

private var processCatalogUpdates: HibiCatalogUpdates? = null

/** Only a real Activity entry point starts updates; preview/direct Compose entry points have no transport. */
internal fun hibiCatalogUpdates(context: Context): HibiCatalogUpdates {
    processCatalogUpdates?.let { return it }
    val application = context.applicationContext
    val origin = BuildConfig.HIBI_API.takeIf { it.isNotEmpty() }
    return HibiCatalogUpdates(
        { locale -> HibiBundledCatalogs.get(application, locale) },
        origin?.let { HibiCatalogCache(application.filesDir.resolve("hibi-catalogs"), it) },
        origin?.let { HibiCatalogTransport(application, it) },
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    ).also { processCatalogUpdates = it }
}

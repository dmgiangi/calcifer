package io.calcifer.hibi.demo

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface HibiRefreshStore {
    fun read(): String?
    fun save(credential: String)
    fun markUnresolved()
    fun clear()
}

internal class HibiSavedRotationUnresolved : Exception()

private const val MAX_CREDENTIAL = 4096
internal fun usableRefreshCredential(value: String) =
    value.length in 1..MAX_CREDENTIAL && value.all { it in '!'..'~' }

internal class KeystoreHibiRefreshStore(
    context: Context,
    binding: List<String>,
    private val name: String,
) : HibiRefreshStore {
    constructor(context: Context, config: HibiEndpoints, name: String = "hibi-refresh-v1") : this(
        context, listOf(HIBI_CLIENT, config.issuer, config.api, config.callback), name,
    )

    private val directory by lazy { context.noBackupFilesDir }
    private val record get() = File(directory, name)
    private val staging get() = File(directory, "$name.new")
    private val aad = (listOf(name, context.packageName) + binding).joinToString("\u0000").toByteArray()

    private fun keystore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun key(create: Boolean): SecretKey {
        val store = keystore()
        val existing = store.getKey(name, null)
        if (existing != null) return existing as SecretKey
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
        }.generateKey()
    }

    override fun read(): String? {
        if (!record.exists()) return null
        val encoded = record.inputStream().use { it.readNBytes(MAX_RECORD + 1) }
        require(encoded.size in NONCE_BYTES + TAG_BYTES + 1..MAX_RECORD)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(create = false),
            GCMParameterSpec(TAG_BYTES * 8, encoded, 0, NONCE_BYTES))
        cipher.updateAAD(aad)
        val bytes = cipher.doFinal(encoded, NONCE_BYTES, encoded.size - NONCE_BYTES)
        return when (bytes[0]) {
            UNRESOLVED -> throw HibiSavedRotationUnresolved()
            READY -> bytes.decodeToString(startIndex = 1, throwOnInvalidSequence = true)
                .also { require(usableRefreshCredential(it)) }
            else -> error("Invalid saved session")
        }
    }

    override fun save(credential: String) {
        require(usableRefreshCredential(credential))
        write(byteArrayOf(READY) + credential.toByteArray())
    }

    override fun markUnresolved() = write(byteArrayOf(UNRESOLVED))

    private fun write(bytes: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        // An existing record with an unavailable key must not be silently replaced.
        cipher.init(Cipher.ENCRYPT_MODE, key(create = !record.exists()))
        cipher.updateAAD(aad)
        check(cipher.iv.size == NONCE_BYTES)
        FileOutputStream(staging).use {
            it.write(cipher.iv)
            it.write(cipher.doFinal(bytes))
            it.fd.sync()
        }
        // Same-directory rename is atomic. Check every commit step; a staged file is never restored.
        Os.rename(staging.path, record.path)
        syncDirectory()
    }

    override fun clear() {
        try {
            unlink(staging)
            unlink(record)
            syncDirectory()
        } catch (_: Exception) {
            // If the filesystem cannot confirm deletion, invalidate any remaining ciphertext.
            keystore().deleteEntry(name)
        }
    }

    private fun unlink(file: File) {
        try {
            Os.remove(file.path)
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.ENOENT) throw e
        }
    }

    private fun syncDirectory() {
        val fd = Os.open(directory.path, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC, 0)
        try {
            check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode))
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    }

    private companion object {
        const val READY = 1.toByte()
        const val UNRESOLVED = 2.toByte()
        const val NONCE_BYTES = 12
        const val TAG_BYTES = 16
        const val MAX_RECORD = NONCE_BYTES + TAG_BYTES + 1 + MAX_CREDENTIAL
    }
}

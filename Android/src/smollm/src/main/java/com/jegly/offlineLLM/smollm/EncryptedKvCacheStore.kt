package com.jegly.offlineLLM.smollm

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts persisted llama.cpp KV snapshots with an Android Keystore AES-GCM key.
 *
 * llama.cpp needs ordinary files while restoring/saving a snapshot, so a private,
 * per-model working directory is used as temporary staging. The state and metadata
 * files are encrypted into one authenticated file after generation and removed from
 * staging. A stale staging directory is wiped whenever the model is initialized.
 */
internal object EncryptedKvCacheStore {
    private const val KEY_ALIAS = "box_litemoe_kv_cache_aes_gcm_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LENGTH = 12
    private const val TAG_BITS = 128
    private const val MAX_SNAPSHOT_BYTES = 512L * 1024L * 1024L
    private const val MAX_TOTAL_CACHE_BYTES = 512L * 1024L * 1024L
    private val magic = "BOXKV01".toByteArray(Charsets.US_ASCII)

    fun safeSessionKey(sessionId: String): String =
        sessionId.map { c ->
            if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_') c
            else '_'
        }.take(128).joinToString("")

    fun prepareWorkingDirectory(directory: File) {
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Unable to create temporary KV cache directory")
        }
        directory.listFiles()?.forEach { child ->
            if (!child.deleteRecursively()) {
                throw IOException("Unable to remove an old temporary KV cache file")
            }
        }
    }

    fun restore(sessionId: String, encryptedDirectory: File?, workingDirectory: File?): Boolean {
        if (encryptedDirectory == null || workingDirectory == null || sessionId.isBlank()) return false
        val key = safeSessionKey(sessionId)
        if (key.isBlank()) return false
        val encrypted = File(encryptedDirectory, "$key.enc")
        val state = File(workingDirectory, "$key.state")
        val metadata = File(workingDirectory, "$key.state.meta")
        val stateTemp = File(workingDirectory, "$key.state.restore")
        val metadataTemp = File(workingDirectory, "$key.state.meta.restore")
        state.delete()
        metadata.delete()
        stateTemp.delete()
        metadataTemp.delete()
        if (!encrypted.isFile) return false

        try {
            FileInputStream(encrypted).use { raw ->
                val header = ByteArray(magic.size)
                readFully(raw, header)
                if (!header.contentEquals(magic)) throw IOException("Unknown KV snapshot format")
                val iv = ByteArray(IV_LENGTH)
                readFully(raw, iv)

                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
                DataInputStream(BufferedInputStream(CipherInputStream(raw, cipher))).use { input ->
                    val stateLength = input.readLong()
                    validateLength(stateLength)
                    copyExactly(input, stateTemp, stateLength)

                    val metadataLength = input.readLong()
                    validateLength(metadataLength)
                    if (stateLength > MAX_SNAPSHOT_BYTES - metadataLength) {
                        throw IOException("KV snapshot exceeds the maximum allowed size")
                    }
                    copyExactly(input, metadataTemp, metadataLength)

                    // Consume EOF so GCM authenticates the entire ciphertext and tag.
                    if (input.read() != -1) throw IOException("Unexpected KV snapshot payload")
                }
            }

            if (state.exists() && !state.delete()) throw IOException("Unable to replace staged KV state")
            if (metadata.exists() && !metadata.delete()) throw IOException("Unable to replace staged KV metadata")
            if (!stateTemp.renameTo(state)) throw IOException("Unable to stage restored KV state")
            if (!metadataTemp.renameTo(metadata)) {
                state.delete()
                throw IOException("Unable to stage restored KV metadata")
            }
            return true
        } catch (_: Exception) {
            encrypted.delete()
            state.delete()
            metadata.delete()
            return false
        } finally {
            stateTemp.delete()
            metadataTemp.delete()
        }
    }

    fun persist(sessionId: String, encryptedDirectory: File?, workingDirectory: File?): Boolean {
        if (encryptedDirectory == null || workingDirectory == null || sessionId.isBlank()) return false
        val key = safeSessionKey(sessionId)
        if (key.isBlank()) return false
        val state = File(workingDirectory, "$key.state")
        val metadata = File(workingDirectory, "$key.state.meta")
        val stateTemp = File(workingDirectory, "$key.state.tmp")
        val metadataTemp = File(workingDirectory, "$key.state.meta.tmp")
        if (!state.isFile || !metadata.isFile) {
            state.delete()
            metadata.delete()
            stateTemp.delete()
            metadataTemp.delete()
            return false
        }
        if (state.length() + metadata.length() > MAX_SNAPSHOT_BYTES) {
            state.delete()
            metadata.delete()
            stateTemp.delete()
            metadataTemp.delete()
            return false
        }
        if (!encryptedDirectory.exists() && !encryptedDirectory.mkdirs()) {
            state.delete()
            metadata.delete()
            stateTemp.delete()
            metadataTemp.delete()
            return false
        }

        val destination = File(encryptedDirectory, "$key.enc")
        val temporary = File(encryptedDirectory, "$key.enc.tmp")
        temporary.delete()
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv ?: throw IOException("Android Keystore did not provide an AES-GCM IV")

            FileOutputStream(temporary).use { raw ->
                raw.write(magic)
                raw.write(iv)
                DataOutputStream(BufferedOutputStream(CipherOutputStream(raw, cipher))).use { output ->
                    output.writeLong(state.length())
                    copyFileToStream(state, output)
                    output.writeLong(metadata.length())
                    copyFileToStream(metadata, output)
                }
            }
            RandomAccessFile(temporary, "rw").use { it.fd.sync() }
            if (destination.exists() && !destination.delete()) {
                throw IOException("Unable to replace the previous encrypted KV snapshot")
            }
            if (!temporary.renameTo(destination)) {
                throw IOException("Unable to publish encrypted KV snapshot")
            }
            pruneOldSnapshots(encryptedDirectory, destination)
            state.delete()
            metadata.delete()
            return destination.isFile
        } catch (_: Exception) {
            temporary.delete()
            return false
        } finally {
            // Native temp files also contain plaintext KV state; remove them every time.
            state.delete()
            metadata.delete()
            stateTemp.delete()
            metadataTemp.delete()
        }
    }

    fun clear(sessionId: String, encryptedDirectory: File?, workingDirectory: File?) {
        val key = safeSessionKey(sessionId)
        if (key.isBlank()) return
        encryptedDirectory?.let {
            File(it, "$key.enc").delete()
            File(it, "$key.enc.tmp").delete()
        }
        workingDirectory?.let {
            File(it, "$key.state").delete()
            File(it, "$key.state.meta").delete()
            File(it, "$key.state.tmp").delete()
            File(it, "$key.state.meta.tmp").delete()
            File(it, "$key.state.restore").delete()
            File(it, "$key.state.meta.restore").delete()
        }
    }

    fun clearAll(encryptedDirectory: File?, workingDirectory: File?) {
        listOfNotNull(encryptedDirectory, workingDirectory).forEach { directory ->
            directory.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    private fun pruneOldSnapshots(directory: File, newest: File) {
        val snapshots = directory.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".enc") }
            .sortedBy { it.lastModified() }
            .toList()
        var totalBytes = snapshots.sumOf { it.length() }
        for (snapshot in snapshots) {
            if (totalBytes <= MAX_TOTAL_CACHE_BYTES) break
            if (snapshot == newest) continue
            val size = snapshot.length()
            if (snapshot.delete()) totalBytes -= size
        }
        // A single encrypted snapshot may be slightly larger than the entire budget.
        if (totalBytes > MAX_TOTAL_CACHE_BYTES) newest.delete()
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun validateLength(length: Long) {
        if (length < 0L || length > MAX_SNAPSHOT_BYTES) {
            throw IOException("KV snapshot payload length is invalid")
        }
    }

    private fun readFully(input: InputStream, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val read = input.read(bytes, offset, bytes.size - offset)
            if (read < 0) throw IOException("Truncated encrypted KV snapshot")
            offset += read
        }
    }

    private fun copyExactly(input: InputStream, destination: File, expectedBytes: Long) {
        FileOutputStream(destination).use { output ->
            val buffer = ByteArray(64 * 1024)
            var remaining = expectedBytes
            while (remaining > 0L) {
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read < 0) throw IOException("Truncated KV snapshot payload")
                output.write(buffer, 0, read)
                remaining -= read.toLong()
            }
            output.fd.sync()
        }
    }

    private fun copyFileToStream(source: File, output: DataOutputStream) {
        var copied = 0L
        FileInputStream(source).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                copied += read.toLong()
            }
        }
        if (copied != source.length()) throw IOException("KV snapshot changed while being encrypted")
    }
}

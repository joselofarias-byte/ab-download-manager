package ir.amirab.downloader.utils

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

object CoreHashUtil {
    private const val STREAM_BUFFER_SIZE = 64 * 1024

    fun hash(
        algorithm: String,
        inputStream: InputStream,
        size: Long,
        onNewPercent: (Int) -> Unit = {},
    ): String {
        val messageDigest = MessageDigest.getInstance(algorithm)
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        var processedBytes = 0L
        var lastPercent = 0
        while (true) {
            val readCount = inputStream.read(buffer)
            if (readCount <= 0) {
                break
            }
            messageDigest.update(buffer, 0, readCount)
            processedBytes += readCount
            val newPercent = calcPercent(processedBytes, size)
            if (newPercent != lastPercent) {
                onNewPercent(newPercent)
                lastPercent = newPercent
            }
        }
        return messageDigest
            .digest()
            .joinToString("") { "%02x".format(it) }
    }

    fun fileHash(
        algorithm: String,
        file: File,
        onNewPercent: (Int) -> Unit = {},
    ): String {
        val fileSize = file.length()
        return file.inputStream().use {
            hash(
                algorithm = algorithm,
                inputStream = it,
                size = fileSize,
                onNewPercent = onNewPercent,
            )
        }
    }

    fun normalizeAlgorithmName(algorithm: String): String {
        return when (algorithm.trim().lowercase()) {
            "md5" -> "MD5"
            "sha1", "sha-1" -> "SHA-1"
            "sha256", "sha-256" -> "SHA-256"
            "sha512", "sha-512" -> "SHA-512"
            else -> algorithm.trim()
        }
    }

    fun parseChecksumString(raw: String?): Pair<String, String>? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val separator = trimmed.indexOf(':')
        if (separator <= 0 || separator >= trimmed.length - 1) {
            return null
        }
        val algorithm = normalizeAlgorithmName(trimmed.substring(0, separator))
        val value = trimmed.substring(separator + 1).trim()
        if (algorithm.isEmpty() || value.isEmpty()) {
            return null
        }
        return algorithm to value
    }
}

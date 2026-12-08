package ir.amirab.downloader.downloaditem.http

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.security.MessageDigest

object CompletionAckValidator {
    @Volatile
    internal var allowLoopbackHttpForTests: Boolean = false

    private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")
    private val CHECKSUM_PREFIX_REGEX = Regex("^(?:sha-?256):([0-9a-fA-F]{64})$", RegexOption.IGNORE_CASE)
    private val ACK_TOKEN_REGEX = Regex("^[A-Za-z0-9_-]{16,128}$")

    fun extractExpectedSha256(headers: Map<String, String>): String? {
        val raw = headers.entries.firstOrNull {
            it.key.equals("x-jolufa-sha256", ignoreCase = true)
        }?.value?.trim() ?: return null
        return raw.takeIf { SHA256_REGEX.matches(it) }?.lowercase()
    }

    fun extractSha256FromChecksumString(checksum: String?): String? {
        val raw = checksum?.trim() ?: return null
        val match = CHECKSUM_PREFIX_REGEX.matchEntire(raw) ?: return null
        return match.groupValues[1].lowercase()
    }

    fun validateAckUrl(
        downloadUrl: String,
        candidateAckUrl: String?,
        allowLoopbackHttp: Boolean = false,
    ): String? {
        val raw = candidateAckUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val dl = downloadUrl.toHttpUrlOrNull() ?: return null
        val ack = raw.toHttpUrlOrNull() ?: return null
        if (dl.scheme != ack.scheme) return null
        if (!dl.host.equals(ack.host, ignoreCase = true)) return null
        if (dl.port != ack.port) return null

        val isLoopback = ack.host == "127.0.0.1" ||
            ack.host.equals("localhost", ignoreCase = true) ||
            ack.host == "::1"
        val schemeAllowed = ack.scheme == "https" || (allowLoopbackHttp && ack.scheme == "http" && isLoopback)
        if (!schemeAllowed) return null

        if (ack.username.isNotEmpty() || ack.password.isNotEmpty()) return null
        if (ack.query != null || ack.fragment != null) return null

        val segments = ack.pathSegments
        if (segments.size != 2 || segments[0] != "ack" || !ACK_TOKEN_REGEX.matches(segments[1])) {
            return null
        }
        return ack.toString()
    }

    fun sha256OfFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun buildAckPayload(sha256: String, size: Long): String {
        val normalized = sha256.lowercase()
        require(SHA256_REGEX.matches(normalized)) { "Invalid SHA-256" }
        require(size >= 0L) { "Invalid size" }
        return """{"sha256":"$normalized","size":$size}"""
    }
}

package com.abdownloadmanager.android.integration

import com.abdownloadmanager.shared.util.FileChecksum
import com.abdownloadmanager.shared.util.FileChecksumAlgorithm
import com.abdownloadmanager.shared.util.HashUtil
import ir.amirab.downloader.downloaditem.http.CompletionAckValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Properties

class UpstreamSyncRegressionTest {
    @Test
    fun officialHashUtilAndCoreCompletionAckValidatorMatch() {
        val tempFile = Files.createTempFile("abdm-checksum", ".bin").toFile()
        try {
            tempFile.writeBytes("JolufaSoft-ABDM-Upstream-Sync-Check".toByteArray())
            val percents = mutableListOf<Int>()
            val fromSharedHashUtil = HashUtil.fileHash(
                algorithm = FileChecksumAlgorithm.SHA256.algorithm,
                file = tempFile,
            ) { percents += it }
            val fromCoreAckValidator = CompletionAckValidator.sha256OfFile(tempFile)

            assertEquals(fromSharedHashUtil, fromCoreAckValidator)
            assertEquals(100, percents.lastOrNull())

            val parsed = FileChecksum.fromNullableString("SHA-256:${fromSharedHashUtil.uppercase()}")
            val expected = FileChecksum(FileChecksumAlgorithm.SHA256.algorithm, fromSharedHashUtil)
            assertEquals(expected, parsed)
            assertEquals(expected.hashCode(), parsed.hashCode())
            assertEquals(
                fromSharedHashUtil,
                CompletionAckValidator.extractSha256FromChecksumString(parsed.toString()),
            )
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun customLocaleKeysPreservedInEnglishAndSpanish() {
        val expectedCustomKeys = listOf(
            "media_download_page_video_best",
            "media_download_video_spanish_captions",
            "media_download_page_audio_mp3",
            "media_download_all_captions_srt",
            "media_preparing_audio",
            "media_preparing_captions",
            "media_preparing_video_spanish_captions",
            "media_preparing_video",
            "media_download_saved",
            "media_download_failed",
            "media_unknown_error",
            "media_detected_count",
            "link_intermediate_resolving",
            "link_intermediate_failed",
            "shortxlinks_test_pair",
        )
        val projectRoot = generateSequence(File(".").absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "shared/resources").isDirectory }
            ?: error("Could not locate project root from ${File(".").absolutePath}")

        for (localeFile in listOf("en_US.properties", "es_ES.properties")) {
            val file = File(
                projectRoot,
                "shared/resources/src/commonMain/resources/com/abdownloadmanager/resources/locales/$localeFile",
            )
            assertTrue("Missing locale file ${file.absolutePath}", file.isFile)
            val props = Properties().apply {
                file.bufferedReader(Charsets.UTF_8).use { load(it) }
            }
            for (key in expectedCustomKeys) {
                val value = props.getProperty(key)
                assertNotNull("Missing custom key '$key' in $localeFile", value)
                assertTrue("Blank custom key '$key' in $localeFile", value.isNotBlank())
            }
            assertNotNull("Upstream key scan_qr_code should exist in $localeFile", props.getProperty("scan_qr_code"))
        }
    }
}

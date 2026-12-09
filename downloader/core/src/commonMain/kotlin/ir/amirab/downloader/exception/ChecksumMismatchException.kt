package ir.amirab.downloader.exception

class ChecksumMismatchException(
    msg: String,
) : DownloadValidationException(msg) {
    constructor(
        expectedSha256: String,
        actualSha256: String,
    ) : this(
        "Downloaded file SHA-256 mismatch: expected=$expectedSha256 actual=$actualSha256"
    )

    override fun isCritical(): Boolean = true
}

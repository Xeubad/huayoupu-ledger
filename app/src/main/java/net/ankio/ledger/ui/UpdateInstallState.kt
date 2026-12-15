package net.ankio.ledger.ui

import java.io.File
import java.time.Instant

internal data class UpdateInstallTarget(val verified: VerifiedUpdate, val file: File) {
    val release get() = verified.manifest

    suspend fun verifyApk(
        checkpoint: () -> UpdateCheckpoint?, now: () -> Instant,
        installed: () -> ApkIdentity, candidate: (File) -> ApkIdentity?
    ) {
        verified.requireCurrent(checkpoint(), now())
        verifyUpdateBytes(file, release)
        val identity = candidate(file)
        if (identity == null || !matchesUpdateApk(release, installed(), identity)) {
            throw UpdateTrustFailure("安装包的应用身份、版本或签名与拾账正式版不一致")
        }
        verified.requireCurrent(checkpoint(), now())
    }
}

internal class PendingUpdateInstall private constructor(val filename: String, private val envelope: ByteArray) {
    fun signedEnvelope(): ByteArray = envelope.copyOf()

    suspend fun restore(
        directory: File, verifier: UpdateManifestVerifier, checkpoint: () -> UpdateCheckpoint?, now: () -> Instant,
        installed: () -> ApkIdentity, candidate: (File) -> ApkIdentity?
    ): UpdateInstallTarget {
        val verified = verifier.verify(envelope, now())
        val root = directory.canonicalFile
        val file = File(root, filename)
        if (!file.isFile || file.canonicalFile != file) throw UpdateTrustFailure("已下载的安装包不可用")
        return UpdateInstallTarget(verified, file).also { it.verifyApk(checkpoint, now, installed, candidate) }
    }

    companion object {
        private val APK_NAME = Regex("verified-[0-9]{1,20}\\.apk")

        fun from(filename: String?, envelope: ByteArray?): PendingUpdateInstall? {
            if (filename == null || !APK_NAME.matches(filename) || envelope == null ||
                envelope.size !in 1..UPDATE_MANIFEST_LIMIT) return null
            return PendingUpdateInstall(filename, envelope.copyOf())
        }
    }
}

internal class UpdateInstallPermission {
    data class Snapshot(val pending: PendingUpdateInstall, val returned: Boolean)

    private var state: Snapshot? = null
    val awaitingResult get() = state != null

    fun begin(pending: PendingUpdateInstall) { state = Snapshot(pending, false) }
    fun returned() { state = state?.copy(returned = true) }
    fun snapshot() = state
    fun restore(snapshot: Snapshot) { state = snapshot }
    fun clear() { state = null }

    fun takeIfReturned(): PendingUpdateInstall? {
        val pending = state?.takeIf { it.returned }?.pending ?: return null
        clear()
        return pending
    }
}

package com.stremio.mobile.update

import android.content.Context
import android.os.Build
import com.stremio.mobile.BuildConfig
import com.stremio.mobile.core.extensions.use
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.coroutineContext

data class UpdateInfo(
    val versionName: String,
    val tagName: String,
    val apkName: String,
    val apkUrl: String,
    val sha256Url: String?,
    val releaseNotes: String,
)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val info: UpdateInfo) : UpdateState
    data class Downloading(
        val bytesRead: Long,
        val totalBytes: Long?,
        val progress: Float?,
    ) : UpdateState
    data class ReadyToInstall(
        val file: File,
        val needsUnknownSourcesPermission: Boolean = false,
    ) : UpdateState
    data class Error(val message: String) : UpdateState
}

class UpdateRepository(private val context: Context) {
    suspend fun check(): UpdateState = withContext(Dispatchers.IO) {
        val repo = BuildConfig.UPDATE_GITHUB_REPO.trim().trim('/')
        if (repo.isEmpty()) {
            return@withContext UpdateState.Error("In-app updates are not configured for this build.")
        }
        val latestReleaseUrl = "https://api.github.com/repos/$repo/releases/latest"
        val connection = (URL(latestReleaseUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "Almio/${BuildConfig.VERSION_NAME}")
        }

        connection.use {
            if (it.responseCode !in 200..299) {
                return@withContext UpdateState.Error("GitHub returned HTTP ${it.responseCode}.")
            }

            val release = JSONObject(it.inputStream.bufferedReader().use { reader -> reader.readText() })
            val tagName = release.optString("tag_name").takeIf { tag -> tag.isNotBlank() }
                ?: return@withContext UpdateState.Error("Latest release has no tag.")
            val remoteVersion = tagName.removePrefix("v").removePrefix("V")
            val parsedRemote = parseSemver(remoteVersion)
            if (parsedRemote == null || parsedRemote.prerelease.isNotEmpty()) {
                return@withContext UpdateState.UpToDate
            }
            if (compareSemver(remoteVersion, BuildConfig.VERSION_NAME) <= 0) {
                return@withContext UpdateState.UpToDate
            }

            val assets = release.optJSONArray("assets")
                ?: return@withContext UpdateState.Error("Latest release has no assets.")
            val parsedAssets = buildList {
                for (index in 0 until assets.length()) {
                    val item = assets.optJSONObject(index) ?: continue
                    val name = item.optString("name")
                    val url = item.optString("browser_download_url")
                    if (name.isNotBlank() && url.isNotBlank()) {
                        add(ReleaseAsset(name = name, url = url))
                    }
                }
            }

            val apkAsset = selectApkAsset(parsedAssets)
                ?: return@withContext UpdateState.Error("No compatible APK found for this device.")
            val checksumAsset = parsedAssets.firstOrNull { asset ->
                asset.name.equals("SHA256SUMS.txt", ignoreCase = true) ||
                    asset.name.endsWith("-SHA256SUMS.txt", ignoreCase = true)
            }

            UpdateState.Available(
                UpdateInfo(
                    versionName = remoteVersion,
                    tagName = tagName,
                    apkName = File(apkAsset.name).name,
                    apkUrl = apkAsset.url,
                    sha256Url = checksumAsset?.url,
                    releaseNotes = release.optString("body").takeIf { body -> body.isNotBlank() }.orEmpty(),
                )
            )
        }
    }

    suspend fun download(
        info: UpdateInfo,
        onProgress: (bytesRead: Long, totalBytes: Long?) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val safeApkName = File(info.apkName).name
        require(safeApkName.isNotBlank() && safeApkName != "." && safeApkName != "..") { "Invalid APK filename." }
        val updatesDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "updates").apply { mkdirs() }
        val destination = File(updatesDir, safeApkName)
        val partial = File(updatesDir, "$safeApkName.part")
        if (partial.exists()) {
            partial.delete()
        }

        try {
            val connection = (URL(info.apkUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("Accept", "application/vnd.android.package-archive")
                setRequestProperty("User-Agent", "Almio/${BuildConfig.VERSION_NAME}")
            }

            var total: Long? = null
            var bytesRead = 0L
            connection.use {
                if (it.responseCode !in 200..299) {
                    throw IllegalStateException("APK download failed with HTTP ${it.responseCode}.")
                }
                total = it.contentLengthLong.takeIf { length -> length > 0L }
                var lastProgressAtMs = 0L
                it.inputStream.use { input ->
                    partial.outputStream().use { output ->
                        val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            if (read > 0) {
                                output.write(buffer, 0, read)
                                bytesRead += read
                                val now = System.currentTimeMillis()
                                if (lastProgressAtMs == 0L || now - lastProgressAtMs >= PROGRESS_THROTTLE_MS) {
                                    lastProgressAtMs = now
                                    onProgress(bytesRead, total)
                                }
                            }
                        }
                    }
                }
                coroutineContext.ensureActive()
                onProgress(bytesRead, total)
            }

            if (bytesRead <= 0L) {
                throw IllegalStateException("Downloaded APK is empty.")
            }
            if (total != null && bytesRead != total) {
                throw IllegalStateException("APK download truncated ($bytesRead of $total bytes).")
            }

            info.sha256Url?.let { checksumUrl ->
                val expected = fetchExpectedSha256(checksumUrl, safeApkName)
                val actual = partial.sha256()
                if (!actual.equals(expected, ignoreCase = true)) {
                    throw IllegalStateException("Downloaded APK checksum did not match the release checksum.")
                }
            }

            if (destination.exists()) {
                destination.delete()
            }
            if (!partial.renameTo(destination)) {
                partial.copyTo(destination, overwrite = true)
                if (!destination.exists() || destination.length() != bytesRead) {
                    throw IllegalStateException("Failed to finalize downloaded APK.")
                }
                partial.delete()
            }
            destination
        } catch (t: Throwable) {
            partial.delete()
            throw t
        }
    }

    private fun selectApkAsset(assets: List<ReleaseAsset>): ReleaseAsset? {
        Build.SUPPORTED_ABIS.forEach { abi ->
            assets.firstOrNull { asset ->
                asset.name.endsWith("-$abi-release.apk", ignoreCase = true)
            }?.let { return it }
        }
        return assets.firstOrNull { asset ->
            asset.name.endsWith("-universal-release.apk", ignoreCase = true)
        }
    }

    private fun fetchExpectedSha256(checksumUrl: String, apkName: String): String {
        val connection = (URL(checksumUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("Accept", "text/plain")
            setRequestProperty("User-Agent", "Almio/${BuildConfig.VERSION_NAME}")
        }

        return connection.use {
            if (it.responseCode !in 200..299) {
                throw IllegalStateException("Failed to fetch release checksums (HTTP ${it.responseCode}).")
            }
            val parsedHash = it.inputStream.bufferedReader().use { reader ->
                reader.lineSequence()
                    .map { line -> line.trim() }
                    .filter { line -> line.isNotEmpty() }
                    .firstNotNullOfOrNull { line ->
                        val parts = line.split(Regex("\\s+"), limit = 2)
                        if (parts.size == 2) {
                            val hash = parts[0]
                            val file = parts[1].removePrefix("*").substringAfterLast('/')
                            if (file == apkName && SHA256_HEX_REGEX.matches(hash)) hash else null
                        } else {
                            null
                        }
                    }
            }
            parsedHash ?: throw IllegalStateException("Release checksum file did not contain a valid SHA-256 for $apkName.")
        }
    }

    private fun File.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().use { input ->
            val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                if (read > 0) {
                    digest.update(buffer, 0, read)
                }
            }
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(Locale.US, byte.toInt() and 0xff) }
    }

    private data class ReleaseAsset(
        val name: String,
        val url: String,
    )

    internal data class Semver(
        val major: Int,
        val minor: Int,
        val patch: Int,
        val prerelease: List<String>,
    )

    companion object {
        private const val DOWNLOAD_BUFFER_SIZE = 64 * 1024
        private const val PROGRESS_THROTTLE_MS = 100L
        private val SEMVER_REGEX = Regex("""^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$""")
        private val SHA256_HEX_REGEX = Regex("""^[0-9a-fA-F]{64}$""")

        internal fun parseSemver(version: String): Semver? {
            val cleaned = version.trim().removePrefix("v").removePrefix("V")
            val match = SEMVER_REGEX.matchEntire(cleaned) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            val preRaw = match.groupValues[4]
            val prerelease = if (preRaw.isEmpty()) emptyList() else preRaw.split('.')
            return Semver(major = major, minor = minor, patch = patch, prerelease = prerelease)
        }

        internal fun compareSemver(remote: String, current: String): Int {
            val remoteSemver = parseSemver(remote) ?: return 0
            val currentSemver = parseSemver(current) ?: return 0
            val coreDiff = compareValuesBy(remoteSemver, currentSemver, { it.major }, { it.minor }, { it.patch })
            if (coreDiff != 0) return coreDiff

            val remotePre = remoteSemver.prerelease
            val currentPre = currentSemver.prerelease
            if (remotePre.isEmpty() && currentPre.isEmpty()) return 0
            if (remotePre.isEmpty()) return 1
            if (currentPre.isEmpty()) return -1

            val maxLen = maxOf(remotePre.size, currentPre.size)
            for (i in 0 until maxLen) {
                val a = remotePre.getOrNull(i) ?: return -1
                val b = currentPre.getOrNull(i) ?: return 1
                val aNum = a.toBigIntegerOrNull()
                val bNum = b.toBigIntegerOrNull()
                val diff = when {
                    aNum != null && bNum != null -> aNum.compareTo(bNum)
                    aNum != null -> -1 // numeric identifiers always have lower precedence than non-numeric
                    bNum != null -> 1
                    else -> a.compareTo(b)
                }
                if (diff != 0) return diff
            }
            return 0
        }
    }
}

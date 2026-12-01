package com.lagradost.cloudstream3.ui.settings

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.network.UpdateNetworkClient
import com.lagradost.cloudstream3.utils.InAppUpdater
import com.lagradost.cloudstream4.viewmodels.GithubFile
import com.lagradost.cloudstream4.viewmodels.GithubRepository
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.FileNotFoundException
import kotlin.jvm.Throws

object GithubReleases : GithubRepository {
    const val APK_USERNAME = "abir614"
    const val APK_REPOSITORY = "cloudstream"
    const val APK_PRERELEASE = "pre-release"
    const val APK_CONTENT_TYPE = "application/vnd.android.package-archive"

    @Serializable
    private data class GithubAsset(
        @JsonProperty("name") @SerialName("name") val name: String,
        @JsonProperty("size") @SerialName("size") val size: Int, // Size in bytes
        @JsonProperty("browser_download_url") @SerialName("browser_download_url") val browserDownloadUrl: String,
        @JsonProperty("content_type") @SerialName("content_type") val contentType: String, // application/vnd.android.package-archive
        @JsonProperty("digest") @SerialName("digest") val digest: String? = null, // sha256:..., may be null
    )

    @Serializable
    private data class GithubRelease(
        @JsonProperty("tag_name") @SerialName("tag_name") val tagName: String, // Version code
        @JsonProperty("body") @SerialName("body") val body: String, // Description
        @JsonProperty("assets") @SerialName("assets") val assets: List<GithubAsset>,
        @JsonProperty("target_commitish") @SerialName("target_commitish") val targetCommitish: String, // Branch
        @JsonProperty("prerelease") @SerialName("prerelease") val prerelease: Boolean,
        @JsonProperty("node_id") @SerialName("node_id") val nodeId: String,
        @JsonProperty("created_at") @SerialName("created_at") val createdAt: String, // YYYY-MM-DDTHH:MM:SSZ
    )

    @Serializable
    private data class GithubObject(
        @JsonProperty("sha") @SerialName("sha") val sha: String, // SHA-256 hash
        //@JsonProperty("type") @SerialName("type") val type: String,
        ///@JsonProperty("url") @SerialName("url") val url: String,
    )

    @Serializable
    private data class GithubTag(
        //@JsonProperty("node_id") @SerialName("node_id") val nodeId: String,
        @JsonProperty("object") @SerialName("object") val githubObject: GithubObject,
    )

    private val defaultHeaders = mapOf("Accept" to "application/vnd.github.v3+json")

    // All GitHub network calls use the certificate-pinned + SSRF-safe client instead of
    // the shared 'app' client, so a compromised system CA cannot spoof update manifests.
    private val github get() = UpdateNetworkClient.requests

    @Throws
    suspend fun getShaFromTag(
        userName: String,
        repository: String,
        tag: String,
    ): String? {
        try {
            val res = github.get(
                url = "https://api.github.com/repos/$userName/$repository/git/ref/tags/$tag",
                headers = defaultHeaders
            )
            if (res.isSuccessful) {
                val sha = res.parsedSafe<GithubTag>()?.githubObject?.sha
                if (!sha.isNullOrBlank()) return sha
            }
        } catch (_: Throwable) {}

        // Fallback: If api.github.com is rate-limited, read commit SHA from CDN release.json
        try {
            val cdnRes = github.get("https://github.com/$userName/$repository/releases/download/$tag/release.json")
            if (cdnRes.isSuccessful) {
                val cdnRelease = cdnRes.parsedSafe<GithubRelease>()
                val targetSha = cdnRelease?.targetCommitish?.trim()
                if (!targetSha.isNullOrBlank() && targetSha.matches(Regex("^[0-9a-fA-F]{7,40}$"))) {
                    return targetSha
                }
            }
        } catch (_: Throwable) {}

        return null
    }

    @Throws
    suspend fun getLatestReleaseFile(
        userName: String,
        repository: String,
        prerelease: Boolean,
        prereleaseTag: String,
        contentType: String,
    ): GithubFile? {
        val latestReleaseUrl = if (prerelease) {
            // Find the release object
            // https://docs.github.com/en/rest/releases/releases?apiVersion=2026-03-10#get-a-release-by-tag-name
            "https://api.github.com/repos/$userName/$repository/releases/tags/$prereleaseTag"
        } else {
            // Just get the latest release
            // https://docs.github.com/en/rest/releases/releases?apiVersion=2026-03-10#get-the-latest-release
            // The latest release is the most recent non-prerelease, non-draft release, sorted by the created_at attribute
            "https://api.github.com/repos/$userName/$repository/releases/latest"
        }

        var latestRelease: GithubRelease? = null

        try {
            val response = github.get(
                url = latestReleaseUrl,
                headers = defaultHeaders
            )

            if (response.isSuccessful) {
                latestRelease = response.parsedSafe<GithubRelease>()
            } else if (response.code == 403 || response.code == 429) {
                android.util.Log.i("GithubReleases", "GitHub REST API rate limit exceeded (HTTP ${response.code}). Falling back to rate-limit-free CDN release manifest.")
            } else {
                android.util.Log.i("GithubReleases", "GitHub REST API returned HTTP ${response.code}. Attempting CDN fallback.")
            }
        } catch (t: Throwable) {
            android.util.Log.i("GithubReleases", "Primary GitHub API check error: ${t.message}. Attempting CDN fallback.")
        }

        // Rate-limit proof CDN fallback: Fetches release.json directly from GitHub Release CDN (Fastly/Azure) with 0 rate limits
        if (latestRelease == null) {
            val cdnUrls = listOf(
                if (prerelease) {
                    "https://github.com/$userName/$repository/releases/download/$prereleaseTag/release.json"
                } else {
                    "https://github.com/$userName/$repository/releases/latest/download/release.json"
                },
                "https://raw.githubusercontent.com/$userName/$repository/master/release.json"
            )
            for (cdnUrl in cdnUrls) {
                try {
                    val cdnResponse = github.get(cdnUrl)
                    if (cdnResponse.isSuccessful) {
                        val parsed = cdnResponse.parsedSafe<GithubRelease>()
                        if (parsed != null && parsed.assets.isNotEmpty()) {
                            android.util.Log.i("GithubReleases", "Successfully resolved release update via rate-limit-free CDN manifest: $cdnUrl")
                            latestRelease = parsed
                            break
                        }
                    }
                } catch (t: Throwable) {
                    android.util.Log.w("GithubReleases", "CDN fallback fetch failed for $cdnUrl: ${t.message}")
                }
            }
        }

        if (latestRelease == null) {
            return null
        }

        val apkAssets = latestRelease.assets.filter { asset ->
            asset.contentType == contentType || asset.name.endsWith(".apk")
        }.sortedWith(compareByDescending { asset ->
            InAppUpdater.parseVersionScore(InAppUpdater.extractVersionFromFileName(asset.name))
        })

        if (apkAssets.isEmpty()) {
            return null
        }

        // Intelligently select best matching APK for running device architecture in priority order
        val supportedAbis = android.os.Build.SUPPORTED_ABIS?.toList() ?: emptyList()
        var foundAsset: GithubAsset? = null
        for (abi in supportedAbis) {
            val match = when {
                abi.contains("arm64") -> apkAssets.firstOrNull { it.name.contains("arm64-v8a") }
                abi.contains("armeabi") -> apkAssets.firstOrNull { it.name.contains("armeabi-v7a") }
                abi == "x86_64" -> apkAssets.firstOrNull { it.name.contains("x86_64") }
                abi == "x86" -> apkAssets.firstOrNull { it.name.contains("-x86.") || it.name.contains("-x86-") }
                else -> null
            }
            if (match != null) {
                foundAsset = match
                break
            }
        }
        if (foundAsset == null) {
            foundAsset = apkAssets.firstOrNull { it.name.contains("universal") }
                ?: apkAssets.firstOrNull()
                ?: return null
        }

        val sumsAsset = latestRelease.assets.firstOrNull {
            it.name.equals("SHA256SUMS", ignoreCase = true) || it.name.equals("SHA256SUMS.txt", ignoreCase = true)
        }
        var signatureRejected = false
        val digest = sumsAsset?.let { asset ->
            try {
                val sumsResp = github.get(asset.browserDownloadUrl)
                val sumsText = sumsResp.okhttpResponse.use { http ->
                    if (http.isSuccessful) sumsResp.text else null
                }
                if (sumsText.isNullOrBlank()) {
                    null
                } else {
                    val sigAsset = latestRelease.assets.firstOrNull {
                        it.name.equals("SHA256SUMS.sig", ignoreCase = true) ||
                            it.name.equals("SHA256SUMS.minisig", ignoreCase = true)
                    }
                    val sigValid = if (sigAsset != null) {
                        val sigResp = github.get(sigAsset.browserDownloadUrl)
                        val sigText = sigResp.okhttpResponse.use { http ->
                            if (http.isSuccessful) sigResp.text.trim() else ""
                        }
                        com.lagradost.cloudstream3.utils.UpdateSecurityGate.verifyUpdateManifestSignature(sumsText, sigText)
                    } else {
                        !com.lagradost.cloudstream3.utils.UpdateSecurityGate.isManifestSignatureRequired()
                    }
                    if (!sigValid) {
                        android.util.Log.e("GithubReleases", "Ed25519 signature missing or invalid for SHA256SUMS manifest!")
                        signatureRejected = true
                        null
                    } else {
                        val hash = sumsText.lines().firstOrNull { line ->
                            val parts = line.trim().split("""\s+""".toRegex())
                            parts.size >= 2 && parts.last().removePrefix("*") == foundAsset.name
                        }?.trim()?.split("""\s+""".toRegex())?.firstOrNull()?.lowercase()
                        if (!hash.isNullOrBlank()) "sha256:$hash" else null
                    }
                }
            } catch (_: Throwable) {
                null
            }
        } ?: if (signatureRejected) {
            return null
        } else {
            if (com.lagradost.cloudstream3.utils.UpdateSecurityGate.isManifestSignatureRequired()) {
                android.util.Log.e("GithubReleases", "Mandatory SHA256SUMS manifest missing when Ed25519 verification is active!")
                return null
            }
            foundAsset.digest
        }

        return GithubFile(
            digest = digest,
            downloadUrl = foundAsset.browserDownloadUrl,
            displayName = latestRelease.tagName,
            changeLog = latestRelease.body,
            tagName = latestRelease.tagName,
            nodeId = latestRelease.nodeId,
        )
    }

    @Throws
    override suspend fun getSha(
        userName: String,
        repository: String,
        tag: String,
    ): String {
        return getShaFromTag(userName, repository, tag) ?: throw FileNotFoundException("Tag SHA not found")
    }

    @Throws
    override suspend fun getRelease(
        userName: String,
        repository: String,
        prerelease: Boolean,
        prereleaseTag: String,
        contentType: String,
    ): GithubFile {
        return getLatestReleaseFile(
            userName = userName,
            repository = repository,
            prerelease = prerelease,
            prereleaseTag = prereleaseTag,
            contentType = contentType,
        ) ?: throw FileNotFoundException("Release file not found")
    }
}
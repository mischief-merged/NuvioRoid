package com.nuvio.app.features.updater

import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.encodedPath
import io.ktor.http.takeFrom
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.updates_github_api_error
import nuvio.composeapp.generated.resources.updates_secure_feed_required
import org.jetbrains.compose.resources.getString

internal const val MAX_RELEASE_NOTE_CHARS = 65_536

internal enum class UpdateFeedKind {
    PUBLIC_GITHUB,
    PRIVATE_MANIFEST,
}

internal data class UpdateFeedInfo(
    val kind: UpdateFeedKind,
    val location: String,
)

internal data class NuvioRoidUpdateCandidate(
    val version: NuvioRoidVersion,
    val versionDisplay: String,
    val tag: String,
    val title: String,
    val notes: String,
    val releaseUrl: String?,
    val assetName: String,
    val assetUrl: String,
    val assetSizeBytes: Long?,
    val expectedSha256: String?,
    val feedKind: UpdateFeedKind,
    val releaseHistory: List<ReleaseNoteEntry> = emptyList(),
)

internal interface UpdateFeed {
    val info: UpdateFeedInfo
    suspend fun fetchLatest(): Result<NuvioRoidUpdateCandidate?>
}

internal interface FeedTextFetcher {
    suspend fun fetchHttp(url: String, headers: Map<String, String> = emptyMap()): Result<FeedHttpResponse>
    suspend fun readLocal(location: String): Result<String>
}

data class FeedHttpResponse(
    val status: Int,
    val body: String,
    val redirectLocation: String? = null,
)

internal object DefaultFeedTextFetcher : FeedTextFetcher {
    override suspend fun fetchHttp(url: String, headers: Map<String, String>): Result<FeedHttpResponse> =
        fetchHttpsFeedText(url, headers) { address, requestHeaders ->
            AppUpdaterPlatform.fetchUpdateFeedText(address, requestHeaders).getOrThrow()
        }

    override suspend fun readLocal(location: String): Result<String> =
        AppUpdaterPlatform.readLocalFeedText(location)
}

/** Checks every redirect before following it, including release-asset redirects. */
internal suspend fun fetchHttpsFeedText(
    url: String,
    headers: Map<String, String>,
    request: suspend (String, Map<String, String>) -> FeedHttpResponse,
): Result<FeedHttpResponse> = runCatching {
    var address = url
    repeat(6) {
        val parsed = Url(address)
        require(PrivateManifestUpdateFeed.isHttpsLocation(address) && parsed.user == null && parsed.password == null && !address.contains('#')) {
            getString(Res.string.updates_secure_feed_required)
        }
        val response = request(address, headers)
        if (response.status !in listOf(301, 302, 303, 307, 308)) return@runCatching response
        val location = response.redirectLocation ?: error(getString(Res.string.updates_secure_feed_required))
        require(!location.contains('#')) { getString(Res.string.updates_secure_feed_required) }
        address = resolveFeedRedirect(address, location)
    }
    error(getString(Res.string.updates_secure_feed_required))
}

internal fun resolveFeedRedirect(address: String, location: String): String {
    // A query-only redirect keeps the complete current path.
    if (location.startsWith("?")) return address.substringBefore('?') + location
    if (location.isEmpty()) return address
    return URLBuilder(address).apply {
        takeFrom(location)
        val path = encodedPath
        val parts = mutableListOf<String>()
        path.split('/').forEach { part ->
            when (part) {
                "." -> Unit
                ".." -> if (parts.size > 1) parts.removeAt(parts.lastIndex)
                else -> parts.add(part)
            }
        }
        if (path.endsWith("/.") || path.endsWith("/..")) parts.add("")
        encodedPath = parts.joinToString("/").ifEmpty { "/" }
    }.buildString()
}

internal object UpdateFeedSelector {
    const val PUBLIC_OWNER = "mischief-merged"
    const val PUBLIC_REPO = "NuvioRoid"

    fun currentFeed(
        configuredFeedLocation: String = NuvioRoidUpdateConfig.FEED_LOCATION,
        hostArch: String = AppUpdaterPlatform.currentHostArch(),
        fetcher: FeedTextFetcher = DefaultFeedTextFetcher,
    ): UpdateFeed {
        val trimmed = configuredFeedLocation.trim()
        return if (trimmed.isNotEmpty() && !trimmed.equals("public", ignoreCase = true)) {
            PrivateManifestUpdateFeed(feedLocation = trimmed, fetcher = fetcher)
        } else {
            PublicGitHubUpdateFeed(hostArch = hostArch, fetcher = fetcher)
        }
    }
}

internal class PublicGitHubUpdateFeed(
    private val hostArch: String = AppUpdaterPlatform.currentHostArch(),
    private val fetcher: FeedTextFetcher = DefaultFeedTextFetcher,
) : UpdateFeed {
    override val info: UpdateFeedInfo = UpdateFeedInfo(
        kind = UpdateFeedKind.PUBLIC_GITHUB,
        location = "${UpdateFeedSelector.PUBLIC_OWNER}/${UpdateFeedSelector.PUBLIC_REPO}",
    )

    private val releasesUrl: String = "https://api.github.com/repos/${UpdateFeedSelector.PUBLIC_OWNER}/${UpdateFeedSelector.PUBLIC_REPO}/releases?per_page=100"

    override suspend fun fetchLatest(): Result<NuvioRoidUpdateCandidate?> = runCatching {
        val response = fetcher.fetchHttp(
            url = releasesUrl,
            headers = mapOf(
                "Accept" to "application/vnd.github+json",
                "User-Agent" to "NuvioRoid",
            ),
        ).getOrThrow()
        if (response.status == 404) return@runCatching null
        if (response.status !in 200..299) {
            error(getString(Res.string.updates_github_api_error, response.status))
        }
        val selected = selectNewestGitHubRelease(response.body, hostArch) ?: return@runCatching null
        require(isReleaseAssetUrl(selected.dmgAsset, selected.release.tagName.orEmpty()) &&
            isReleaseAssetUrl(selected.sumsAsset, selected.release.tagName.orEmpty())) { "release-assets-required" }
        require(selected.release.body.orEmpty().length <= MAX_RELEASE_NOTE_CHARS && selected.release.name.orEmpty().length <= 8192) { "release-notes-too-long" }
        val releaseHistory = collectGitHubReleaseNotes(response.body)
        val sumsResponse = fetcher.fetchHttp(
            url = selected.sumsAsset.browserDownloadUrl,
            headers = mapOf("User-Agent" to "NuvioRoid"),
        ).getOrThrow()
        if (sumsResponse.status !in 200..299) {
            error(getString(Res.string.updates_github_api_error, sumsResponse.status))
        }
        val checksums = parseSha256Sums(sumsResponse.body)
        val expectedSha256 = checksums[selected.dmgAsset.name]
        require(expectedSha256 != null) { "checksum-missing" }
        selected.toCandidate(expectedSha256, releaseHistory)
    }

    internal data class SelectedGitHubRelease(
        val release: GitHubReleaseDto,
        val version: NuvioRoidVersion,
        val dmgAsset: GitHubAssetDto,
        val sumsAsset: GitHubAssetDto,
    ) {
        fun toCandidate(
            expectedSha256: String?,
            releaseHistory: List<ReleaseNoteEntry> = emptyList(),
        ): NuvioRoidUpdateCandidate {
            val tag = release.tagName.orEmpty()
            return NuvioRoidUpdateCandidate(
                version = version,
                versionDisplay = version.format(),
                tag = tag,
                title = release.name?.takeIf { it.isNotBlank() } ?: "NuvioRoid ${version.format()}",
                notes = release.body.orEmpty(),
                releaseUrl = release.htmlUrl,
                assetName = dmgAsset.name,
                assetUrl = dmgAsset.browserDownloadUrl,
                assetSizeBytes = dmgAsset.size,
                expectedSha256 = expectedSha256,
                feedKind = UpdateFeedKind.PUBLIC_GITHUB,
                releaseHistory = releaseHistory,
            )
        }
    }

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
        private val sha256LinePattern = Regex("""^([0-9a-fA-F]{64})\s+\*?(.+)$""")

        internal fun collectGitHubReleaseNotes(responseBody: String): List<ReleaseNoteEntry> {
            val releases = json.decodeFromString<List<GitHubReleaseDto>>(responseBody)
            return releases
                .asSequence()
                .filterNot(GitHubReleaseDto::draft)
                .filter { it.body.orEmpty().length <= MAX_RELEASE_NOTE_CHARS && it.name.orEmpty().length <= 8192 }
                .mapNotNull { release ->
                    val tag = release.tagName?.trim().orEmpty()
                    if (!tag.startsWith(NuvioRoidVersion.TAG_PREFIX)) return@mapNotNull null
                    val version = NuvioRoidVersion.parse(tag) ?: return@mapNotNull null
                    ReleaseNoteEntry(
                        version = version,
                        versionDisplay = version.format(),
                        tag = tag,
                        title = release.name?.takeIf { it.isNotBlank() } ?: "NuvioRoid ${version.format()}",
                        notes = release.body.orEmpty(),
                        releaseUrl = release.htmlUrl,
                    )
                }
                .distinctBy { it.version }
                .sortedByDescending { it.version }
                .toList()
        }

        internal fun selectNewestGitHubRelease(
            responseBody: String,
            hostArch: String,
        ): SelectedGitHubRelease? {
            val releases = json.decodeFromString<List<GitHubReleaseDto>>(responseBody)
            return releases
                .asSequence()
                .filterNot(GitHubReleaseDto::draft)
                .mapNotNull { release ->
                    val tag = release.tagName?.trim().orEmpty()
                    if (!tag.startsWith(NuvioRoidVersion.TAG_PREFIX)) return@mapNotNull null
                    val version = NuvioRoidVersion.parse(tag) ?: return@mapNotNull null
                    val arch = normalizeMacArch(hostArch).takeIf { it == "arm64" || it == "x86_64" } ?: return@mapNotNull null
                    val name = "NuvioRoid-${version.format()}-macos-$arch.dmg"
                    val dmgAsset = release.assets.singleOrNull { it.name == name } ?: return@mapNotNull null
                    val sumsAsset = release.assets.singleOrNull { it.name == "SHA256SUMS.txt" } ?: return@mapNotNull null
                    SelectedGitHubRelease(
                        release = release,
                        version = version,
                        dmgAsset = dmgAsset,
                        sumsAsset = sumsAsset,
                    )
                }
                .sortedByDescending { it.version }
                .firstOrNull()
        }

        internal fun parseSha256Sums(content: String): Map<String, String> {
            val map = linkedMapOf<String, String>()
            val ambiguous = mutableSetOf<String>()
            content.lineSequence().forEach { rawLine ->
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEach
                val match = sha256LinePattern.matchEntire(line) ?: return@forEach
                val digest = match.groupValues[1].lowercase()
                val name = match.groupValues[2].trim()
                if (!name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*")) || name in ambiguous) return@forEach
                if (map[name]?.let { it != digest } == true) { map.remove(name); ambiguous += name }
                else map[name] = digest
            }
            return map
        }

        internal fun isReleaseAssetUrl(asset: GitHubAssetDto, tag: String): Boolean =
            asset.name.matches(Regex("[A-Za-z0-9._-]+")) &&
                asset.browserDownloadUrl == "https://github.com/${UpdateFeedSelector.PUBLIC_OWNER}/${UpdateFeedSelector.PUBLIC_REPO}/releases/download/$tag/${asset.name}"

        private fun normalizeMacArch(arch: String): String {
            val lower = arch.trim().lowercase()
            return when {
                lower == "aarch64" || lower == "arm64" -> "arm64"
                lower == "x86_64" || lower == "x64" || lower == "amd64" -> "x86_64"
                else -> lower
            }
        }
    }
}

@Serializable
internal data class PrivateManifestReleaseDto(
    val version: String,
    val build: Int? = null,
    val title: String? = null,
    val notes: String? = null,
    val releaseNotes: String? = null,
)

@Serializable
internal data class PrivateUpdateManifestDto(
    val version: String,
    val build: Int? = null,
    val path: String? = null,
    val url: String? = null,
    val dmg: String? = null,
    val app: String? = null,
    val sha256: String? = null,
    val title: String? = null,
    val notes: String? = null,
    val releaseNotes: String? = null,
    val sizeBytes: Long? = null,
    val releases: List<PrivateManifestReleaseDto> = emptyList(),
)

internal class PrivateManifestUpdateFeed(
    private val feedLocation: String,
    private val fetcher: FeedTextFetcher = DefaultFeedTextFetcher,
) : UpdateFeed {
    override val info: UpdateFeedInfo = UpdateFeedInfo(
        kind = UpdateFeedKind.PRIVATE_MANIFEST,
        location = feedLocation,
    )

    override suspend fun fetchLatest(): Result<NuvioRoidUpdateCandidate?> = runCatching {
        val rawText = if (isHttpLocation(feedLocation)) {
            require(isHttpsLocation(feedLocation)) { getString(Res.string.updates_secure_feed_required) }
            val response = fetcher.fetchHttp(
                url = feedLocation,
                headers = mapOf(
                    "Accept" to "application/json",
                    "User-Agent" to "NuvioRoid",
                ),
            ).getOrThrow()
            if (response.status == 404) return@runCatching null
            if (response.status !in 200..299) {
                error("Private update feed returned HTTP ${response.status}")
            }
            response.body
        } else {
            fetcher.readLocal(feedLocation).getOrThrow()
        }
        val candidate = parseManifest(rawText, feedLocation)
        val sumsLocation = resolveRelativeLocation("SHA256SUMS.txt", candidate.assetUrl)
        val sums = if (isHttpsLocation(sumsLocation)) {
            val response = fetcher.fetchHttp(sumsLocation, mapOf("User-Agent" to "NuvioRoid")).getOrThrow()
            require(response.status in 200..299) { "checksum-missing" }
            response.body
        } else fetcher.readLocal(sumsLocation).getOrThrow()
        val digest = PublicGitHubUpdateFeed.parseSha256Sums(sums)[candidate.assetName]
        require(digest != null && (candidate.expectedSha256 == null || candidate.expectedSha256 == digest)) { "checksum-missing-or-mismatched" }
        candidate.copy(expectedSha256 = digest)
    }

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        internal fun parseManifest(
            rawJson: String,
            feedLocation: String,
        ): NuvioRoidUpdateCandidate {
            require(!isHttpLocation(feedLocation) || isHttpsLocation(feedLocation)) { "https-required" }
            val dto = json.decodeFromString<PrivateUpdateManifestDto>(rawJson)
            val version = NuvioRoidVersion.parse(dto.version, explicitBuild = dto.build)
                ?: error("Private update manifest has an invalid version: ${dto.version}")
            val rawArtifactLocation = listOf(dto.url, dto.path, dto.dmg, dto.app)
                .firstNotNullOfOrNull { it?.trim()?.takeIf(String::isNotEmpty) }
                ?: error("Private update manifest is missing a path or URL.")
            if (hasParentTraversalSegment(rawArtifactLocation)) {
                error("Private update manifest has an invalid artifact path.")
            }
            val resolvedLocation = resolveRelativeLocation(rawArtifactLocation, feedLocation)
            require(!isHttpLocation(resolvedLocation) || isHttpsLocation(resolvedLocation)) { "https-required" }
            if (isHttpLocation(feedLocation)) {
                if (!isHttpLocation(resolvedLocation)) {
                    error("Remote update manifest cannot reference a local file path.")
                }
                if (isHttpsLocation(feedLocation) && !isHttpsLocation(resolvedLocation)) {
                    error("HTTPS update manifest cannot downgrade the download to plaintext HTTP.")
                }
            }
            val rawAssetName = resolvedLocation
                .substringBefore('?')
                .substringBefore('#')
                .trimEnd('/', '\\')
                .substringAfterLast('/')
                .substringAfterLast('\\')
            if (rawAssetName == "." || rawAssetName == "..") {
                error("Private update manifest has an invalid artifact file name.")
            }
            val assetName = rawAssetName.ifBlank { "NuvioRoid-${version.format()}.dmg" }
            val normalizedSha256 = dto.sha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            val targetTag = "${NuvioRoidVersion.TAG_PREFIX}${version.format()}"
            val targetTitle = dto.title?.takeIf { it.isNotBlank() } ?: "NuvioRoid ${version.format()}"
            val targetNotes = dto.notes ?: dto.releaseNotes.orEmpty()
            require(targetNotes.length <= MAX_RELEASE_NOTE_CHARS && dto.title.orEmpty().length <= 8192 && dto.releases.all { (it.notes ?: it.releaseNotes.orEmpty()).length <= MAX_RELEASE_NOTE_CHARS && it.title.orEmpty().length <= 8192 }) { "release-notes-too-long" }
            val targetEntry = ReleaseNoteEntry(
                version = version,
                versionDisplay = version.format(),
                tag = targetTag,
                title = targetTitle,
                notes = targetNotes,
                releaseUrl = null,
            )
            val historyEntries = buildList {
                add(targetEntry)
                dto.releases.forEach { releaseDto ->
                    val parsedVersion = NuvioRoidVersion.parse(releaseDto.version, explicitBuild = releaseDto.build)
                        ?: return@forEach
                    add(
                        ReleaseNoteEntry(
                            version = parsedVersion,
                            versionDisplay = parsedVersion.format(),
                            tag = "${NuvioRoidVersion.TAG_PREFIX}${parsedVersion.format()}",
                            title = releaseDto.title?.takeIf { it.isNotBlank() }
                                ?: "NuvioRoid ${parsedVersion.format()}",
                            notes = releaseDto.notes ?: releaseDto.releaseNotes.orEmpty(),
                            releaseUrl = null,
                        ),
                    )
                }
            }
                .distinctBy { it.version }
                .sortedByDescending { it.version }
            return NuvioRoidUpdateCandidate(
                version = version,
                versionDisplay = version.format(),
                tag = targetTag,
                title = targetTitle,
                notes = targetNotes,
                releaseUrl = null,
                assetName = assetName,
                assetUrl = resolvedLocation,
                assetSizeBytes = dto.sizeBytes,
                expectedSha256 = normalizedSha256,
                feedKind = UpdateFeedKind.PRIVATE_MANIFEST,
                releaseHistory = historyEntries,
            )
        }

        internal fun isHttpLocation(location: String): Boolean =
            location.startsWith("http://", ignoreCase = true) ||
                location.startsWith("https://", ignoreCase = true)

        internal fun isHttpsLocation(location: String): Boolean =
            location.startsWith("https://", ignoreCase = true)

        private fun hasParentTraversalSegment(location: String): Boolean {
            val pathPart = location.substringBefore('?').substringBefore('#')
            return pathPart.split('/', '\\').any { it == ".." }
        }

        internal fun resolveRelativeLocation(artifactLocation: String, feedLocation: String): String {
            if (
                artifactLocation.startsWith("http://", ignoreCase = true) ||
                artifactLocation.startsWith("https://", ignoreCase = true) ||
                artifactLocation.startsWith("file://", ignoreCase = true) ||
                artifactLocation.startsWith("/") ||
                artifactLocation.startsWith("~/")
            ) {
                return artifactLocation
            }
            val cleanedArtifact = artifactLocation.removePrefix("./")
            return if (isHttpLocation(feedLocation) || feedLocation.startsWith("file://", ignoreCase = true)) {
                val baseDir = feedLocation.substringBefore('?').substringBeforeLast('/')
                "$baseDir/$cleanedArtifact"
            } else {
                val separator = if ('\\' in feedLocation && '/' !in feedLocation) '\\' else '/'
                val parent = feedLocation.substringBeforeLast(separator, missingDelimiterValue = "")
                if (parent.isEmpty()) cleanedArtifact else "$parent$separator$cleanedArtifact"
            }
        }
    }
}

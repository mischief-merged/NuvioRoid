package com.nuvio.app.features.debrid

import com.nuvio.app.features.downloads.claimedSizeFromSourceText
import com.nuvio.app.features.downloads.sizeFitsClaim
import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamClientResolve
import com.nuvio.app.features.streams.StreamItem

internal class TorboxFileSelector {
    fun selectFile(
        files: List<TorboxTorrentFileDto>,
        resolve: StreamClientResolve,
        season: Int?,
        episode: Int?,
        expectedSizeBytes: Long? = null,
    ): TorboxTorrentFileDto? = selectDebridFile(
        files = files,
        resolve = resolve,
        season = season,
        episode = episode,
        path = { it.displayName() },
        isPlayable = {
            it.mimeType.orEmpty().startsWith("video/", ignoreCase = true) || it.displayName().hasVideoExtension()
        },
        size = { it.size ?: 0L },
        expectedSizeBytes = expectedSizeBytes,
    )
}

internal class RealDebridFileSelector {
    fun selectFile(
        files: List<RealDebridTorrentFileDto>,
        resolve: StreamClientResolve,
        season: Int?,
        episode: Int?,
        expectedSizeBytes: Long? = null,
    ): RealDebridTorrentFileDto? = selectDebridFile(
        files = files,
        resolve = resolve,
        season = season,
        episode = episode,
        path = { it.path.orEmpty() },
        isPlayable = { it.displayName().hasVideoExtension() },
        size = { it.bytes ?: 0L },
        expectedSizeBytes = expectedSizeBytes,
    )
}

internal class PremiumizeDirectDownloadFileSelector {
    fun selectFile(
        files: List<PremiumizeDirectDownloadFileDto>,
        resolve: StreamClientResolve,
        season: Int?,
        episode: Int?,
        expectedSizeBytes: Long? = null,
    ): PremiumizeDirectDownloadFileDto? = selectDebridFile(
        files = files,
        resolve = resolve,
        season = season,
        episode = episode,
        path = { it.path.orEmpty() },
        isPlayable = { !it.link.isNullOrBlank() && it.displayName().hasVideoExtension() },
        size = { it.size ?: 0L },
        expectedSizeBytes = expectedSizeBytes,
    )
}

internal fun PremiumizeDirectDownloadFileDto.displayName(): String =
    path.orEmpty().substringAfterLast('/').substringAfterLast('\\').ifBlank { path.orEmpty() }

private fun <T> selectDebridFile(
    files: List<T>,
    resolve: StreamClientResolve,
    season: Int?,
    episode: Int?,
    path: (T) -> String,
    isPlayable: (T) -> Boolean,
    size: (T) -> Long,
    expectedSizeBytes: Long? = null,
): T? {
    val playable = files.filter(isPlayable)
    if (playable.isEmpty()) return null

    val names = listOfNotNull(resolve.filename, resolve.stream?.raw?.filename)
        .map { it.normalizedPath() }
        .filter { it.isNotBlank() }
        .distinct()
    for (name in names) {
        val matches = playable.matchingFiles(name, path)
        if (matches.isNotEmpty()) return matches.singleOrNull()
    }

    val episodePattern = buildEpisodePattern(season ?: resolve.season, episode ?: resolve.episode)
    if (episodePattern != null) {
        val matches = playable.filter {
            episodePattern.containsMatchIn(path(it).normalizedPath().substringAfterLast('/'))
        }
        if (matches.isNotEmpty()) return matches.singleOrNull()
    }

    val indexed = resolve.fileIdx?.let { index -> files.getOrNull(index)?.takeIf(isPlayable) }
    val expected = expectedSizeBytes?.takeIf { it > 0L }
    if (expected != null) {
        // The index or the name pointed at another file. Ask for the file of the stated size
        // before giving the source up, or before taking the largest file in the release.
        val near = playable.filter { sizeFitsClaim(size(it), expected) }
        when {
            near.size == 1 -> return near.single()
            near.size > 1 && indexed != null && sizeFitsClaim(size(indexed), expected) -> return indexed
            near.size > 1 -> return null
        }
        if (names.isNotEmpty() || episodePattern != null) return null
        if (resolve.fileIdx != null) return indexed
        val largest = playable.maxByOrNull(size)
        // A stated size smaller than the largest file is one file of the release. Taking the
        // largest would download a different file, which is how an 8.5 GB listing became 31 GB.
        if (largest != null && size(largest) > expected) return null
        return largest
    }

    if (names.isNotEmpty() || episodePattern != null) return null

    if (resolve.fileIdx != null) return indexed

    return playable.maxByOrNull(size)
}

private fun String.normalizedPath(): String = trim().replace('\\', '/').removePrefix("/")

private fun <T> List<T>.matchingFiles(name: String, path: (T) -> String): List<T> {
    for (ignoreCase in listOf(false, true)) {
        val matches = filter {
            val filePath = path(it).normalizedPath()
            filePath.equals(name, ignoreCase = ignoreCase) ||
                (name.contains('/') && filePath.endsWith("/$name", ignoreCase = ignoreCase))
        }
        if (matches.isNotEmpty()) return matches
    }
    val basename = name.substringAfterLast('/')
    for (ignoreCase in listOf(false, true)) {
        val matches = filter {
            path(it).normalizedPath().substringAfterLast('/').equals(basename, ignoreCase = ignoreCase)
        }
        if (matches.isNotEmpty()) return matches
    }

    val ampersandEquivalentName = name.normalizeAmpersandConjunction()
    for (ignoreCase in listOf(false, true)) {
        val matches = filter {
            val filePath = path(it).normalizedPath().normalizeAmpersandConjunction()
            filePath.equals(ampersandEquivalentName, ignoreCase = ignoreCase) ||
                (ampersandEquivalentName.contains('/') &&
                    filePath.endsWith("/$ampersandEquivalentName", ignoreCase = ignoreCase))
        }
        if (matches.isNotEmpty()) return matches
    }
    val ampersandEquivalentBasename = ampersandEquivalentName.substringAfterLast('/')
    for (ignoreCase in listOf(false, true)) {
        val matches = filter {
            path(it)
                .normalizedPath()
                .substringAfterLast('/')
                .normalizeAmpersandConjunction()
                .equals(ampersandEquivalentBasename, ignoreCase = ignoreCase)
        }
        if (matches.isNotEmpty()) return matches
    }
    return emptyList()
}

private fun String.normalizeAmpersandConjunction(): String = replace(" & ", " and ")

private fun buildEpisodePattern(season: Int?, episode: Int?): Regex? {
    if (season == null || episode == null) return null
    return Regex(
        "(?<![a-z0-9])(?:s0*${season}e0*${episode}|0*${season}x0*${episode})(?![0-9])",
        RegexOption.IGNORE_CASE,
    )
}

private fun String.hasVideoExtension(): Boolean = videoExtensions.any { endsWith(it, ignoreCase = true) }

/** The file name the listing chose: a structured name, or the one video name in its text. */
internal fun StreamItem.chosenDebridFilename(): String? =
    behaviorHints.filename?.takeIf { it.isNotBlank() }
        ?: clientResolve?.filename?.takeIf { it.isNotBlank() }
        ?: clientResolve?.stream?.raw?.filename?.takeIf { it.isNotBlank() }
        ?: videoFileNameFromListing(name, title, description, clientResolve?.title)

/** The file index the listing chose, including one carried only in a torrent address. */
internal fun StreamItem.chosenDebridFileIndex(): Int? = p2pFileIdx ?: clientResolve?.fileIdx

/**
 * The size the listing states for the chosen file. A pack's size is not one file's. A structured
 * size is used when the text states none: the selector keeps an indexed file when nothing is that
 * size, and does not take a larger file in its place.
 */
internal fun StreamItem.chosenDebridFileBytes(): Long? {
    val raw = clientResolve?.stream?.raw?.size?.takeIf { it > 0L }
    if (raw != null) return raw
    val text = claimedSizeFromSourceText(
        listOfNotNull(name, title, behaviorHints.filename, clientResolve?.filename).distinct().joinToString("\n"),
        listOfNotNull(description, clientResolve?.title).joinToString("\n"),
    )
    if (text != null) return text
    return behaviorHints.videoSize?.takeIf { it > 0L }
        ?: debridCacheStatus?.cachedSize?.takeIf { it > 0L }
}

/** Fills a file name or index the resolve record itself does not carry, from the listing around it. */
internal fun StreamClientResolve.withListingFile(stream: StreamItem): StreamClientResolve = copy(
    filename = filename?.takeIf { it.isNotBlank() } ?: stream.chosenDebridFilename(),
    fileIdx = fileIdx ?: stream.chosenDebridFileIndex(),
)

/** One video file name written in the listing, or null when the text names none or more than one. */
internal fun videoFileNameFromListing(vararg texts: String?): String? {
    val names = texts.asSequence()
        .filterNotNull()
        .flatMap { it.lineSequence() }
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map { line -> line.takeIf { it.hasVideoExtension() } ?: line.substringAfterLast(' ').takeIf { it.hasVideoExtension() } }
        .filterNotNull()
        .distinct()
        .toList()
    return names.singleOrNull()
}

/**
 * Keeps the listed file when the resolved one is clearly a different file. A resolved file within
 * tolerance of the listing replaces it: that is the file that was asked for.
 */
internal fun StreamBehaviorHints.keepingChosenFile(resolvedFilename: String?, resolvedSize: Long?): StreamBehaviorHints {
    val resolvedBytes = resolvedSize?.takeIf { it > 0L }
    val listedBytes = videoSize?.takeIf { it > 0L }
    val disagrees = listedBytes != null && resolvedBytes != null && !sizeFitsClaim(resolvedBytes, listedBytes)
    val resolvedName = resolvedFilename?.takeIf { it.isNotBlank() }
    val listedName = filename?.takeIf { it.isNotBlank() }
    return copy(
        filename = if (disagrees) listedName ?: resolvedName else resolvedName ?: listedName,
        videoSize = if (disagrees) listedBytes else resolvedBytes ?: videoSize,
    )
}

private val videoExtensions = setOf(
    ".mp4",
    ".mkv",
    ".webm",
    ".avi",
    ".mov",
    ".m4v",
    ".ts",
    ".m2ts",
    ".wmv",
    ".flv",
)

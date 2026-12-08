package com.nuvio.app.features.updater

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Return a canonical fixture path, resolving its parents but preserving a final symbolic link. */
internal fun checkedUpdaterTestPath(path: Path, root: Path, directChild: Boolean = false): Path {
    require(path.toString().isNotEmpty() && path.fileName?.toString() !in listOf(null, "", ".", ".."))
    val realRoot = root.toRealPath()
    val normalized = path.toAbsolutePath().normalize()
    val item = normalized.parent.toRealPath().resolve(normalized.fileName).toRealPath(NOFOLLOW_LINKS)
    require(item != realRoot && if (directChild) item.parent == realRoot else item.parent.startsWith(realRoot))
    return item
}

/** Moves and copies may create a new final entry; every existing parent must remain in the fixture. */
internal fun checkedUpdaterTestDestination(path: Path, root: Path): Path {
    require(path.toString().isNotEmpty() && path.fileName?.toString() !in listOf(null, "", ".", ".."))
    val realRoot = root.toRealPath()
    val normalized = path.toAbsolutePath().normalize()
    val parent = normalized.parent.toRealPath()
    require(parent.startsWith(realRoot))
    val item = parent.resolve(normalized.fileName)
    require(item != realRoot && !Files.isSymbolicLink(item))
    return item
}

internal fun cleanUpdaterTestFixture(path: Path, root: Path) {
    val item = runCatching { checkedUpdaterTestPath(path, root) }.getOrNull() ?: return
    MacOsUpdateInstaller.deletePathWithoutFollowingSymlinks(item)
}

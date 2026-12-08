package com.nuvio.app.features.updater

import com.nuvio.app.core.build.AppVersionPolicy

/** A display version; the package encodes patch * 100 + the fork release in its third part. */
data class NuvioRoidVersion(val major: Int, val minor: Int, val patch: Int, val build: Int) : Comparable<NuvioRoidVersion> {
    // The first packages lifted upstream major 0 to 1 for macOS packaging.
    private val comparableMajor: Int get() = if (major == 0 && minor == 1 && patch >= 36) 1 else major

    override fun compareTo(other: NuvioRoidVersion): Int =
        compareValuesBy(this, other, { it.comparableMajor }, { it.minor }, { it.patch }, { it.build })

    fun format(): String = "$major.$minor.$patch.$build"

    companion object {
        const val TAG_PREFIX = "nuvioroid-"
        private val pattern = Regex("""^(\d+)\.(\d+)\.(\d+)(?:\.(\d+))?(?:-alpha)?$""")

        fun fromForkIdentity(
            upstreamVersion: String = AppVersionPolicy.displayVersionName,
            build: Int = AppVersionPolicy.displayVersionCode,
        ): NuvioRoidVersion = requireNotNull(parse(upstreamVersion, build))

        fun parse(raw: String?, explicitBuild: Int? = null): NuvioRoidVersion? {
            val text = raw?.trim()?.removePrefix(TAG_PREFIX)?.removePrefix("v")?.removePrefix("V") ?: return null
            val match = pattern.matchEntire(text) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val third = match.groupValues[3].toIntOrNull() ?: return null
            val fourth = match.groupValues[4]
            val patch: Int
            val release: Int
            when {
                fourth.isNotEmpty() -> {
                    patch = third
                    release = fourth.toIntOrNull()?.takeIf { it in 1..99 } ?: return null
                }
                third >= 100 -> {
                    patch = third / 100
                    release = (third % 100).takeIf { it in 1..99 } ?: return null
                }
                else -> {
                    patch = third
                    release = when {
                        explicitBuild == null -> 0
                        explicitBuild in 1..99 -> explicitBuild
                        explicitBuild / 100 == patch -> explicitBuild % 100
                        else -> return null
                    }
                }
            }
            return NuvioRoidVersion(major, minor, patch, release)
        }

        fun isRemoteNewer(remoteVersion: String?, remoteBuild: Int? = null, localVersion: NuvioRoidVersion = fromForkIdentity()): Boolean =
            parse(remoteVersion, remoteBuild)?.let { it > localVersion } == true
    }
}

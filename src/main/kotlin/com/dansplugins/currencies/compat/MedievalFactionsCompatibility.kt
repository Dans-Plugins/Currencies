package com.dansplugins.currencies.compat

/**
 * Which Medieval Factions versions Currencies runs on, judged from the version in its `plugin.yml`.
 *
 * Currencies is compiled against Medieval Factions 5.5.0, and every reference it makes into
 * Medieval Factions (and into the libraries Medieval Factions shades) has been linked against the
 * release jars from 5.5.0 to [NEWEST_TESTED] by `scripts/check_mf_linkage.py`, which the build runs.
 * Older releases lack API Currencies uses; 4.x and earlier are a different plugin altogether. A
 * newer release has not been checked, so it is allowed with a warning.
 */
object MedievalFactionsCompatibility {

    val OLDEST_SUPPORTED = Version(5, 5, 0)
    val NEWEST_TESTED = Version(11, 2, 0)

    sealed interface Verdict {
        /** A version from [OLDEST_SUPPORTED] to the newest tested minor release. */
        object Supported : Verdict
        /** Probably fine, but not checked; [reason] is for the log. */
        data class Untested(val reason: String) : Verdict
        /** Currencies cannot run on this version; [reason] is for the log. */
        data class Unsupported(val reason: String) : Verdict
    }

    data class Version(val major: Int, val minor: Int, val patch: Int) : Comparable<Version> {
        override fun compareTo(other: Version) = compareValuesBy(this, other, Version::major, Version::minor, Version::patch)
        override fun toString() = "$major.$minor.$patch"
    }

    private val VERSION = Regex("""^\s*v?(\d+)(?:\.(\d+))?(?:\.(\d+))?""")

    /** The leading `major.minor.patch` of [text] (`11.2.0-SNAPSHOT` is 11.2.0), or null if it has none. */
    fun parse(text: String?): Version? {
        val match = VERSION.find(text ?: return null) ?: return null
        val (major, minor, patch) = match.destructured
        return Version(
            major.toIntOrNull() ?: return null,
            minor.toIntOrNull() ?: 0,
            patch.toIntOrNull() ?: 0
        )
    }

    fun check(versionText: String?): Verdict {
        val version = parse(versionText)
            ?: return Verdict.Untested("its version \"$versionText\" could not be read, so it could not be checked")
        return when {
            version < OLDEST_SUPPORTED -> Verdict.Unsupported(
                "Medieval Factions $version is older than $OLDEST_SUPPORTED, the oldest version Currencies supports. " +
                    "Update Medieval Factions."
            )
            version.major > NEWEST_TESTED.major || (version.major == NEWEST_TESTED.major && version.minor > NEWEST_TESTED.minor) ->
                Verdict.Untested(
                    "Medieval Factions $version is newer than $NEWEST_TESTED, the newest version Currencies has been checked against. " +
                        "If a Currencies command fails with a NoSuchMethodError or NoClassDefFoundError, look for a Currencies update."
                )
            else -> Verdict.Supported
        }
    }
}

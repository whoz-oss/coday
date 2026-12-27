package io.whozoss.agentos.git.core

/** The `major.minor` of a Git binary, enough to tell whether it has a feature. */
data class GitVersion(
    val major: Int,
    val minor: Int,
) : Comparable<GitVersion> {
    override fun compareTo(other: GitVersion): Int = compareValuesBy(this, other, GitVersion::major, GitVersion::minor)

    override fun toString(): String = "$major.$minor"

    companion object {
        private val VERSION = Regex("""(\d+)\.(\d+)""")

        /** The version `git --version` prints (`git version 2.39.2 (Apple Git-143)` is 2.39), or null when it is unreadable. */
        fun parse(output: String): GitVersion? =
            VERSION.find(output)?.destructured?.let { (major, minor) ->
                val parsedMajor = major.toIntOrNull()
                val parsedMinor = minor.toIntOrNull()
                if (parsedMajor == null || parsedMinor == null) null else GitVersion(parsedMajor, parsedMinor)
            }
    }
}

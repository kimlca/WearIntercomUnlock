package io.github.kimlca.intercomunlock.update

/**
 * Minimal semantic-version comparison for release tags such as `v0.2.10`.
 * Only the numeric core is compared; suffixes like `-beta` are ignored.
 * Taken from GalaxyTimerSync (common/AppVersion.kt).
 */
object AppVersion {
    /** Returns the numeric parts of a version or tag, or null if it is not numeric. */
    fun parse(raw: String): List<Int>? {
        val core = raw.trim()
            .removePrefix("v").removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
        if (core.isEmpty()) return null
        val parts = core.split('.')
        if (parts.any { it.isEmpty() || it.any { c -> !c.isDigit() } }) return null
        return parts.map { it.toIntOrNull() ?: return null }
    }

    /** Compares two versions numerically (`0.2.10` > `0.2.9`). Null if either cannot be parsed. */
    fun compare(first: String, second: String): Int? {
        val a = parse(first) ?: return null
        val b = parse(second) ?: return null
        for (index in 0 until maxOf(a.size, b.size)) {
            val diff = a.getOrElse(index) { 0 }.compareTo(b.getOrElse(index) { 0 })
            if (diff != 0) return diff
        }
        return 0
    }

    /** True/false if [candidate] is newer than [installed]; null if unknown. */
    fun isNewer(candidate: String, installed: String): Boolean? =
        compare(candidate, installed)?.let { it > 0 }
}

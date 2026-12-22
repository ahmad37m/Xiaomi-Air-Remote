package com.xiaomi.airremote

/** A well-known TV app that is offered as a default favorite. */
data class KnownTvApp(
    val packageName: String,
    val label: String,
    val aliases: List<String> = emptyList()
) {
    val candidatePackages: List<String> get() = listOf(packageName) + aliases
}

object KnownTvApps {
    // Android TV packages: STC TV is com.intigral.jawwytv on Android TV
    // (net.gadm.tv is the phone build); Shahid TV is net.mbc.shahidTV
    // (net.mbc.shahid is the phone build).
    val defaults: List<KnownTvApp> = listOf(
        KnownTvApp("com.intigral.jawwytv", "STC TV", listOf("net.gadm.tv")),
        KnownTvApp("com.netflix.ninja", "Netflix"),
        KnownTvApp("net.mbc.shahidTV", "MBC Shahid", listOf("net.mbc.shahid")),
        KnownTvApp("com.google.android.youtube.tv", "YouTube")
    )

    fun byPackage(packageName: String): KnownTvApp? =
        defaults.firstOrNull { packageName in it.candidatePackages }

    fun labelFor(packageName: String): String? = byPackage(packageName)?.label

    fun candidatesFor(packageName: String): List<String> =
        byPackage(packageName)?.candidatePackages ?: listOf(packageName)
}

/** Pure favorites-list logic (unit-testable, no Android dependencies). */
object FavoritesLogic {

    private val packagePattern =
        Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    /**
     * Parse the persisted favorites safely. A corrupt element is
     * dropped, never fatal: a bad saved value once crashed the app
     * on every reopen. Accepts both the newline separator and the
     * literal backslash-n an older build wrote by mistake, so a
     * list saved by that build is recovered instead of lost.
     * Returns null only when raw data exists but nothing in it is
     * usable, so the caller can restore the defaults.
     */
    fun parseSaved(raw: String?): List<String>? {
        if (raw.isNullOrBlank()) return emptyList()
        val parsed = raw.split(Regex("\\r?\\n|\\\\n|,|;"))
            .map { it.trim() }
            .filter { it.matches(packagePattern) }
            .distinct()
            .take(50)
        return parsed.ifEmpty { null }
    }

    /** Move [packageName] to [targetIndex]; no-op on any bad index. */
    fun moveTo(
        current: List<String>,
        packageName: String,
        targetIndex: Int
    ): List<String> {
        val from = current.indexOf(packageName)
        if (from < 0 || current.isEmpty()) return current
        val target = targetIndex.coerceIn(0, current.lastIndex)
        if (target == from) return current
        val result = current.toMutableList()
        result.removeAt(from)
        result.add(target, packageName)
        return result
    }

    /**
     * Seeds the default favorites once, ahead of any saved order, without
     * duplicating packages that are already saved (including aliases).
     * After seeding, deletions are respected and defaults are not re-added.
     */
    fun seedDefaults(saved: List<String>, alreadySeeded: Boolean): List<String> {
        val cleaned = saved.distinct()
        if (alreadySeeded) return cleaned
        val present = cleaned.flatMap { KnownTvApps.candidatesFor(it) }.toSet()
        val missing = KnownTvApps.defaults
            .filter { app -> app.candidatePackages.none { it in present } }
            .map { it.packageName }
        return missing + cleaned
    }

    /** Returns the new list, or null when the package is already a favorite. */
    fun add(current: List<String>, packageName: String): List<String>? {
        val candidates = KnownTvApps.candidatesFor(packageName).toSet()
        if (current.any { it in candidates }) return null
        return current + packageName
    }

    fun remove(current: List<String>, packageName: String): List<String> =
        current.filterNot { it == packageName }

    fun move(current: List<String>, index: Int, delta: Int): List<String> {
        val target = index + delta
        if (index !in current.indices || target !in current.indices) return current
        val result = current.toMutableList()
        val item = result.removeAt(index)
        result.add(target, item)
        return result
    }
}

/** Pure launch-command construction and foreground detection. */
object TvLaunchCommands {

    private val packageRegex = Regex("[A-Za-z0-9_.]+")
    private val componentRegex = Regex("[A-Za-z0-9_.$]+")

    /**
     * Ordered launch attempts for one package: saved component first
     * (Leanback component when it was discovered that way), then the
     * Leanback launcher intent via monkey, then plain monkey.
     * A resolve-activity step is handled by the caller before these.
     */
    fun attempts(packageName: String, component: String?): List<String> {
        require(packageName.matches(packageRegex)) { "معرّف التطبيق غير صالح" }
        val commands = mutableListOf<String>()
        val safeComponent = component?.takeIf { it.matches(componentRegex) }
        if (safeComponent != null) {
            commands += "am start -n " +
                AdbCommands.shellQuote("$packageName/$safeComponent")
        }
        commands += "monkey -p $packageName " +
            "-c android.intent.category.LEANBACK_LAUNCHER 1"
        commands += "monkey -p $packageName 1"
        return commands.distinct()
    }

    fun resolveLeanbackCommand(packageName: String): String {
        require(packageName.matches(packageRegex)) { "معرّف التطبيق غير صالح" }
        return "cmd package resolve-activity --brief " +
            "-a android.intent.action.MAIN " +
            "-c android.intent.category.LEANBACK_LAUNCHER $packageName"
    }

    /** Parses `pkg/activity` from resolve-activity --brief output. */
    fun parseResolvedComponent(output: String, packageName: String): String? {
        val regex = Regex(
            "^" + Regex.escape(packageName) + "/([A-Za-z0-9_.$]+)$"
        )
        return output.lineSequence()
            .map { it.trim() }
            .firstNotNullOfOrNull { line ->
                regex.matchEntire(line)?.groupValues?.get(1)
            }
    }

    /**
     * True when dumpsys window/activity output shows [packageName] as the
     * focused/top-resumed app.
     */
    fun isPackageForeground(dumpsysOutput: String, packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val markers = listOf(
            "mCurrentFocus", "mFocusedApp", "topResumedActivity",
            "ResumedActivity", "mResumedActivity"
        )
        return dumpsysOutput.lineSequence().any { line ->
            markers.any { line.contains(it) } && line.contains(packageName)
        }
    }
}

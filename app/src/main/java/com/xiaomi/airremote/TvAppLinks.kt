package com.xiaomi.airremote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Direct app-launch links as the fallback when the companion is
 * absent: the Wi-Fi remote protocol can ask the TV to open a
 * link (RemoteAppLinkLaunchRequest), and the TV resolves it to
 * the installed app. Favorites keep their one-tap companion
 * launch whenever the companion is reachable; this path only
 * runs when it is not, so working behavior never changes.
 */
object TvAppLinks {

    /** Well-known launch links; anything else uses market launch. */
    private val knownLinks = mapOf(
        "com.netflix.ninja" to "https://www.netflix.com",
        "com.google.android.youtube.tv" to "https://www.youtube.com",
        "net.mbc.shahidTV" to "https://shahid.mbc.net",
        "net.mbc.shahid" to "https://shahid.mbc.net",
        "com.intigral.jawwytv" to "https://www.stctv.com",
        "net.gadm.tv" to "https://www.stctv.com"
    )

    private val packagePattern =
        Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    /**
     * Launch link for [packageName], or null for a value that is
     * not a package name (never send arbitrary text to the TV).
     */
    fun linkFor(packageName: String): String? {
        val pkg = packageName.trim()
        if (!pkg.matches(packagePattern)) return null
        return knownLinks[pkg] ?: "market://launch?id=$pkg"
    }

    /** Apps offered in the launch list: defaults plus favorites. */
    fun launchList(favorites: List<String>): List<Pair<String, String>> {
        val seen = linkedMapOf<String, String>()
        for (app in KnownTvApps.defaults) {
            seen[app.packageName] = app.label
        }
        for (pkg in favorites) {
            if (pkg !in seen && linkFor(pkg) != null) {
                seen[pkg] = KnownTvApps.labelFor(pkg) ?: pkg
            }
        }
        return seen.entries.map { it.key to it.value }
    }
}

/**
 * Launch [packageName] by direct link over the paired Wi-Fi
 * remote. Returns false when that pairing is absent, so the
 * caller can show its usual one notice instead.
 */
internal fun MainActivity.launchTvAppByLink(
    packageName: String,
    label: String
): Boolean {
    val link = TvAppLinks.linkFor(packageName) ?: return false
    if (!atvRemote.isPaired) return false
    show("جارٍ فتح $label على الشاشة...")
    activityScope.launch {
        val ok = withContext(Dispatchers.IO) {
            runCatching { atvRemote.launchAppLink(link) }.isSuccess
        }
        if (ok) {
            show("تم إرسال فتح $label إلى الشاشة")
        } else {
            ErrorLog.record(
                "فتح التطبيقات",
                "تعذر فتح $label برابط مباشر عبر الوايفاي"
            )
            show("تعذر فتح $label؛ تأكد من اتصال الوايفاي بالشاشة")
        }
    }
    return true
}

/**
 * App list with direct launch links: works through the
 * companion when present, otherwise through the Wi-Fi remote
 * pairing alone, with no companion installed.
 */
internal fun MainActivity.showTvAppsLaunchDialog() {
    val apps = TvAppLinks.launchList(shortcutPackages.toList())
    val labels = apps.map { it.second }.toTypedArray()
    themedBuilder()
        .setTitle("فتح تطبيقات الشاشة")
        .setItems(labels) { _, which ->
            val (pkg, label) = apps[which]
            // Companion first, exactly like a favorite tap; the
            // direct link is only the no-companion fallback.
            if (companionTarget() != null) {
                launchTvApp(pkg)
            } else if (!launchTvAppByLink(pkg, label)) {
                needWifi()
            }
        }
        .setNegativeButton("إغلاق", null)
        .show()
}

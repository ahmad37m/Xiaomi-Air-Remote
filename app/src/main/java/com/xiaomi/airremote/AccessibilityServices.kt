package com.xiaomi.airremote

/**
 * Merging for the TV's `enabled_accessibility_services` secure
 * setting: a colon-separated list of flattened component names.
 *
 * Writing only our own component into that setting REPLACES the whole
 * list and silently switches off every other app's accessibility
 * service (on the user's box: the MONET launcher service and TVSERVICE).
 * The same loss happens when the service is toggled from the TV
 * settings screen on firmware that rewrites the list with a single
 * entry. Every write must therefore start from the current list and
 * only ADD the companion, preserving all existing services in order.
 */
object AccessibilityServices {

    const val COMPANION_COMPONENT =
        "com.xiaomi.airremote.companion/" +
            "com.xiaomi.airremote.companion.TypingAccessibilityService"

    /** Parses the raw setting value; "null"/blank means none enabled. */
    fun parse(raw: String?): List<String> {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value == "null") return emptyList()
        return value.split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    /**
     * The full list to write back: every currently enabled service,
     * in its existing order, with [component] appended only if it is
     * not already present (compared by package + class, so the short
     * `pkg/.Service` form counts as present too).
     */
    fun mergedWith(raw: String?, component: String): String {
        val existing = parse(raw)
        val present = existing.any { sameComponent(it, component) }
        return (if (present) existing else existing + component)
            .joinToString(":")
    }

    /** True when [packageName] has a service in the raw list. */
    fun isPackageEnabled(raw: String?, packageName: String): Boolean =
        parse(raw).any { it.substringBefore('/') == packageName }

    private fun sameComponent(a: String, b: String): Boolean =
        normalize(a) == normalize(b)

    private fun normalize(component: String): String {
        val pkg = component.substringBefore('/')
        val cls = component.substringAfter('/', "")
        val fullClass = when {
            cls.startsWith(".") -> pkg + cls
            cls.isEmpty() -> pkg
            else -> cls
        }
        return "$pkg/$fullClass"
    }
}

package com.xiaomi.airremote

/**
 * Pure diff for live typing: every keystroke on the phone is mirrored to
 * the TV field immediately. Given the previous and current phone text,
 * returns how many characters to delete on the TV (backspaces) and the
 * text to insert, based on the common prefix/suffix. This handles single
 * key presses, fast typing, paste, autocorrect replacements and deletions
 * uniformly, and applying the ops in order reproduces the phone text.
 */
object LiveTextDiff {

    data class Ops(val backspaces: Int, val insert: String) {
        val isEmpty: Boolean get() = backspaces == 0 && insert.isEmpty()
    }

    fun diff(old: String, new: String): Ops {
        if (old == new) return Ops(0, "")
        var prefix = 0
        val maxPrefix = minOf(old.length, new.length)
        while (prefix < maxPrefix && old[prefix] == new[prefix]) prefix++
        var suffix = 0
        while (suffix < old.length - prefix &&
            suffix < new.length - prefix &&
            old[old.length - 1 - suffix] == new[new.length - 1 - suffix]
        ) {
            suffix++
        }
        val backspaces = old.length - prefix - suffix
        val insert = new.substring(prefix, new.length - suffix)
        return Ops(backspaces, insert)
    }
}

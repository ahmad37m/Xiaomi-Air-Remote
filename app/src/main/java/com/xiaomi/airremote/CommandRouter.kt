package com.xiaomi.airremote

/**
 * Single owner per function: which channel carries a command first,
 * and which channel may take over if the first one fails.
 *
 * Ownership:
 * - [Channel.HID]: remote buttons, air mouse and touchpad motion.
 *   These never travel as companion commands; the companion command
 *   names below (key, cursor_move, ...) are the fallback form used
 *   only when HID is down, so they are owned by BLE instead.
 * - [Channel.BLE]: live Arabic typing, one-tap favorites, real TV
 *   volume, tap-under-cursor and real scrolling, small files, media
 *   casting, TV system state, maintenance, pairing housekeeping and
 *   assistant/mic voice.
 * - [Channel.WIFI]: screen sharing, TV mirror, camera, large files
 *   and screenshots. Their payloads are too large for BLE, so they
 *   have no fallback channel at all.
 *
 * Fallback rule (no double execution): the fallback channel may only
 * take over when the primary channel was not ready, when transport
 * provably failed before the command could run, or when no ACK came
 * back *and* the retry reuses the exact same command id (seq), which
 * the companion deduplicates. A definitive companion answer -- success
 * or error -- is final and never re-sent on another channel.
 *
 * Pure logic only: no Android types, so it is unit-testable as-is.
 */
object CommandRouter {

    enum class Channel { HID, BLE, WIFI }

    /** How one attempt on one channel ended. */
    enum class Outcome {
        /** Companion confirmed execution (ACK for this command id). */
        ACK,

        /** Companion answered with an error: it ran and refused. */
        DEFINITIVE_ERROR,

        /** Channel was not connected; nothing was sent. */
        NOT_READY,

        /** Transport failed before the command could be executed. */
        FAILED_BEFORE_SEND,

        /**
         * Sent (or maybe sent) but no ACK arrived. The command may
         * already have run, so a retry is only safe with the same
         * command id, which the companion deduplicates.
         */
        NO_ACK
    }

    data class Route(val primary: Channel, val fallback: Channel?)

    /** Files up to this size ride BLE; larger files go over Wi-Fi. */
    const val SMALL_FILE_MAX_BYTES: Long = 256L * 1024L

    private val bleRoute = Route(Channel.BLE, Channel.WIFI)
    private val wifiOnlyRoute = Route(Channel.WIFI, null)
    private val hidRoute = Route(Channel.HID, Channel.BLE)

    /** HID-owned functions: buttons, air mouse, touchpad. */
    private val hidCommands = setOf(
        "hid_key", "button", "consumer_key",
        "air_mouse", "touchpad", "mouse_move", "hid_scroll"
    )

    /** BLE-owned companion commands, Wi-Fi as the only fallback. */
    private val bleCommands = setOf(
        // Live Arabic/Unicode typing and its backspace companion form.
        "type", "key",
        // One-tap favorites.
        "launch",
        // Real TV volume (read and set, one degree per press).
        "volume_get", "volume_set", "volume_up", "volume_down", "mute",
        // Tap under the cursor and real finger-following scrolling.
        "cursor_tap", "tap", "click_focused",
        "cursor_center", "cursor_set", "cursor_move", "cursor_scroll",
        "cursor_hide", "swipe", "swipe_at",
        // Small files and their existence check.
        "upload_small", "file_exists",
        // Media casting control (the media itself streams locally).
        "cast_media", "cast_stop",
        // TV system state and maintenance.
        "ping", "foreground", "maintenance", "trim_caches",
        "apps_list", "bg_apps", "kill_app", "trim_cache",
        "kill_background",
        // Pairing housekeeping.
        "pairing_code", "unpair",
        // Assistant / microphone voice (see [voiceChannel]).
        "assistant_voice", "mic_voice"
    )

    /** Wi-Fi-only functions: large payloads, never over BLE. */
    private val wifiCommands = setOf(
        "screenshot", "frame", "frame_stop",
        "share_screen", "tv_mirror", "camera",
        "file_list", "upload_large", "file_upload", "file_download"
    )

    /**
     * The route for one command/function name. Unknown names stay on
     * Wi-Fi with no fallback: guessing BLE for an unknown payload
     * could push something large over the small channel.
     */
    fun route(cmd: String): Route = when (cmd.trim().lowercase()) {
        in hidCommands -> hidRoute
        in bleCommands -> bleRoute
        in wifiCommands -> wifiOnlyRoute
        else -> wifiOnlyRoute
    }

    /** File transfer route by size: small over BLE, large over Wi-Fi. */
    fun fileRoute(sizeBytes: Long): Route =
        if (sizeBytes in 1..SMALL_FILE_MAX_BYTES) bleRoute
        else wifiOnlyRoute

    /**
     * Assistant/mic voice channel, decided once before any audio is
     * sent: BLE only when it is connected *and* stable, otherwise
     * Wi-Fi. Deciding up front (instead of switching mid-stream) is
     * what prevents the same audio from being played twice.
     */
    fun voiceChannel(bleReady: Boolean, bleStable: Boolean): Channel =
        if (bleReady && bleStable) Channel.BLE else Channel.WIFI

    /**
     * Whether [outcome] allows moving to the fallback channel.
     * [sameCommandId] must be true only when the retry body carries
     * the identical seq the primary attempt used.
     */
    fun canFallback(outcome: Outcome, sameCommandId: Boolean): Boolean =
        when (outcome) {
            Outcome.NOT_READY, Outcome.FAILED_BEFORE_SEND -> true
            Outcome.NO_ACK -> sameCommandId
            Outcome.ACK, Outcome.DEFINITIVE_ERROR -> false
        }

    /**
     * The next channel to try after [attempted] ended with [outcome],
     * or null when the result is final or no fallback exists.
     */
    fun nextChannel(
        route: Route,
        attempted: Channel,
        outcome: Outcome,
        sameCommandId: Boolean
    ): Channel? {
        if (attempted != route.primary) return null
        if (!canFallback(outcome, sameCommandId)) return null
        return route.fallback
    }

    /** Extracts the cmd name from a companion JSON command body. */
    fun commandName(body: String): String =
        Regex("\"cmd\"\\s*:\\s*\"([a-z_]+)\"")
            .find(body)?.groupValues?.get(1).orEmpty()
}

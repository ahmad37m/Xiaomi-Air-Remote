package com.xiaomi.airremote

import com.xiaomi.airremote.CommandRouter.Channel
import com.xiaomi.airremote.CommandRouter.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandRouterTest {

    @Test
    fun `hid owns buttons air mouse and touchpad`() {
        for (cmd in listOf(
            "hid_key", "button", "consumer_key",
            "air_mouse", "touchpad", "mouse_move", "hid_scroll"
        )) {
            val route = CommandRouter.route(cmd)
            assertEquals(cmd, Channel.HID, route.primary)
            assertEquals(cmd, Channel.BLE, route.fallback)
        }
    }

    @Test
    fun `ble owns typing favorites volume tap scroll and state`() {
        for (cmd in listOf(
            "type", "key", "launch",
            "volume_get", "volume_set", "volume_up", "volume_down",
            "mute",
            "cursor_tap", "tap", "click_focused", "cursor_center",
            "cursor_set", "cursor_move", "cursor_scroll", "swipe",
            "swipe_at",
            "upload_small", "file_exists",
            "cast_media", "cast_stop",
            "ping", "foreground", "maintenance", "trim_caches",
            "kill_background",
            "pairing_code", "unpair",
            "assistant_voice", "mic_voice"
        )) {
            val route = CommandRouter.route(cmd)
            assertEquals(cmd, Channel.BLE, route.primary)
            assertEquals(cmd, Channel.WIFI, route.fallback)
        }
    }

    @Test
    fun `wifi owns sharing mirror camera large files and screenshot`() {
        for (cmd in listOf(
            "screenshot", "frame", "frame_stop",
            "share_screen", "tv_mirror", "camera",
            "file_list", "upload_large", "file_upload", "file_download"
        )) {
            val route = CommandRouter.route(cmd)
            assertEquals(cmd, Channel.WIFI, route.primary)
            assertNull(cmd, route.fallback)
        }
    }

    @Test
    fun `unknown command stays on wifi without fallback`() {
        val route = CommandRouter.route("something_new")
        assertEquals(Channel.WIFI, route.primary)
        assertNull(route.fallback)
        assertEquals(Channel.WIFI, CommandRouter.route("").primary)
    }

    @Test
    fun `small files ride ble and large files ride wifi`() {
        assertEquals(
            Channel.BLE,
            CommandRouter.fileRoute(1).primary
        )
        assertEquals(
            Channel.BLE,
            CommandRouter.fileRoute(
                CommandRouter.SMALL_FILE_MAX_BYTES
            ).primary
        )
        val large = CommandRouter.fileRoute(
            CommandRouter.SMALL_FILE_MAX_BYTES + 1
        )
        assertEquals(Channel.WIFI, large.primary)
        assertNull(large.fallback)
        // Unknown/empty size is treated as large, never guessed small.
        assertEquals(Channel.WIFI, CommandRouter.fileRoute(0).primary)
        assertEquals(Channel.WIFI, CommandRouter.fileRoute(-1).primary)
    }

    @Test
    fun `voice uses ble only when ready and stable`() {
        assertEquals(
            Channel.BLE,
            CommandRouter.voiceChannel(bleReady = true, bleStable = true)
        )
        assertEquals(
            Channel.WIFI,
            CommandRouter.voiceChannel(bleReady = true, bleStable = false)
        )
        assertEquals(
            Channel.WIFI,
            CommandRouter.voiceChannel(bleReady = false, bleStable = true)
        )
        assertEquals(
            Channel.WIFI,
            CommandRouter.voiceChannel(bleReady = false, bleStable = false)
        )
    }

    @Test
    fun `fallback only before execution or no ack with same id`() {
        assertTrue(
            CommandRouter.canFallback(Outcome.NOT_READY, false)
        )
        assertTrue(
            CommandRouter.canFallback(Outcome.FAILED_BEFORE_SEND, false)
        )
        assertTrue(CommandRouter.canFallback(Outcome.NO_ACK, true))
        // No ACK and a fresh id could execute the command twice.
        assertFalse(CommandRouter.canFallback(Outcome.NO_ACK, false))
        // A definitive answer is final, success or error alike.
        assertFalse(CommandRouter.canFallback(Outcome.ACK, true))
        assertFalse(
            CommandRouter.canFallback(Outcome.DEFINITIVE_ERROR, true)
        )
    }

    @Test
    fun `next channel follows the route exactly once`() {
        val ble = CommandRouter.route("type")
        assertEquals(
            Channel.WIFI,
            CommandRouter.nextChannel(
                ble, Channel.BLE, Outcome.NO_ACK, sameCommandId = true
            )
        )
        assertNull(
            CommandRouter.nextChannel(
                ble, Channel.BLE, Outcome.NO_ACK, sameCommandId = false
            )
        )
        assertNull(
            CommandRouter.nextChannel(
                ble, Channel.BLE, Outcome.DEFINITIVE_ERROR,
                sameCommandId = true
            )
        )
        // Already on the fallback: no third channel, no ping-pong.
        assertNull(
            CommandRouter.nextChannel(
                ble, Channel.WIFI, Outcome.NO_ACK, sameCommandId = true
            )
        )
        // Wi-Fi-only routes never fall back to BLE.
        val wifi = CommandRouter.route("screenshot")
        assertNull(
            CommandRouter.nextChannel(
                wifi, Channel.WIFI, Outcome.FAILED_BEFORE_SEND,
                sameCommandId = true
            )
        )
    }

    @Test
    fun `command name is read from the json body`() {
        assertEquals(
            "type",
            CommandRouter.commandName(
                "{\"cmd\":\"type\",\"seq\":7,\"text\":\"مرحبا\"}"
            )
        )
        assertEquals(
            "volume_get",
            CommandRouter.commandName("{ \"cmd\" : \"volume_get\" }")
        )
        assertEquals("", CommandRouter.commandName("{}"))
        assertEquals("", CommandRouter.commandName(""))
    }
}

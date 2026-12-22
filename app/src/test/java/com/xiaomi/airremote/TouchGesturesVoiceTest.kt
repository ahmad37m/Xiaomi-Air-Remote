package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchGesturesVoiceTest {

    @Test
    fun twoFingerSwipeUpRaisesVolume() {
        assertEquals(2, TouchGestures.volumeSteps(-200f))
        assertEquals(-1, TouchGestures.volumeSteps(120f))
        assertEquals(0, TouchGestures.volumeSteps(40f))
    }

    @Test
    fun voiceOpensApps() {
        val shahid = VoiceCommandParser.parse("افتح شاهد")
        assertTrue(shahid is VoiceCommand.OpenApp)
        assertEquals(
            "net.mbc.shahidTV",
            (shahid as VoiceCommand.OpenApp).packageName
        )
        val yt = VoiceCommandParser.parse("شغّل يوتيوب")
        assertEquals(
            "com.google.android.youtube.tv",
            (yt as VoiceCommand.OpenApp).packageName
        )
    }

    @Test
    fun voiceControls() {
        assertEquals(
            VoiceCommand.VolumeUp,
            VoiceCommandParser.parse("ارفع الصوت")
        )
        assertEquals(
            VoiceCommand.VolumeDown,
            VoiceCommandParser.parse("اخفض الصوت")
        )
        assertEquals(VoiceCommand.Back, VoiceCommandParser.parse("رجوع"))
        assertEquals(
            VoiceCommand.Home,
            VoiceCommandParser.parse("الرئيسية")
        )
        assertNull(VoiceCommandParser.parse("ما حالة الطقس"))
        assertNull(VoiceCommandParser.parse(""))
    }
}

package com.xiaomi.airremote

/**
 * Local voice commands: speech is recognized on the phone
 * (offline recognizer preferred) and only the parsed command
 * runs; no audio is sent to any cloud service by this feature.
 */
sealed class VoiceCommand {
    data class OpenApp(val packageName: String, val label: String) :
        VoiceCommand()
    object VolumeUp : VoiceCommand()
    object VolumeDown : VoiceCommand()
    object Mute : VoiceCommand()
    object Back : VoiceCommand()
    object Home : VoiceCommand()
    object PlayPause : VoiceCommand()
    object Power : VoiceCommand()
}

object VoiceCommandParser {

    private val apps = listOf(
        Triple(listOf("شاهد", "shahid"), "net.mbc.shahidTV", "MBC Shahid"),
        Triple(listOf("نتفليكس", "netflix"), "com.netflix.ninja", "Netflix"),
        Triple(
            listOf("يوتيوب", "youtube"),
            "com.google.android.youtube.tv", "YouTube"
        ),
        Triple(
            listOf("اس تي سي", "stc", "جوي"),
            "com.intigral.jawwytv", "STC TV"
        )
    )

    private fun normalize(text: String): String = text
        .lowercase()
        .replace('إ', 'ا').replace('أ', 'ا').replace('آ', 'ا')
        .replace('ة', 'ه').replace('ى', 'ي')
        .replace(Regex("[ًٌٍَُِّْ]"), "")
        .trim()

    fun parse(raw: String): VoiceCommand? {
        val text = normalize(raw)
        if (text.isEmpty()) return null
        for ((names, pkg, label) in apps) {
            if (names.any { text.contains(normalize(it)) }) {
                return VoiceCommand.OpenApp(pkg, label)
            }
        }
        return when {
            text.contains("ارفع الصوت") || text.contains("علي الصوت") ||
                text.contains("رفع الصوت") -> VoiceCommand.VolumeUp
            text.contains("اخفض الصوت") || text.contains("وطي الصوت") ||
                text.contains("خفض الصوت") -> VoiceCommand.VolumeDown
            text.contains("كتم") || text.contains("اسكت") ->
                VoiceCommand.Mute
            text.contains("رجوع") || text.contains("ارجع") ->
                VoiceCommand.Back
            text.contains("الرئيسيه") || text.contains("الرئيسية") ||
                text.contains("الهوم") -> VoiceCommand.Home
            text.contains("تشغيل") || text.contains("ايقاف مؤقت") ||
                text.contains("وقف") -> VoiceCommand.PlayPause
            text.contains("اطفي") || text.contains("اطفئ") ||
                text.contains("شغل الشاشه") -> VoiceCommand.Power
            else -> null
        }
    }
}

package com.xiaomi.airremote

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * One-shot local voice command: on-device recognition preferred
 * (offline), Arabic, then the parsed command runs through the
 * same paths as the buttons. Nothing is recorded or stored.
 */
internal fun MainActivity.startLocalVoiceCommand() {
    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
        PackageManager.PERMISSION_GRANTED
    ) {
        requestPermissions(
            arrayOf(Manifest.permission.RECORD_AUDIO), 7201
        )
        return
    }
    if (!SpeechRecognizer.isRecognitionAvailable(this)) {
        show("التعرف الصوتي غير متاح على هذا الجوال")
        return
    }
    val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(
            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
        )
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-SA")
        // Prefer the on-device recognizer so audio stays local.
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
    }
    recognizer.setRecognitionListener(object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            show("قل أمرك: افتح شاهد، ارفع الصوت، رجوع…")
        }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onError(error: Int) {
            recognizer.destroy()
            show(
                "لم يُسمع الأمر بوضوح؛ جرّب قرب الجوال " +
                    "أو ثبّت حزمة العربية دون اتصال"
            )
        }
        override fun onResults(results: Bundle?) {
            recognizer.destroy()
            val texts = results?.getStringArrayList(
                SpeechRecognizer.RESULTS_RECOGNITION
            ).orEmpty()
            val command = texts.firstNotNullOfOrNull {
                VoiceCommandParser.parse(it)
            }
            if (command == null) {
                show("لم أفهم الأمر: ${texts.firstOrNull().orEmpty()}")
            } else {
                executeVoiceCommand(command)
            }
        }
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    })
    runCatching { recognizer.startListening(intent) }
        .onFailure {
            recognizer.destroy()
            show("تعذر بدء التعرف الصوتي المحلي")
        }
}

internal fun MainActivity.executeVoiceCommand(command: VoiceCommand) {
    when (command) {
        is VoiceCommand.OpenApp -> launchTvApp(command.packageName)
        VoiceCommand.VolumeUp -> sendConsumer(0x00E9)
        VoiceCommand.VolumeDown -> sendConsumer(0x00EA)
        VoiceCommand.Mute -> sendConsumer(0x00E2)
        VoiceCommand.Back -> sendConsumer(0x0224)
        VoiceCommand.Home -> sendConsumer(0x0223)
        VoiceCommand.PlayPause -> sendConsumer(0x00CD)
        VoiceCommand.Power -> sendConsumer(0x0030)
    }
}

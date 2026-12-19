package com.santa.core.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.speech.tts.TextToSpeech

/** SANTA's page in the phone's settings, where permissions can be changed. */
fun Context.openAppSettings() =
    openFirst(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))

/** The engine's own download screen, or the text-to-speech settings if it has none. */
fun Context.openVoiceInstaller(enginePackage: String?) = openFirst(
    Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).setPackage(enginePackage),
    textToSpeechSettings,
)

fun Context.openTextToSpeechSettings() = openFirst(textToSpeechSettings)

// Not a public constant, but the action the settings app has declared since Android 4.
private val textToSpeechSettings get() = Intent("com.android.settings.TTS_SETTINGS")

private fun Context.openFirst(vararg intents: Intent) {
    for (intent in intents.toList() + Intent(Settings.ACTION_SETTINGS)) {
        try {
            return startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            continue
        } catch (_: SecurityException) {
            continue // An engine may declare its screen without opening it to other apps.
        }
    }
}

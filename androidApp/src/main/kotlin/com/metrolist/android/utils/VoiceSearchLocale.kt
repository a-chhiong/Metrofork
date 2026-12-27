package com.metrolist.android.utils

import android.content.Intent
import android.icu.util.ULocale
import android.os.Build
import android.speech.RecognizerIntent
import java.util.Locale

internal fun normalizeVoiceSearchLanguageTag(rawTag: String?): String? {
    val cleaned = rawTag?.trim()?.replace('_', '-').orEmpty()
    if (cleaned.isEmpty() || cleaned.equals("SYSTEM", ignoreCase = true)) return null
    val parsed = ULocale.forLanguageTag(cleaned)
    if (parsed.country.isNotBlank()) return cleaned
    val maximized = ULocale.addLikelySubtags(parsed)
    return if (maximized.country.isNotBlank()) "${maximized.language}-${maximized.country}" else cleaned
}

internal fun voiceSearchChipLabel(rawTag: String?): String? {
    val cleaned = rawTag?.trim()?.replace('_', '-').orEmpty()
    if (cleaned.isEmpty() || cleaned.equals("SYSTEM", ignoreCase = true)) return null
    return cleaned.uppercase(Locale.ROOT)
}

internal fun buildVoiceSearchIntent(
    prompt: String,
    primaryLanguage: String?,
    additionalLanguages: List<String> = emptyList(),
): Intent =
    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PROMPT, prompt)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        val normalizedPrimary = normalizeVoiceSearchLanguageTag(primaryLanguage)
        if (normalizedPrimary != null) {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, normalizedPrimary)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val allowedLanguages = ArrayList<String>()
            fun addUnique(tag: String?) {
                if (tag != null && allowedLanguages.none { it.equals(tag, ignoreCase = true) }) {
                    allowedLanguages.add(tag)
                }
            }
            addUnique(normalizedPrimary ?: normalizeVoiceSearchLanguageTag(Locale.getDefault().toLanguageTag()))
            additionalLanguages.forEach { addUnique(normalizeVoiceSearchLanguageTag(it)) }
            if (allowedLanguages.size > 1) {
                putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH, RecognizerIntent.LANGUAGE_SWITCH_BALANCED)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES, allowedLanguages)
                putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES, allowedLanguages)
            }
        }
    }

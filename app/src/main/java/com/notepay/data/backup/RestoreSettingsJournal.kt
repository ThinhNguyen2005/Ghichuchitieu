package com.notepay.data.backup

import com.notepay.domain.model.Category
import com.notepay.data.security.BinarySecretCipher
import java.util.Base64
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Allow-listed, bounded, absolute-value settings only; never retain the full backup. */
internal object RestoreSettingsJournal {
    private const val MAX_BYTES = 512 * 1024
    private val strings = setOf(
        "themeColor", "themeMode", "currencyCode", "currencySymbolPosition", "currencyThousandSeparator",
        "appLanguage", "homeBackgroundPreset", "cloudModelName",
    )
    private val booleans = setOf(
        "liquidGlassEnabled", "hapticFeedbackEnabled", "dailyReminderEnabled", "budgetAlertsEnabled",
        "weeklyDigestEnabled", "homeBackgroundBlurEnabled", "homeSmartTipsDismissed", "homeBalanceHidden",
        "cloudAiEnabled", "smartReceiptAiEnabled", "autoCaptureEnabled",
    )
    private val integers = setOf("reminderHour", "reminderMinute", "monthlyBudgetCents")
    private val integerMaps = setOf("categoryHabits", "advisorFeedbacks")

    fun encode(categories: List<Category>, preferences: JSONObject?): String {
        val payload = JSONObject().put("customCategories", JSONArray().apply {
            for (category in categories) put(JSONObject().apply {
                put("id", category.id)
                put("displayName", category.displayName)
                put("colorArgb", category.colorArgb)
                put("iconId", category.iconId)
                put("isIncome", category.isIncome)
            })
        })
        preferences?.let { payload.put("preferences", sanitize(it)) }
        return payload.toString().also { require(it.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) }
    }

    private const val PREFIX = "restore:v1:"
    private const val MAX_PACKET_BYTES = MAX_BYTES + 28 // GCM IV (12) + tag (16)

    // Only ciphertext reaches Room or its WAL. Bind to the exact ledger incarnation
    // and operation so another restore's valid journal cannot be substituted.
    fun seal(payload: String, epoch: String, restoreId: String, cipher: BinarySecretCipher): String {
        val bytes = payload.toByteArray(Charsets.UTF_8)
        try {
            require(bytes.size <= MAX_BYTES)
            val packet = cipher.seal(bytes, aad(epoch, restoreId))
            try {
                require(packet.size <= MAX_PACKET_BYTES)
                return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(packet)
            } finally {
                packet.fill(0)
            }
        } finally {
            bytes.fill(0)
        }
    }

    fun open(value: String, epoch: String, restoreId: String, cipher: BinarySecretCipher): JSONObject {
        try {
            require(value.startsWith(PREFIX) && value.length <= PREFIX.length + (MAX_PACKET_BYTES + 2) / 3 * 4)
            val packet = Base64.getUrlDecoder().decode(value.removePrefix(PREFIX))
            try {
                require(packet.size <= MAX_PACKET_BYTES)
                val bytes = checkNotNull(cipher.open(packet, aad(epoch, restoreId)))
                try {
                    require(bytes.size <= MAX_BYTES)
                    return JSONObject(BackupFileBytes.parseText(bytes))
                } finally {
                    bytes.fill(0)
                }
            } finally {
                packet.fill(0)
            }
        } catch (_: Exception) {
            // No plaintext fallback, no replacement key, no payload or identifier in errors.
            throw RestoreJournalUnreadableException()
        }
    }

    private fun aad(epoch: String, restoreId: String): ByteArray =
        ("NotePay/restore-journal/v1:" + UUID.fromString(epoch).toString() + ":" +
            UUID.fromString(restoreId).toString()).toByteArray(Charsets.UTF_8)

    private fun sanitize(input: JSONObject): JSONObject = JSONObject().apply {
        strings.forEach { key ->
            if (input.has(key) && !input.isNull(key)) {
                val value = input.get(key)
                require(value is String && value.isNotBlank())
                require(when (key) {
                    "themeMode" -> value in setOf("system", "light", "dark")
                    "currencySymbolPosition" -> value in setOf("before", "after")
                    "currencyThousandSeparator" -> value in setOf("dot", "comma")
                    "currencyCode" -> Regex("^[A-Z]{3}$").matches(value)
                    "appLanguage" -> value in setOf("system", "vi", "en")
                    else -> true
                })
                put(key, value)
            }
        }
        booleans.forEach { key ->
            if (input.has(key) && !input.isNull(key)) {
                val value = input.get(key)
                require(value is Boolean)
                put(key, value)
            }
        }
        integers.forEach { key ->
            if (input.has(key) && !input.isNull(key)) {
                val value = wholeNumber(input.get(key))
                require(when (key) {
                    "reminderHour" -> value in 0L..23L
                    "reminderMinute" -> value in 0L..59L
                    else -> value >= 0L
                })
                put(key, value)
            }
        }
        copyLearningSettings(input, this)
    }

    private fun copyLearningSettings(input: JSONObject, output: JSONObject) {
        integerMaps.forEach { name ->
            if (input.has(name) && !input.isNull(name)) {
                val objectValue = input.getJSONObject(name)
                output.put(name, JSONObject().apply {
                    for (key in objectValue.keys()) {
                        val value = wholeNumber(objectValue.get(key))
                        require(key.isNotBlank() && value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
                        put(key, value.toInt())
                    }
                })
            }
        }
        if (input.has("categoryHabitStrings") && !input.isNull("categoryHabitStrings")) {
            val source = input.getJSONObject("categoryHabitStrings")
            output.put("categoryHabitStrings", JSONObject().apply {
                for (key in source.keys()) {
                    val value = source.get(key)
                    require(key.isNotBlank() && value is String)
                    put(key, value)
                }
            })
        }
        if (input.has("categoryHabitStringSets") && !input.isNull("categoryHabitStringSets")) {
            val source = input.getJSONObject("categoryHabitStringSets")
            output.put("categoryHabitStringSets", JSONObject().apply {
                for (key in source.keys()) {
                    require(key.isNotBlank())
                    put(key, stringArray(source.getJSONArray(key)))
                }
            })
        }
        if (input.has("enabledPackages") && !input.isNull("enabledPackages")) {
            output.put("enabledPackages", stringArray(input.getJSONArray("enabledPackages")))
        }
    }

    private fun stringArray(source: JSONArray): JSONArray = JSONArray().apply {
        for (index in 0 until source.length()) {
            val value = source.get(index)
            require(value is String && value.isNotBlank())
            put(value)
        }
    }

    private fun wholeNumber(value: Any): Long = when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> throw IllegalArgumentException("Invalid numeric setting")
    }
}

internal class RestoreJournalUnreadableException : IllegalStateException("Restore journal unavailable")

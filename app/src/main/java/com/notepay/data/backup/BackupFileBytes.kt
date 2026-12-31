package com.notepay.data.backup

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

internal object BackupFileBytes {
    const val MAX_BYTES = 20 * 1024 * 1024

    fun readBounded(stream: InputStream, limit: Int = MAX_BYTES): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            if (count == 0) throw IOException("Backup stream stalled")
            total += count
            require(total <= limit) { "Backup size limit exceeded" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    // Preserve the original bytes separately. A BOM is removed only for parsing.
    fun parseText(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    fun requireVersion(root: JSONObject): Int {
        val value = root.opt("version")
        require(value is Int && value in 1..BACKUP_VERSION)
        return value
    }

    fun legacyPreview(bytes: ByteArray): RestoreOutcome.LegacyPreview {
        require(bytes.size <= MAX_BYTES)
        val root = JSONObject(parseText(bytes))
        val version = requireVersion(root)
        require(version in 1..3)
        return legacyPreview(version, root.getJSONObject("data"))
    }

    fun legacyPreview(version: Int, data: JSONObject): RestoreOutcome.LegacyPreview {
        require(version in 1..3)
        val rows = data.getJSONArray("transactions")
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            if (row.has("amountCents")) {
                // Legacy previews preserve incomplete original records, but an
                // explicitly invalid amount is not a valid financial preview.
                val amount = row.opt("amountCents")
                require(when (amount) {
                    is Int -> amount >= 0
                    is Long -> amount >= 0L
                    else -> false
                })
            }
        }
        fun count(name: String): Int = if (data.has(name)) data.getJSONArray(name).length() else 0
        return RestoreOutcome.LegacyPreview(
            version, data.getJSONArray("wallets").length(), data.getJSONArray("transactions").length(), count("billSplits"),
            count("debts"), count("debtPayments"), count("subscriptions"),
        )
    }
}

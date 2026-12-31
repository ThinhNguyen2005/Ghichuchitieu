package com.notepay.ai

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

internal class GeminiApiException(
    val httpStatus: Int,
    upstreamStatus: String?,
    upstreamMessage: String,
) : IOException("Gemini API HTTP $httpStatus") {

    // The provider controls both fields and may echo submitted text or credentials.
    // Keep known classifications, never raw response messages, status strings or causes.
    val apiStatus: String? = upstreamStatus?.takeIf(KNOWN_FAILURE_STATUSES::contains)
    private val invalidKeyHint = upstreamMessage.contains("API_KEY_INVALID", ignoreCase = true) ||
        upstreamMessage.contains("API key not valid", ignoreCase = true)
    private val unavailableModelHint = upstreamMessage.contains("grpcerror", ignoreCase = true) ||
        upstreamMessage.contains("no longer available", ignoreCase = true)

    fun isInvalidApiKey(): Boolean =
        httpStatus in AUTH_HTTP_STATUSES || apiStatus == "UNAUTHENTICATED" || invalidKeyHint

    fun isQuotaOrAuthError(): Boolean =
        isInvalidApiKey() || httpStatus == 429 || apiStatus == "RESOURCE_EXHAUSTED"

    fun isModelUnavailable(): Boolean =
        httpStatus == 404 || apiStatus == "NOT_FOUND" || unavailableModelHint

    private companion object {
        val AUTH_HTTP_STATUSES = setOf(401, 403)
        val KNOWN_FAILURE_STATUSES = setOf(
            "UNAUTHENTICATED", "PERMISSION_DENIED", "INVALID_ARGUMENT", "RESOURCE_EXHAUSTED",
            "NOT_FOUND", "FAILED_PRECONDITION", "INTERNAL", "UNAVAILABLE",
        )
    }
}

/**
 * Lightweight REST client for the Google Gemini `generateContent` endpoint.
 * Replaces `com.google.ai.client.generativeai:generativeai` to avoid Ktor 2.x/3.x ABI conflicts
 * with `supabase-kt`.
 */
internal open class GeminiRestClient {

    open fun generateContent(
        modelName: String,
        apiKey: String,
        prompt: String,
        temperature: Double,
        maxOutputTokens: Int,
        responseMimeType: String? = null,
        responseSchema: JSONObject? = null,
        timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
    ): String {
        val encodedModel = URLEncoder.encode(modelName, Charsets.UTF_8.name())
        val endpoint = "$BASE_URL/$encodedModel:generateContent"
        val connection = URI.create(endpoint).toURL().openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = timeoutMillis
        connection.readTimeout = timeoutMillis
        connection.doOutput = true
        // Pass API key via header so it never leaks into URL logs or exception messages.
        connection.setRequestProperty("x-goog-api-key", apiKey)
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")

        val payload = buildRequestPayload(
            prompt = prompt,
            temperature = temperature,
            maxOutputTokens = maxOutputTokens,
            responseMimeType = responseMimeType,
            responseSchema = responseSchema,
        )

        try {
            connection.outputStream.use { stream ->
                stream.write(payload.toByteArray(Charsets.UTF_8))
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                throw parseError(status, body)
            }
            return extractTextFromResponse(body)
        } finally {
            connection.disconnect()
        }
    }

    internal companion object {
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
        const val DEFAULT_TIMEOUT_MILLIS = 15_000

        internal fun buildRequestPayload(
            prompt: String,
            temperature: Double,
            maxOutputTokens: Int,
            responseMimeType: String?,
            responseSchema: JSONObject?,
        ): String {
            val generationConfig = JSONObject().apply {
                put("temperature", temperature)
                put("maxOutputTokens", maxOutputTokens)
                if (!responseMimeType.isNullOrBlank()) {
                    put("responseMimeType", responseMimeType)
                }
                if (responseSchema != null) {
                    put("responseSchema", responseSchema)
                }
            }
            val userContent = JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", prompt)))
            }
            return JSONObject().apply {
                put("contents", JSONArray().put(userContent))
                put("generationConfig", generationConfig)
            }.toString()
        }

        internal fun extractTextFromResponse(body: String): String {
            if (body.isBlank()) return ""
            val root = try {
                JSONObject(body)
            } catch (_: JSONException) {
                // JSON parser exceptions may include the response text.
                throw IOException("Gemini response could not be decoded")
            }
            val candidates = root.optJSONArray("candidates") ?: return ""
            if (candidates.length() == 0) return ""
            val content = candidates.optJSONObject(0)?.optJSONObject("content") ?: return ""
            val parts = content.optJSONArray("parts") ?: return ""

            val builder = StringBuilder()
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i)
                if (part != null && !part.optBoolean("thought", false)) {
                    val text = part.optString("text", "")
                    if (text.isNotEmpty()) {
                        builder.append(text)
                    }
                }
            }
            return builder.toString().trim()
        }

        internal fun parseError(httpStatus: Int, body: String): GeminiApiException {
            val error = try {
                JSONObject(body).optJSONObject("error")
            } catch (_: JSONException) {
                null
            }
            return GeminiApiException(
                httpStatus = httpStatus,
                upstreamStatus = error?.optString("status"),
                upstreamMessage = error?.optString("message").orEmpty(),
            )
        }
    }
}

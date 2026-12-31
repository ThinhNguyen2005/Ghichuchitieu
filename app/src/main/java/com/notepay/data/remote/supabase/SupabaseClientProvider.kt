package com.notepay.data.remote.supabase

import com.notepay.BuildConfig
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.SessionManager
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.realtime.Realtime
import io.github.jan.supabase.serializer.KotlinXSerializer
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.serialization.json.Json
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lazily provides a configured [SupabaseClient] when `SUPABASE_URL` and `SUPABASE_ANON_KEY`
 * are present in [BuildConfig] (sourced from `local.properties` or CI env vars).
 *
 * Returns `null` when cloud credentials are absent so the app runs strictly offline-only
 * with zero crashes.
 */
@Singleton
open class SupabaseClientProvider internal constructor(
    private val json: Json,
    private val sessionManager: SessionManager? = null,
) {
    @Inject
    constructor(
        json: Json,
        encryptedSessionManager: EncryptedSupabaseSessionManager,
    ) : this(json, encryptedSessionManager as SessionManager)

    open val isConfigured: Boolean
        get() = BuildConfig.SUPABASE_URL.isNotBlank() && BuildConfig.SUPABASE_ANON_KEY.isNotBlank()

    open val client: SupabaseClient? by lazy {
        if (!isConfigured) {
            null
        } else {
            createSupabaseClient(
                supabaseUrl = BuildConfig.SUPABASE_URL.trim(),
                supabaseKey = BuildConfig.SUPABASE_ANON_KEY.trim(),
            ) {
                httpEngine = OkHttp.create {
                    config {
                        connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    }
                }
                defaultSerializer = KotlinXSerializer(json)
                install(Auth) {
                    if (sessionManager != null) {
                        this.sessionManager = sessionManager
                    }
                }
                install(Postgrest)
                install(Realtime)
            }
        }
    }

    // Dedicated request client: the pinned bearer belongs to one verified session.
    // No Auth plugin: the SDK cannot transparently swap this token to a different user.
    internal fun newActorClient(pinnedAccessToken: String): SupabaseClient {
        check(isConfigured && pinnedAccessToken.isNotBlank())
        return createSupabaseClient(BuildConfig.SUPABASE_URL.trim(), BuildConfig.SUPABASE_ANON_KEY.trim()) {
            accessToken = { pinnedAccessToken }
            httpEngine = OkHttp.create {
                config {
                    connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                }
            }
            defaultSerializer = KotlinXSerializer(json)
            install(Postgrest)
            install(Realtime) { accessToken = { pinnedAccessToken } }
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_SECONDS = 15L
        const val READ_TIMEOUT_SECONDS = 30L
        const val WRITE_TIMEOUT_SECONDS = 30L
    }
}

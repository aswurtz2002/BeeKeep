package com.beekeep.app.cloud

import com.beekeep.app.BuildConfig
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.auth.user.UserSession
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.functions.Functions
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.realtime.Realtime
import io.github.jan.supabase.storage.Storage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/**
 * Small, thread-safe process singleton used so client creation remains testable without starting
 * Android or Supabase. The first successful factory result is retained for the lifetime of the
 * holder; concurrent callers cannot create independent Auth refresh loops.
 */
internal class LazySingleton<T : Any> {
    @Volatile
    private var instance: T? = null

    fun getOrCreate(factory: () -> T): T {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: factory().also { instance = it }
        }
    }
}

/**
 * Owns the single Supabase client used in this app process.
 *
 * The foreground Activity and WorkManager worker both sync in the same process and share
 * Supabase's persisted Auth session. Constructing one auto-refreshing client per gateway lets
 * independent refresh loops race over the same rotating refresh token; Supabase can reject the
 * second use with refresh_token_already_used and revoke the session. Sharing the client also
 * gives every gateway the same refresh lifecycle.
 */
internal object BeeKeepSupabaseRuntime {
    private val clientHolder = LazySingleton<SupabaseClient>()

    /** Serialize syncs requested by the foreground app and background worker. */
    val syncMutex = Mutex()
    private val authInitializationMutex = Mutex()
    // Foreground resume and all scheduled refreshes share one rotating-token exchange.
    private val authRefreshMutex = Mutex()
    @Volatile
    private var authStorageInitialized = false

    /**
     * Restore persisted credentials locally exactly once for the shared process-wide Supabase
     * client. Never join the SDK's initial refresh job; BeeKeep schedules bounded refreshes later.
     */
    @OptIn(SupabaseInternal::class)
    suspend fun ensureAuthStorageInitialized(client: SupabaseClient) {
        authInitializationMutex.withLock {
            if (!authStorageInitialized) {
                val found = withTimeout(5_000L) {
                    client.auth.loadFromStorage(autoRefresh = false)
                }
                if (!found && client.auth.sessionStatus.value is SessionStatus.Initializing) {
                    client.auth.setSessionStatus(SessionStatus.NotAuthenticated())
                }
                authStorageInitialized = true
            }
        }

        // Android can suspend this app's refresh timer while backgrounded. Before authenticated
        // gateway requests, refresh a session that has entered its refresh window. Concurrent
        // startup/resume callers wait for the same token rotation instead of issuing duplicates.
        refreshSessionIfNeeded(client)
    }

    /**
     * All BeeKeep refreshes go through this process-wide lock. An expected expiry is supplied by
     * the scheduled job so it exits harmlessly if another caller has already rotated the session.
     */
    suspend fun refreshSessionIfNeeded(
        client: SupabaseClient,
        expectedUserId: String? = null,
        expectedExpiryMillis: Long? = null
    ): UserSession? = authRefreshMutex.withLock {
        val session = client.auth.currentSessionOrNull() ?: return@withLock null
        val currentUserId = session.user?.id?.trim()?.takeIf { it.isNotEmpty() }
        if (expectedUserId != null && currentUserId != expectedUserId) {
            return@withLock session
        }

        val currentExpiryMillis = session.expiresAt.toEpochMilliseconds()
        if (expectedExpiryMillis != null && currentExpiryMillis > expectedExpiryMillis) {
            return@withLock session
        }
        if (expectedExpiryMillis == null) {
            val refreshWindowMillis =
                SessionRefreshPolicy.proactiveRefreshWindowMillis(session.expiresIn)
            if (currentExpiryMillis - System.currentTimeMillis() > refreshWindowMillis) {
                return@withLock session
            }
        }

        withTimeout(15_000L) {
            client.auth.refreshCurrentSession()
        }
        client.auth.currentSessionOrNull()
    }

    fun client(): SupabaseClient? {
        if (BuildConfig.SUPABASE_URL.isBlank() || BuildConfig.SUPABASE_PUBLISHABLE_KEY.isBlank()) {
            return null
        }

        return clientHolder.getOrCreate {
            createSupabaseClient(
                supabaseUrl = BuildConfig.SUPABASE_URL,
                supabaseKey = BuildConfig.SUPABASE_PUBLISHABLE_KEY
            ) {
                // Every Supabase HTTP request (including Auth refresh and RPC) is bounded.
                requestTimeout = 12.seconds
                install(Auth) {
                    scheme = BuildConfig.AUTH_REDIRECT_SCHEME
                    host = BuildConfig.AUTH_REDIRECT_HOST
                    // Restore the persisted session locally in SupabaseGateway. The SDK's
                    // auto-load joins its refresh job, whose network retry loop can be unbounded.
                    autoLoadFromStorage = false
                    autoSaveToStorage = true
                    // BeeKeep owns one bounded, process-wide refresh coordinator. Disable the
                    // SDK lifecycle callbacks too, so Android resume cannot race that coordinator
                    // and exchange the same rotating refresh token more than once.
                    alwaysAutoRefresh = false
                    enableLifecycleCallbacks = false
                }
                install(Postgrest)
                install(Realtime)
                install(Storage)
                install(Functions)
            }
        }
    }
}

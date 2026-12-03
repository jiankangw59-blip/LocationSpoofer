package com.vincenthzr.locationspoofer.utils

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId

interface WigleGuardStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
    fun getLong(key: String, defaultValue: Long): Long
    fun putLong(key: String, value: Long)
    fun getInt(key: String, defaultValue: Int): Int
    fun putInt(key: String, value: Int)
}

class InMemoryWigleGuardStore : WigleGuardStore {
    private val strings = mutableMapOf<String, String>()
    private val longs = mutableMapOf<String, Long>()
    private val ints = mutableMapOf<String, Int>()

    @Synchronized override fun getString(key: String): String? = strings[key]
    @Synchronized override fun putString(key: String, value: String?) {
        if (value == null) strings.remove(key) else strings[key] = value
    }
    @Synchronized override fun getLong(key: String, defaultValue: Long): Long = longs[key] ?: defaultValue
    @Synchronized override fun putLong(key: String, value: Long) { longs[key] = value }
    @Synchronized override fun getInt(key: String, defaultValue: Int): Int = ints[key] ?: defaultValue
    @Synchronized override fun putInt(key: String, value: Int) { ints[key] = value }
}

class SharedPrefsWigleGuardStore(context: Context) : WigleGuardStore {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("wigle_guard_state", Context.MODE_PRIVATE)

    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String?) {
        prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
    }
    override fun getLong(key: String, defaultValue: Long): Long = prefs.getLong(key, defaultValue)
    override fun putLong(key: String, value: Long) { prefs.edit().putLong(key, value).apply() }
    override fun getInt(key: String, defaultValue: Int): Int = prefs.getInt(key, defaultValue)
    override fun putInt(key: String, value: Int) { prefs.edit().putInt(key, value).apply() }
}

data class WigleGuardStatus(
    val authBlockedStatus: Int? = null,
    val rateLimitedUntilMillis: Long? = null
) {
    val isBlocked: Boolean get() = authBlockedStatus != null || rateLimitedUntilMillis != null
}

/**
 * Persistent circuit breaker and request pacer for all WiGLE endpoints.
 * - 401/403: locks out the rejected token fingerprint until a different token is configured.
 * - 429: locks out requests until the next 00:05 America/Los_Angeles (WiGLE's daily quota reset).
 * - Never persists raw credentials; only stores SHA-256 token fingerprints.
 */
class WigleRequestGuard(
    private val store: WigleGuardStore = InMemoryWigleGuardStore(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val minRequestIntervalMs: Long = DEFAULT_MIN_REQUEST_INTERVAL_MS
) {
    private val paceMutex = Mutex()
    private var lastRequestAtMs = 0L

    fun status(token: String): WigleGuardStatus {
        val trimmed = token.trim()
        val now = clock()
        val authStatus = if (trimmed.isNotEmpty() && store.getString(KEY_AUTH_FINGERPRINT) == fingerprint(trimmed)) {
            store.getInt(KEY_AUTH_STATUS, 401).takeIf { it in listOf(401, 403) } ?: 401
        } else null
        val rateLimitedUntil = store.getLong(KEY_RATE_LIMIT_UNTIL, 0L).takeIf { it > now }
        return WigleGuardStatus(authBlockedStatus = authStatus, rateLimitedUntilMillis = rateLimitedUntil)
    }

    fun checkAllowed(token: String) {
        val current = status(token)
        current.authBlockedStatus?.let { throw RemoteWifiQueryException(it) }
        if (current.rateLimitedUntilMillis != null) throw RemoteWifiQueryException(429)
    }

    suspend fun paceIfNeeded() {
        if (minRequestIntervalMs <= 0L) return
        paceMutex.withLock {
            val now = clock()
            val waitMs = lastRequestAtMs + minRequestIntervalMs - now
            if (waitMs > 0L) delay(waitMs)
            lastRequestAtMs = clock()
        }
    }

    fun recordSuccess(token: String) {
        val trimmed = token.trim()
        if (trimmed.isNotEmpty() && store.getString(KEY_AUTH_FINGERPRINT) == fingerprint(trimmed)) {
            store.putString(KEY_AUTH_FINGERPRINT, null)
            store.putInt(KEY_AUTH_STATUS, 0)
        }
    }

    fun recordHttpFailure(token: String, httpStatus: Int) {
        val trimmed = token.trim()
        when (httpStatus) {
            401, 403 -> if (trimmed.isNotEmpty()) {
                store.putString(KEY_AUTH_FINGERPRINT, fingerprint(trimmed))
                store.putInt(KEY_AUTH_STATUS, httpStatus)
            }
            429 -> {
                val resetAt = nextPacificResetMillis(clock())
                val existing = store.getLong(KEY_RATE_LIMIT_UNTIL, 0L)
                if (resetAt > existing) store.putLong(KEY_RATE_LIMIT_UNTIL, resetAt)
            }
        }
    }

    fun onTokenUpdated(newToken: String) {
        val trimmed = newToken.trim()
        val newFp = if (trimmed.isEmpty()) null else fingerprint(trimmed)
        if (store.getString(KEY_AUTH_FINGERPRINT) != newFp) {
            store.putString(KEY_AUTH_FINGERPRINT, null)
            store.putInt(KEY_AUTH_STATUS, 0)
            store.putLong(KEY_RATE_LIMIT_UNTIL, 0L)
        }
    }

    companion object {
        const val DEFAULT_MIN_REQUEST_INTERVAL_MS = 3_000L
        private const val KEY_AUTH_FINGERPRINT = "auth_blocked_fp"
        private const val KEY_AUTH_STATUS = "auth_blocked_status"
        private const val KEY_RATE_LIMIT_UNTIL = "rate_limit_until_ms"
        private val WIGLE_RESET_ZONE: ZoneId = ZoneId.of("America/Los_Angeles")

        internal fun fingerprint(token: String): String =
            MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }

        /** WiGLE daily query limits reset at 00:00 US/Pacific; add a 5-minute safety margin. */
        internal fun nextPacificResetMillis(nowMillis: Long): Long {
            val pacificNow = Instant.ofEpochMilli(nowMillis).atZone(WIGLE_RESET_ZONE)
            val nextMidnight = pacificNow.toLocalDate().plusDays(1).atStartOfDay(WIGLE_RESET_ZONE).plusMinutes(5)
            return nextMidnight.toInstant().toEpochMilli()
        }
    }
}

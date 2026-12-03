package com.vincenthzr.locationspoofer.utils

import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class WigleHealthVerdict {
    NONE,
    HEALTHY,
    SILENT_DOWNGRADE,
    AUTH_REJECTED,
    RATE_LIMITED,
    ERROR
}

data class WigleAccountHealthReport(
    val verdict: WigleHealthVerdict = WigleHealthVerdict.NONE,
    val userid: String = "",
    val emailVerified: Boolean? = null,
    val joinDate: String = "",
    val httpStatus: Int? = null,
    val probeReturnedRows: Int = 0,
    val probeTotalResults: Long = 0L,
    val probeViolations: Int = 0,
    val sampleSsids: List<String> = emptyList(),
    val checkedAtMillis: Long = 0L,
    val detail: String = ""
)

/**
 * Checks whether a WiGLE account is returning genuine search data or has been silently downgraded
 * into WiGLE's synthetic decoy mode (ignoring filters and returning 6 fabricated rows).
 *
 * Uses a minimal 2-step probe:
 * 1) GET /api/v2/profile/user -> confirms authentication and account metadata.
 * 2) GET /api/v2/network/search with lastupdt set 7 days in the future (UTC):
 *    - A healthy account honors the filter and returns 0 rows.
 *    - A silently downgraded account ignores the filter and still returns decoy rows (typically 6).
 */
class WigleAccountHealthChecker(
    private val transport: WigleTransport,
    private val guard: WigleRequestGuard? = null,
    private val store: WigleGuardStore = InMemoryWigleGuardStore(),
    private val clock: () -> Long = System::currentTimeMillis
) {
    fun lastReport(): WigleAccountHealthReport {
        val raw = store.getString(KEY_LAST_HEALTH_JSON).orEmpty()
        if (raw.isBlank()) return WigleAccountHealthReport()
        return runCatching {
            val json = JSONObject(raw)
            val ssids = mutableListOf<String>()
            json.optJSONArray("sample_ssids")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let(ssids::add)
                }
            }
            WigleAccountHealthReport(
                verdict = WigleHealthVerdict.valueOf(json.optString("verdict", "NONE")),
                userid = json.optString("userid"),
                emailVerified = if (json.has("email_verified") && !json.isNull("email_verified")) json.optBoolean("email_verified") else null,
                joinDate = json.optString("join_date"),
                httpStatus = json.optInt("http_status", 0).takeIf { it > 0 },
                probeReturnedRows = json.optInt("probe_rows", 0),
                probeTotalResults = json.optLong("probe_total", 0L),
                probeViolations = json.optInt("probe_violations", 0),
                sampleSsids = ssids,
                checkedAtMillis = json.optLong("checked_at", 0L),
                detail = json.optString("detail")
            )
        }.getOrDefault(WigleAccountHealthReport())
    }

    fun clearSavedReport() {
        store.putString(KEY_LAST_HEALTH_JSON, null)
    }

    fun recordPassiveSuspicion(returnedRows: Int, totalResults: Long, sampleSsids: List<String>) {
        val report = WigleAccountHealthReport(
            verdict = WigleHealthVerdict.SILENT_DOWNGRADE,
            probeReturnedRows = returnedRows,
            probeTotalResults = totalResults,
            probeViolations = returnedRows,
            sampleSsids = sampleSsids.take(3),
            checkedAtMillis = clock(),
            detail = "PASSIVE_DECOY_PATTERN"
        )
        saveReport(report)
    }

    suspend fun check(token: String): WigleAccountHealthReport {
        val trimmed = token.trim()
        val now = clock()
        if (trimmed.isEmpty()) {
            return WigleAccountHealthReport(
                verdict = WigleHealthVerdict.ERROR,
                checkedAtMillis = now,
                detail = "NO_TOKEN"
            )
        }
        guard?.status(trimmed)?.let { st ->
            if (st.authBlockedStatus != null) {
                val report = WigleAccountHealthReport(
                    verdict = WigleHealthVerdict.AUTH_REJECTED,
                    httpStatus = st.authBlockedStatus,
                    checkedAtMillis = now,
                    detail = "HTTP ${st.authBlockedStatus}"
                )
                saveReport(report)
                return report
            }
            if (st.rateLimitedUntilMillis != null) {
                val report = WigleAccountHealthReport(
                    verdict = WigleHealthVerdict.RATE_LIMITED,
                    httpStatus = 429,
                    checkedAtMillis = now,
                    detail = "HTTP 429"
                )
                saveReport(report)
                return report
            }
        }

        // Step 1: Verify profile/user
        val profileJson = try {
            val profileReq = Request.Builder()
                .url("https://api.wigle.net/api/v2/profile/user")
                .header("Authorization", "Basic $trimmed")
                .header("Accept", "application/json")
                .build()
            JSONObject(transport.fetch(profileReq).toString(Charsets.UTF_8))
        } catch (error: CancellationException) {
            throw error
        } catch (error: RemoteWifiQueryException) {
            val report = reportForHttpError(error.httpStatus, now)
            saveReport(report)
            return report
        } catch (error: Exception) {
            val report = WigleAccountHealthReport(
                verdict = WigleHealthVerdict.ERROR,
                checkedAtMillis = now,
                detail = error.message ?: error.javaClass.simpleName
            )
            saveReport(report)
            return report
        }

        val userid = profileJson.optString("userid")
        val emailVerified = if (profileJson.has("emailVerified")) profileJson.optBoolean("emailVerified") else null
        val joinDate = profileJson.optString("joindate")

        // Step 2: Negative-control search with lastupdt 7 days in the future (UTC)
        val futureInstant = Instant.ofEpochMilli(now)
            .atZone(ZoneOffset.UTC)
            .toLocalDate()
            .plusDays(7)
            .atStartOfDay(ZoneOffset.UTC)
            .toInstant()
        val futureDateParam = DATE_FORMATTER.format(futureInstant)
        val futureCutoffMs = futureInstant.toEpochMilli()

        val searchJson = try {
            val url = "https://api.wigle.net/api/v2/network/search".toHttpUrl().newBuilder()
                .addQueryParameter("latrange1", "30.3100")
                .addQueryParameter("latrange2", "30.3120")
                .addQueryParameter("longrange1", "120.3200")
                .addQueryParameter("longrange2", "120.3220")
                .addQueryParameter("lastupdt", futureDateParam)
                .addQueryParameter("resultsPerPage", "10")
                .build()
            val searchReq = Request.Builder()
                .url(url)
                .header("Authorization", "Basic $trimmed")
                .header("Accept", "application/json")
                .build()
            JSONObject(transport.fetch(searchReq).toString(Charsets.UTF_8))
        } catch (error: CancellationException) {
            throw error
        } catch (error: RemoteWifiQueryException) {
            val report = reportForHttpError(error.httpStatus, now, userid, emailVerified, joinDate)
            saveReport(report)
            return report
        } catch (error: Exception) {
            val report = WigleAccountHealthReport(
                verdict = WigleHealthVerdict.ERROR,
                userid = userid,
                emailVerified = emailVerified,
                joinDate = joinDate,
                checkedAtMillis = now,
                detail = error.message ?: error.javaClass.simpleName
            )
            saveReport(report)
            return report
        }

        if (!searchJson.optBoolean("success", false)) {
            val report = WigleAccountHealthReport(
                verdict = WigleHealthVerdict.ERROR,
                userid = userid,
                emailVerified = emailVerified,
                joinDate = joinDate,
                checkedAtMillis = now,
                detail = searchJson.optString("message", "Search failed")
            )
            saveReport(report)
            return report
        }

        val results = searchJson.optJSONArray("results")
        val rowCount = results?.length() ?: 0
        val totalResults = searchJson.optLong("totalResults", 0L)
        var violations = 0
        val sampleSsids = mutableListOf<String>()
        if (results != null) {
            for (i in 0 until rowCount) {
                val row = results.optJSONObject(i) ?: continue
                val updatedMs = parseTimestampMs(row.opt("lastupdt"))
                if (updatedMs == null || updatedMs < futureCutoffMs) {
                    violations++
                }
                val ssid = row.optString("ssid").trim()
                if (ssid.isNotEmpty() && sampleSsids.size < 3 && ssid !in sampleSsids) {
                    sampleSsids.add(ssid)
                }
            }
        }

        val isDowngraded = rowCount > 0 && (violations > 0 || totalResults >= 1_000L)
        val report = WigleAccountHealthReport(
            verdict = if (isDowngraded) WigleHealthVerdict.SILENT_DOWNGRADE else WigleHealthVerdict.HEALTHY,
            userid = userid,
            emailVerified = emailVerified,
            joinDate = joinDate,
            httpStatus = 200,
            probeReturnedRows = rowCount,
            probeTotalResults = totalResults,
            probeViolations = violations,
            sampleSsids = sampleSsids,
            checkedAtMillis = now,
            detail = if (isDowngraded) "FUTURE_FILTER_IGNORED($futureDateParam)" else "FILTER_HONORED($futureDateParam)"
        )
        saveReport(report)
        return report
    }

    private fun reportForHttpError(
        status: Int,
        now: Long,
        userid: String = "",
        emailVerified: Boolean? = null,
        joinDate: String = ""
    ): WigleAccountHealthReport = when (status) {
        401, 403 -> WigleAccountHealthReport(
            verdict = WigleHealthVerdict.AUTH_REJECTED,
            userid = userid,
            emailVerified = emailVerified,
            joinDate = joinDate,
            httpStatus = status,
            checkedAtMillis = now,
            detail = "HTTP $status"
        )
        429 -> WigleAccountHealthReport(
            verdict = WigleHealthVerdict.RATE_LIMITED,
            userid = userid,
            emailVerified = emailVerified,
            joinDate = joinDate,
            httpStatus = 429,
            checkedAtMillis = now,
            detail = "HTTP 429"
        )
        else -> WigleAccountHealthReport(
            verdict = WigleHealthVerdict.ERROR,
            userid = userid,
            emailVerified = emailVerified,
            joinDate = joinDate,
            httpStatus = status,
            checkedAtMillis = now,
            detail = "HTTP $status"
        )
    }

    private fun saveReport(report: WigleAccountHealthReport) {
        runCatching {
            val json = JSONObject().apply {
                put("verdict", report.verdict.name)
                put("userid", report.userid)
                if (report.emailVerified != null) put("email_verified", report.emailVerified)
                put("join_date", report.joinDate)
                if (report.httpStatus != null) put("http_status", report.httpStatus)
                put("probe_rows", report.probeReturnedRows)
                put("probe_total", report.probeTotalResults)
                put("probe_violations", report.probeViolations)
                put("sample_ssids", org.json.JSONArray(report.sampleSsids))
                put("checked_at", report.checkedAtMillis)
                put("detail", report.detail)
            }
            store.putString(KEY_LAST_HEALTH_JSON, json.toString())
        }
    }

    companion object {
        private const val KEY_LAST_HEALTH_JSON = "wigle_last_health_report_json"
        private val DATE_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd", Locale.ROOT).withZone(ZoneOffset.UTC)

        /** Passive heuristic for zero-extra-request decoy detection during normal area enrichment. */
        internal fun looksLikePassiveDecoy(json: JSONObject, matchedCount: Int): Boolean {
            if (matchedCount > 0) return false
            val rows = json.optJSONArray("results")?.length() ?: 0
            val total = json.optLong("totalResults", 0L)
            return rows == 6 && total >= 5_000L
        }

        internal fun extractSampleSsids(json: JSONObject): List<String> {
            val arr = json.optJSONArray("results") ?: return emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val ssid = arr.optJSONObject(i)?.optString("ssid")?.trim().orEmpty()
                if (ssid.isNotEmpty() && ssid !in out) {
                    out.add(ssid)
                    if (out.size >= 3) break
                }
            }
            return out
        }

        private fun parseTimestampMs(raw: Any?): Long? {
            if (raw == null || raw == JSONObject.NULL) return null
            val text = raw.toString().trim()
            if (text.isEmpty()) return null
            text.toLongOrNull()?.takeIf { it > 0L }?.let {
                return if (it >= 1_000_000_000_000L) it else it * 1000L
            }
            return runCatching { Instant.parse(text).toEpochMilli() }.getOrNull()
        }
    }
}

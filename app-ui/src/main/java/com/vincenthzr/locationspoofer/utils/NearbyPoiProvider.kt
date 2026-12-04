package com.vincenthzr.locationspoofer.utils

import android.content.Context
import android.util.Log
import com.amap.api.services.core.LatLonPoint
import com.amap.api.services.core.PoiItem
import com.amap.api.services.poisearch.PoiResult
import com.amap.api.services.poisearch.PoiSearch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume

/**
 * Fetches real nearby Chinese POI venue hints via AMap SDK (within 150m, GCJ-02)
 * with persistent ~110m grid caching so OUI heuristic enrichment can reflect authentic
 * surrounding shops, cafes, hotels, malls, and offices without repeated map API calls.
 */
class NearbyPoiProvider(
    private val context: Context,
    private val cache: NearbyPoiCache = NearbyPoiCache(File(context.filesDir, "nearby_poi_cache.json"))
) {
    private val fetchMutex = Mutex()

    fun peekCached(latGcj02: Double, lngGcj02: Double): List<NearbyPoiHint> =
        cache.peek(latGcj02, lngGcj02).orEmpty()

    suspend fun ensureCached(latGcj02: Double, lngGcj02: Double): List<NearbyPoiHint> {
        cache.peek(latGcj02, lngGcj02)?.let { return it }
        if (!latGcj02.isFinite() || !lngGcj02.isFinite() ||
            latGcj02 !in -90.0..90.0 || lngGcj02 !in -180.0..180.0
        ) {
            return emptyList()
        }
        return fetchMutex.withLock {
            cache.peek(latGcj02, lngGcj02)?.let { return@withLock it }
            val fetched = withContext(Dispatchers.IO) {
                withTimeoutOrNull(QUERY_TIMEOUT_MS) {
                    queryAmapNearby(latGcj02, lngGcj02)
                }
            }
            if (fetched != null) {
                cache.put(latGcj02, lngGcj02, fetched)
                fetched
            } else {
                emptyList()
            }
        }
    }

    private suspend fun queryAmapNearby(latGcj02: Double, lngGcj02: Double): List<NearbyPoiHint>? =
        suspendCancellableCoroutine { cont ->
            try {
                val query = PoiSearch.Query("", POI_TYPES, "")
                query.pageSize = 20
                query.pageNum = 0
                val search = PoiSearch(context.applicationContext, query)
                search.bound = PoiSearch.SearchBound(LatLonPoint(latGcj02, lngGcj02), SEARCH_RADIUS_METERS, true)
                search.setOnPoiSearchListener(object : PoiSearch.OnPoiSearchListener {
                    override fun onPoiSearched(result: PoiResult?, rCode: Int) {
                        if (!cont.isActive) return
                        if (rCode == 1000 && result != null) {
                            val list = result.pois.orEmpty().mapNotNull { item ->
                                val title = item.title?.trim().orEmpty()
                                if (title.isEmpty()) null else NearbyPoiHint(
                                    title = title,
                                    typeDes = item.typeDes.orEmpty(),
                                    typeCode = item.typeCode.orEmpty(),
                                    distanceMeters = item.distance.coerceAtLeast(0)
                                )
                            }
                            cont.resume(list)
                        } else {
                            Log.d(TAG, "AMap nearby POI lookup skipped/failed: rCode=$rCode")
                            cont.resume(null)
                        }
                    }

                    override fun onPoiItemSearched(item: PoiItem?, rCode: Int) = Unit
                })
                search.searchPOIAsyn()
            } catch (e: Throwable) {
                Log.w(TAG, "AMap nearby POI query unavailable: ${e.message}")
                if (cont.isActive) cont.resume(null)
            }
        }

    companion object {
        private const val TAG = "NearbyPoiProvider"
        private const val SEARCH_RADIUS_METERS = 150
        private const val QUERY_TIMEOUT_MS = 2_500L

        // Food, shopping, life services, leisure, medical, hotels, business buildings, schools, finance, companies.
        private const val POI_TYPES = "050000|060000|070000|080000|090000|100000|120000|140000|160000|170000"
    }
}

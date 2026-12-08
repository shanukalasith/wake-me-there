package lk.wakeapp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Place search using OpenStreetMap's Nominatim service (free, no key). */
object PlaceSearch {
    private const val BASE = "https://nominatim.openstreetmap.org"
    private const val UA = "WakeMeThere-Android/0.1"

    suspend fun search(query: String, nearLat: Double?, nearLon: Double?): List<Stop> =
        withContext(Dispatchers.IO) {
            val q = URLEncoder.encode(query, "UTF-8")
            var url = "$BASE/search?format=jsonv2&limit=10&q=$q"
            if (nearLat != null && nearLon != null) {
                // Prefer results near the user without excluding others.
                val d = 1.0
                url += "&viewbox=${nearLon - d},${nearLat + d},${nearLon + d},${nearLat - d}"
            }
            val arr = JSONArray(get(url))
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                Stop(o.getString("display_name"), o.getString("lat").toDouble(), o.getString("lon").toDouble())
            }
        }

    suspend fun nameFor(lat: Double, lon: Double): String? = withContext(Dispatchers.IO) {
        runCatching {
            val o = JSONObject(get("$BASE/reverse?format=jsonv2&zoom=17&lat=$lat&lon=$lon"))
            o.optString("name").ifBlank { o.optString("display_name") }.ifBlank { null }
        }.getOrNull()
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", UA)
        c.connectTimeout = 10_000
        c.readTimeout = 10_000
        return try {
            c.inputStream.bufferedReader().readText()
        } finally {
            c.disconnect()
        }
    }
}

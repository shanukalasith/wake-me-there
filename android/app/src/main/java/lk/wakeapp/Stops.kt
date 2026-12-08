package lk.wakeapp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class Stop(val name: String, val lat: Double, val lon: Double)

/** Favourite stops, kept on the phone only. */
class SavedStops(context: Context) {
    private val prefs = context.getSharedPreferences("saved_stops", Context.MODE_PRIVATE)

    fun all(): List<Stop> {
        val arr = JSONArray(prefs.getString("stops", "[]"))
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Stop(o.getString("name"), o.getDouble("lat"), o.getDouble("lon"))
        }
    }

    fun add(stop: Stop) = write(all().filterNot { it.name == stop.name } + stop)

    fun remove(stop: Stop) = write(all().filterNot { it == stop })

    private fun write(list: List<Stop>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("name", it.name).put("lat", it.lat).put("lon", it.lon)) }
        prefs.edit().putString("stops", arr.toString()).apply()
    }
}

/** The trip in progress, so tracking survives the service being restarted by Android. */
object ActiveTrip {
    private const val P = "active_trip"

    fun save(ctx: Context, stop: Stop, radiusM: Int) {
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit()
            .putString("name", stop.name)
            .putString("lat", stop.lat.toString())
            .putString("lon", stop.lon.toString())
            .putInt("radius", radiusM)
            .apply()
    }

    fun load(ctx: Context): Pair<Stop, Int>? {
        val p = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)
        val name = p.getString("name", null) ?: return null
        val lat = p.getString("lat", null)?.toDoubleOrNull() ?: return null
        val lon = p.getString("lon", null)?.toDoubleOrNull() ?: return null
        return Stop(name, lat, lon) to p.getInt("radius", 500)
    }

    fun clear(ctx: Context) = ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit().clear().apply()
}

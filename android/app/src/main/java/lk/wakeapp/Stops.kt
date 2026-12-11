package lk.wakeapp

import android.content.Context
import org.json.JSONObject

/**
 * Everything the native alarm needs for one trip. Sent from the web screens as JSON,
 * kept on disk so tracking survives Android restarting the service.
 */
data class Trip(
    val name: String,
    val lat: Double,
    val lon: Double,
    val radiusM: Int,
    val early: Boolean = true,
    val vibrateOnly: Boolean = false,
    val volume: Int = 80,
    val backupAt: Long = 0,
    val contactName: String = "",
    val contactNumber: String = "",
    val via: String = "wa",
    val text: Map<String, String> = emptyMap(),
) {
    /** Translated text from the web app, with an English fallback. */
    fun t(key: String, fallback: String) = text[key]?.takeIf { it.isNotBlank() } ?: fallback

    fun toJson(): String = JSONObject().apply {
        put("name", name); put("lat", lat); put("lon", lon); put("radius", radiusM)
        put("early", early); put("vib", vibrateOnly); put("vol", volume); put("backupAt", backupAt)
        put("cname", contactName); put("cnum", contactNumber); put("via", via)
        put("text", JSONObject(text as Map<*, *>))
    }.toString()

    companion object {
        fun fromJson(s: String): Trip {
            val o = JSONObject(s)
            val tx = o.optJSONObject("text")
            val text = mutableMapOf<String, String>()
            tx?.keys()?.forEach { k -> text[k] = tx.optString(k) }
            return Trip(
                name = o.optString("name", "your stop"),
                lat = o.getDouble("lat"), lon = o.getDouble("lon"),
                radiusM = o.optInt("radius", 500).coerceIn(100, 10_000),
                early = o.optBoolean("early", true),
                vibrateOnly = o.optBoolean("vib", false),
                volume = o.optInt("vol", 80).coerceIn(10, 100),
                backupAt = o.optLong("backupAt", 0),
                contactName = o.optString("cname"), contactNumber = o.optString("cnum"),
                via = o.optString("via", "wa"), text = text,
            )
        }
    }
}

object ActiveTrip {
    private const val P = "active_trip"
    fun save(ctx: Context, trip: Trip) =
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit().putString("json", trip.toJson()).apply()

    fun load(ctx: Context): Trip? = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)
        .getString("json", null)?.let { runCatching { Trip.fromJson(it) }.getOrNull() }

    fun clear(ctx: Context) = ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit().clear().apply()
}

/** Opens WhatsApp or SMS with "I've arrived" ready to send. */
object Arrival {
    fun intent(trip: Trip): android.content.Intent? {
        if (trip.contactNumber.isBlank()) return null
        val msg = trip.t("arrivedMsg", "I've arrived at {s}.").replace("{s}", trip.name.substringBefore(','))
        var num = trip.contactNumber.filter { it.isDigit() || it == '+' }
        return if (trip.via == "sms") {
            android.content.Intent(android.content.Intent.ACTION_SENDTO, android.net.Uri.parse("smsto:$num"))
                .putExtra("sms_body", msg)
        } else {
            num = num.removePrefix("+").let { if (it.startsWith("0")) "94" + it.drop(1) else it }
            android.content.Intent(android.content.Intent.ACTION_VIEW,
                android.net.Uri.parse("https://wa.me/$num?text=" + android.net.Uri.encode(msg)))
        }.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

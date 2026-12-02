package be.florent.soleil

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Connexion à Deye Cloud (API OpenAPI officielle, serveur Europe).
 * L'utilisateur crée une application sur developer.deyecloud.com pour obtenir AppID / AppSecret,
 * puis se connecte avec son compte Deye Cloud. Le mot de passe n'est jamais stocké : seulement
 * son empreinte SHA-256, exigée par l'API, et le jeton d'accès (valable ~60 jours).
 */
object Deye {

    private const val BASE = "https://eu1-developer.deyecloud.com/v1.0"

    class DeyeException(msg: String) : IOException(msg)

    data class Live(val genW: Double, val consW: Double?, val soc: Double?, val time: Long)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("soleil", Context.MODE_PRIVATE)

    fun connected(ctx: Context) = prefs(ctx).getString("deye_station", null) != null
    fun stationName(ctx: Context) = prefs(ctx).getString("deye_station_name", "") ?: ""
    fun lastError(ctx: Context) = prefs(ctx).getString("deye_err", null)

    fun lastLive(ctx: Context): Live? {
        val p = prefs(ctx)
        val t = p.getLong("deye_live_t", 0L)
        if (t == 0L) return null
        return Live(
            p.getString("deye_live_gen", "0")!!.toDouble(),
            p.getString("deye_live_cons", null)?.toDoubleOrNull(),
            p.getString("deye_live_soc", null)?.toDoubleOrNull(),
            t
        )
    }

    fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    // ---------- HTTP ----------

    private fun post(path: String, body: JSONObject, token: String?): JSONObject {
        val c = URL("$BASE/$path").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 20000
        c.readTimeout = 20000
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        if (token != null) c.setRequestProperty("Authorization", "Bearer $token")
        try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw DeyeException("HTTP $code")
            val j = JSONObject(txt)
            // Deye renvoie souvent HTTP 200 avec success = false
            if (j.has("success") && !j.optBoolean("success")) {
                throw DeyeException(j.optString("msg", "erreur ${j.optString("code")}") + " (${j.optString("code")})")
            }
            return j
        } finally {
            c.disconnect()
        }
    }

    // ---------- Connexion ----------

    /** Obtient un jeton, choisit la première station et enregistre tout. Renvoie le nom de la station. */
    fun connect(ctx: Context, appId: String, appSecret: String, email: String, password: String): String {
        val hash = sha256(password)
        val token = requestToken(appId, appSecret, email, hash)
        val (id, name) = firstStation(token)
        prefs(ctx).edit()
            .putString("deye_app", appId).putString("deye_secret", appSecret)
            .putString("deye_email", email).putString("deye_pwd", hash)
            .putString("deye_token", token)
            .putLong("deye_token_t", System.currentTimeMillis())
            .putString("deye_station", id).putString("deye_station_name", name)
            .remove("deye_err")
            .apply()
        return name
    }

    fun disconnect(ctx: Context) {
        val e = prefs(ctx).edit()
        listOf("deye_app", "deye_secret", "deye_email", "deye_pwd", "deye_token", "deye_token_t",
            "deye_station", "deye_station_name", "deye_err", "deye_live_t", "deye_live_gen",
            "deye_live_cons", "deye_live_soc", "deye_date_fmt").forEach { e.remove(it) }
        e.apply()
    }

    private fun requestToken(appId: String, appSecret: String, email: String, hash: String): String {
        val j = post(
            "account/token?appId=" + java.net.URLEncoder.encode(appId, "UTF-8"),
            JSONObject().put("appSecret", appSecret).put("email", email).put("password", hash),
            null
        )
        val t = j.optString("accessToken", "")
        if (t.isEmpty()) throw DeyeException("pas de jeton reçu")
        return t
    }

    /** Jeton en cache, renouvelé après 50 jours ou s'il est refusé. */
    private fun token(ctx: Context, force: Boolean = false): String {
        val p = prefs(ctx)
        val t = p.getString("deye_token", null)
        val age = System.currentTimeMillis() - p.getLong("deye_token_t", 0L)
        if (!force && t != null && age < 50L * 24 * 3600 * 1000) return t
        val nt = requestToken(
            p.getString("deye_app", "")!!, p.getString("deye_secret", "")!!,
            p.getString("deye_email", "")!!, p.getString("deye_pwd", "")!!
        )
        p.edit().putString("deye_token", nt).putLong("deye_token_t", System.currentTimeMillis()).apply()
        return nt
    }

    private fun <T> withToken(ctx: Context, call: (String) -> T): T = try {
        call(token(ctx))
    } catch (e: DeyeException) {
        call(token(ctx, true))  // jeton expiré ou refusé : on en redemande un
    }

    private fun firstStation(token: String): Pair<String, String> {
        val j = post("station/list", JSONObject().put("page", 1).put("size", 20), token)
        val list = j.optJSONArray("stationList") ?: j.optJSONObject("data")?.optJSONArray("stationList")
            ?: throw DeyeException("aucune station trouvée")
        if (list.length() == 0) throw DeyeException("aucune station sur ce compte")
        val s = list.getJSONObject(0)
        return Pair(s.opt("id").toString(), s.optString("name", "Deye"))
    }

    // ---------- Données ----------

    fun latest(ctx: Context): Live {
        val station = prefs(ctx).getString("deye_station", null) ?: throw DeyeException("non connecté")
        val j = withToken(ctx) { post("station/latest", JSONObject().put("stationId", station.toLongOrNull() ?: station), it) }
        val src = j.optJSONObject("data") ?: j
        fun num(k: String): Double? = if (src.has(k) && !src.isNull(k)) src.optDouble(k).takeIf { !it.isNaN() } else null
        val live = Live(num("generationPower") ?: 0.0, num("consumptionPower"), num("batterySOC"), System.currentTimeMillis())
        prefs(ctx).edit()
            .putLong("deye_live_t", live.time)
            .putString("deye_live_gen", live.genW.toString())
            .putString("deye_live_cons", live.consW?.toString())
            .putString("deye_live_soc", live.soc?.toString())
            .apply()
        return live
    }

    /** Production par jour (kWh) entre deux dates incluses. Essaie le format date, puis les secondes Unix. */
    fun daily(ctx: Context, from: LocalDate, to: LocalDate): Map<String, Double> {
        val p = prefs(ctx)
        val station = p.getString("deye_station", null) ?: throw DeyeException("non connecté")
        val sid: Any = station.toLongOrNull() ?: station
        val zone = ZoneId.systemDefault()
        val formats = listOf("date", "epoch").let { l -> p.getString("deye_date_fmt", null)?.let { f -> listOf(f) + (l - f) } ?: l }
        var lastErr: Exception? = null
        for (f in formats) {
            val body = JSONObject().put("stationId", sid).put("granularity", 2)
            if (f == "date") body.put("startAt", from.toString()).put("endAt", to.toString())
            else body.put("startAt", from.atStartOfDay(zone).toEpochSecond().toString())
                .put("endAt", to.plusDays(1).atStartOfDay(zone).toEpochSecond().minus(1).toString())
            try {
                val j = withToken(ctx) { post("station/history", body, it) }
                val items = j.optJSONArray("stationDataItems") ?: j.optJSONObject("data")?.optJSONArray("stationDataItems")
                    ?: JSONArray()
                val out = LinkedHashMap<String, Double>()
                for (i in 0 until items.length()) {
                    val o = items.getJSONObject(i)
                    val v = o.optDouble("generationValue")
                    if (v.isNaN()) continue
                    val date = when {
                        o.has("year") && o.has("month") && o.has("day") ->
                            LocalDate.of(o.getInt("year"), o.getInt("month"), o.getInt("day"))
                        o.has("timeStamp") -> {
                            val ts = o.getLong("timeStamp")
                            Instant.ofEpochSecond(if (ts > 10_000_000_000L) ts / 1000 else ts).atZone(zone).toLocalDate()
                        }
                        else -> from.plusDays(i.toLong())
                    }
                    if (!date.isBefore(from) && !date.isAfter(to)) out[date.toString()] = v
                }
                p.edit().putString("deye_date_fmt", f).apply()
                return out
            } catch (e: Exception) {
                lastErr = e
            }
        }
        throw lastErr ?: DeyeException("historique indisponible")
    }

    /**
     * Synchronisation (toutes les heures et à l'ouverture de l'appli) :
     * niveau de batterie en direct + production des 7 derniers jours dans l'historique de calibration.
     */
    fun sync(ctx: Context) {
        if (!connected(ctx) || !Pro.isPro(ctx)) return
        try {
            val live = latest(ctx)
            live.soc?.let { Store.setLevel(ctx, it.coerceIn(0.0, 100.0)) }

            val today = LocalDate.now()
            val prod = daily(ctx, today.minusDays(7), today.minusDays(1))
            val c = Store.load(ctx)
            val days = Store.days(ctx)
            val known = Store.calibs(ctx).associateBy { it.date }
            for ((date, kwh) in prod) {
                if (kwh <= 0.05) continue
                val d = days.find { it.date == date } ?: continue
                val base = Forecast.base(c, d)
                if (base <= 0.0) continue
                val old = known[date]
                if (old == null || kotlin.math.abs(old.real - kwh) > 0.05) Store.addCalib(ctx, Calib(date, kwh, base))
            }
            prefs(ctx).edit().remove("deye_err").apply()
        } catch (e: Exception) {
            prefs(ctx).edit().putString("deye_err", e.message ?: e.javaClass.simpleName).apply()
        }
    }
}

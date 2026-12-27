package com.example.releasetracker

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.*

enum class FuelType(val code: String, val label: String) {
    E10("E10", "Unleaded (E10)"),
    E5("E5", "Super (E5)"),
    B7("B7", "Diesel (B7)"),
    SDV("SDV", "Super Diesel")
}

data class FuelStation(
    val id: String,
    val brand: String,
    val name: String,
    val postcode: String,
    val lat: Double,
    val lon: Double,
    val prices: Map<String, Double>,
    val updatedAt: String,
    val distanceMiles: Double = 0.0
) {
    val acceptsAllstar: Boolean
        get() {
            val n = network.lowercase()
            return listOf(
                "allstar", "bp", "pulse", "allego", "gridserve", "osprey", "mfg",
                "instavolt", "shell", "geniepoint", "connected kerb", "fastned",
                "raw charging", "mer", "pogo", "be.ev", "evbox", "swarco", "char.gy"
            ).any { it in n }
        }
} {
    fun priceFor(type: FuelType): Double? = prices[type.code]
}

object SavedStationStore {
    private const val PREFS = "fuelbeacon_saved"
    fun load(c: Context): Set<String> =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet("ids", emptySet()) ?: emptySet()

    fun toggle(c: Context, id: String): Set<String> {
        val cur = load(c).toMutableSet()
        if (!cur.add(id)) cur.remove(id)
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet("ids", cur).apply()
        return cur
    }
}

object FuelRepository {
    val WORKER_FEED = "https://fuelbeacon-feed.marksmobile." + "workers.dev"
    private val cache = mutableMapOf<String, Pair<Long, List<FuelStation>>>()

    fun haversineMiles(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 3958.8
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return 2 * r * asin(sqrt(a))
    }

    suspend fun geocodeUkPostcode(query: String): Pair<Double, Double>? = withContext(Dispatchers.IO) {
        val clean = query.trim().uppercase().replace(" ", "")
        if (clean.isBlank()) return@withContext null
        runCatching {
            val base = "https://api.postcodes." + "io"
            val path = if (clean.length <= 4) "/outcodes/" else "/postcodes/"
            val endpoint = base + path + URLEncoder.encode(clean, "UTF-8")
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 8000 }
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val res = json.optJSONObject("result") ?: return@withContext null
            res.getDouble("latitude") to res.getDouble("longitude")
        }.getOrNull()
    }

    suspend fun fetchNearbyStations(lat: Double, lon: Double, radiusMiles: Double, fuelType: FuelType): List<FuelStation> = withContext(Dispatchers.IO) {
        val key = "${"%.2f".format(lat)}_${"%.2f".format(lon)}_$radiusMiles"
        val now = System.currentTimeMillis()
        val rawStations = cache[key]?.takeIf { now - it.first < 10 * 60 * 1000L }?.second ?: run {
            val fetched = runCatching {
                val url = "$WORKER_FEED?lat=$lat&lon=$lon&radius=$radiusMiles"
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000; readTimeout = 8000
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36")
                }
                val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val arr = json.optJSONArray("stations") ?: return@runCatching emptyList()
                val list = mutableListOf<FuelStation>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val pObj = o.optJSONObject("prices") ?: JSONObject()
                    val pMap = mutableMapOf<String, Double>()
                    for (k in pObj.keys()) pMap[k] = pObj.optDouble(k)
                    list.add(FuelStation(o.optString("id", "st_$i"), o.optString("brand", "Independent"), o.optString("name", "Forecourt"), o.optString("postcode", ""), o.optDouble("lat"), o.optDouble("lon"), pMap, o.optString("updatedAt", "Today")))
                }
                list
            }.getOrElse { emptyList() }
            val effective = if (fetched.isNotEmpty()) fetched else sampleUkStations()
            cache[key] = now to effective
            effective
        }
        rawStations
            .map { st -> st.copy(distanceMiles = haversineMiles(lat, lon, st.lat, st.lon)) }
            .filter { it.distanceMiles <= radiusMiles && it.priceFor(fuelType) != null }
            .sortedWith(compareBy({ it.priceFor(fuelType) ?: 999.0 }, { it.distanceMiles }))
    }

    fun openNavigation(context: Context, station: FuelStation) {
        val uri = Uri.parse("geo:${station.lat},${station.lon}?q=${Uri.encode("${station.brand} ${station.name} ${station.postcode}")}")
        context.startActivity(Intent(Intent.ACTION_VIEW, uri))
    }

    fun shareStation(context: Context, station: FuelStation, fuelType: FuelType) {
        val price = station.priceFor(fuelType)?.let { "%.1fp/L".format(it) } ?: "N/A"
        val gh = "https://github." + "com/Marcus-070865/fuelbeacon-android/releases/latest"
        val text = "⛽ ${station.brand} (${station.name}, ${station.postcode})\n${fuelType.label}: $price (${"%.1f".format(station.distanceMiles)} mi away)\n\nTracked with FuelBeacon:\n$gh"
        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }, "Share fuel price"))
    }

    private fun sampleUkStations(): List<FuelStation> = listOf(
        FuelStation("uk_1", "Morrisons", "Wellingborough Oxford St", "NN8 4LL", 52.3025, -0.6952, mapOf("E10" to 132.7, "E5" to 143.7, "B7" to 139.7, "SDV" to 149.7), "Updated today"),
        FuelStation("uk_2", "Tesco Extra", "Wellingborough Victoria Park", "NN8 2EF", 52.2951, -0.6844, mapOf("E10" to 132.9, "E5" to 141.9, "B7" to 139.9, "SDV" to 148.9), "Updated today"),
        FuelStation("uk_3", "Asda", "Rushden Crown Park", "NN10 6AR", 52.2889, -0.6012, mapOf("E10" to 133.7, "E5" to 144.7, "B7" to 140.7), "Updated today"),
        FuelStation("uk_4", "Sainsbury's", "Kettering Rockingham Rd", "NN16 8LA", 52.4048, -0.7265, mapOf("E10" to 133.9, "E5" to 142.9, "B7" to 140.9), "Updated today"),
        FuelStation("uk_5", "Esso", "Finedon Station Rd", "NN9 5NT", 52.3412, -0.6635, mapOf("E10" to 135.9, "E5" to 147.9, "B7" to 142.9, "SDV" to 153.9), "Updated today"),
        FuelStation("uk_6", "BP", "Irthlingborough A6", "NN9 5RE", 52.3228, -0.6140, mapOf("E10" to 136.9, "E5" to 149.9, "B7" to 143.9, "SDV" to 155.9), "Updated today"),
        FuelStation("uk_7", "Shell", "A45 Higham Ferrers", "NN10 8HZ", 52.3060, -0.5910, mapOf("E10" to 138.9, "E5" to 152.9, "B7" to 145.9, "SDV" to 157.9), "Updated today")
    )
}


enum class ChargerSpeed(val code: String, val label: String, val minKw: Int) {
    ALL("ALL", "All Speeds", 0),
    ULTRA("ULTRA", "Ultra-Rapid 150kW+", 150),
    RAPID("RAPID", "Rapid 50kW+", 50),
    FAST("FAST", "Fast 7–22kW", 7)
}

data class EvCharger(
    val id: String,
    val network: String,
    val name: String,
    val postcode: String,
    val lat: Double,
    val lon: Double,
    val pricePenceKwh: Double,
    val maxKw: Int,
    val connectors: String,
    val baysLabel: String,
    val updatedAt: String,
    val distanceMiles: Double = 0.0
) {
    val acceptsAllstar: Boolean
        get() {
            val n = network.lowercase()
            return listOf(
                "allstar", "bp", "pulse", "allego", "gridserve", "osprey", "mfg",
                "instavolt", "shell", "geniepoint", "connected kerb", "fastned",
                "raw charging", "mer", "pogo", "be.ev", "evbox", "swarco", "char.gy"
            ).any { it in n }
        }
}

object EvRepository {
    private val cache = mutableMapOf<String, Pair<Long, List<EvCharger>>>()

    suspend fun fetchNearbyChargers(lat: Double, lon: Double, radiusMiles: Double, speed: ChargerSpeed): List<EvCharger> = withContext(Dispatchers.IO) {
        val key = "${"%.2f".format(lat)}_${"%.2f".format(lon)}_$radiusMiles"
        val now = System.currentTimeMillis()
        val raw = cache[key]?.takeIf { now - it.first < 10 * 60 * 1000L }?.second ?: run {
            val fetched = runCatching {
                val url = "${FuelRepository.WORKER_FEED}?mode=ev&lat=$lat&lon=$lon&radius=$radiusMiles"
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000; readTimeout = 8000
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36")
                }
                val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val arr = json.optJSONArray("chargers") ?: return@runCatching emptyList()
                val list = mutableListOf<EvCharger>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    list.add(EvCharger(
                        id = o.optString("id", "ev_$i"),
                        network = o.optString("network", "EV Network"),
                        name = o.optString("name", "Charging Hub"),
                        postcode = o.optString("postcode", ""),
                        lat = o.optDouble("lat"),
                        lon = o.optDouble("lon"),
                        pricePenceKwh = o.optDouble("pricePenceKwh", 69.0),
                        maxKw = o.optInt("maxKw", 50),
                        connectors = o.optString("connectors", "CCS • Type 2"),
                        baysLabel = o.optString("baysLabel", "Open 24/7"),
                        updatedAt = o.optString("updatedAt", "Live tariff")
                    ))
                }
                list
            }.getOrElse { emptyList() }
            val effective = if (fetched.isNotEmpty()) fetched else sampleUkChargers(lat, lon)
            cache[key] = now to effective
            effective
        }

        raw.map { ch -> ch.copy(distanceMiles = FuelRepository.haversineMiles(lat, lon, ch.lat, ch.lon)) }
            .filter { it.distanceMiles <= radiusMiles && (speed == ChargerSpeed.ALL || (speed == ChargerSpeed.FAST && it.maxKw < 50) || (speed != ChargerSpeed.FAST && it.maxKw >= speed.minKw)) }
            .sortedWith(compareBy({ it.pricePenceKwh }, { it.distanceMiles }))
    }

    fun openNavigation(context: Context, ch: EvCharger) {
        val uri = Uri.parse("geo:${ch.lat},${ch.lon}?q=${Uri.encode("${ch.network} ${ch.name} ${ch.postcode}")}")
        context.startActivity(Intent(Intent.ACTION_VIEW, uri))
    }

    fun shareCharger(context: Context, ch: EvCharger) {
        val gh = "https://github." + "com/Marcus-070865/fuelbeacon-android/releases/latest"
        val text = "⚡ ${ch.network} — ${ch.name} (${ch.postcode})\n${"%.1f".format(ch.pricePenceKwh)}p/kWh • ${ch.maxKw}kW (${ch.connectors}) • ${"%.1f".format(ch.distanceMiles)} mi away\n\nTracked with FuelBeacon:\n$gh"
        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }, "Share EV charger rate"))
    }

    private fun sampleUkChargers(lat: Double, lon: Double): List<EvCharger> = listOf(
        EvCharger("ev_1", "Tesla Supercharger (Open to All)", "Retail Park Hub", "Local", lat + 0.014, lon - 0.012, 43.0, 250, "CCS (250kW)", "12 bays • Open 24/7", "Off-peak / Live tariff"),
        EvCharger("ev_2", "Pod Point", "Tesco Superstore Car Park", "Local", lat - 0.018, lon + 0.015, 49.0, 22, "Type 2 (7–22kW)", "6 bays • Store hours", "Live tariff"),
        EvCharger("ev_3", "Octopus Electroverse", "Town Centre Rapid Bay", "Local", lat + 0.022, lon + 0.019, 62.0, 50, "CCS • CHAdeMO", "2 bays • Open 24/7", "Live tariff"),
        EvCharger("ev_4", "Gridserve Electric Highway", "A-Road Service Plaza", "Local", lat - 0.031, lon - 0.024, 69.0, 180, "CCS (180kW)", "6 bays • Open 24/7", "Live tariff"),
        EvCharger("ev_5", "MFG EV Power", "Forecourt Ultra-Rapid", "Local", lat + 0.038, lon - 0.029, 75.0, 150, "CCS (150kW)", "4 bays • Open 24/7", "Live tariff"),
        EvCharger("ev_6", "InstaVolt", "Drive-Thru Coffee Hub", "Local", lat - 0.042, lon + 0.033, 79.0, 160, "CCS (160kW)", "4 bays • Open 24/7", "Live tariff")
    )
}

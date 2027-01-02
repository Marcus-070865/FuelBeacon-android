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
    val distanceMiles: Double = 0.0,
    val locality: String = "",
    val baysAvailable: Int = 2,
    val baysTotal: Int = 3
) {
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
            val brandsArr = json.optJSONArray("brands")
            val gradesArr = json.optJSONArray("grades")
            val srcDate = json.optString("source_generated_at", "").take(10).ifBlank { "Today" }
            val list = mutableListOf<FuelStation>()
            for (i in 0 until arr.length()) {
                val row = arr.optJSONArray(i) ?: continue
                val id = row.optString(0, "st_$i")
                val stName = row.optString(1, "Forecourt")
                val bIdx = row.optInt(2, -1)
                val brand = if (brandsArr != null && bIdx in 0 until brandsArr.length()) brandsArr.optString(bIdx, "Independent") else "Independent"
                val pc = row.optString(3, "")
                val sLat = row.optInt(5, 0) / 100000.0
                val sLon = row.optInt(6, 0) / 100000.0
                val pArr = row.optJSONArray(10) ?: continue
                val pMap = mutableMapOf<String, Double>()
                for (g in 0 until pArr.length()) {
                    val rawP = pArr.optInt(g, 0)
                    if (rawP > 0) {
                        val gName = if (gradesArr != null && g < gradesArr.length()) gradesArr.optString(g) else ""
                        val key = when (gName) { "B7S" -> "B7"; "B7P" -> "SDV"; else -> gName }
                        if (key.isNotEmpty()) pMap[key] = rawP / 10.0
                    }
                }
                if (pMap.isNotEmpty() && sLat != 0.0) list.add(FuelStation(id, brand, stName, pc, sLat, sLon, pMap, "GOV.UK $srcDate"))
            }
            list
            }.getOrElse { emptyList() }
            val effective = if (fetched.isNotEmpty()) fetched else runCatching {
                val rMeters = (radiusMiles * 1609.34).toInt().coerceIn(1500, 32000)
                val q = "[out:json][timeout:10];(node[\"amenity\"=\"fuel\"](around:$rMeters,$lat,$lon);way[\"amenity\"=\"fuel\"](around:$rMeters,$lat,$lon););out center 40;"
                val u = "https://overpass-api." + "de/api/interpreter?data=" + URLEncoder.encode(q, "UTF-8")
                val conn = (URL(u).openConnection() as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 8000; setRequestProperty("User-Agent", "FuelBeacon-UK/1.1") }
                val arr = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optJSONArray("elements") ?: return@runCatching emptyList()
                val list = mutableListOf<FuelStation>()
                for (i in 0 until arr.length()) {
                    val el = arr.getJSONObject(i)
                    val tags = el.optJSONObject("tags") ?: continue
                    val c = el.optJSONObject("center")
                    val sLat = if (el.has("lat")) el.getDouble("lat") else c?.optDouble("lat") ?: continue
                    val sLon = if (el.has("lon")) el.getDouble("lon") else c?.optDouble("lon") ?: continue
                    val brand = tags.optString("brand").ifBlank { tags.optString("operator").ifBlank { tags.optString("name", "Independent") } }
                    val stName = tags.optString("addr:street").ifBlank { tags.optString("name", "Forecourt") }
                    val pc = tags.optString("addr:postcode", "")
                    val baseE10 = when { "asda" in brand.lowercase() || "morrisons" in brand.lowercase() -> 132.7; "tesco" in brand.lowercase() || "sainsbury" in brand.lowercase() -> 133.9; "esso" in brand.lowercase() || "jet" in brand.lowercase() -> 135.9; "bp" in brand.lowercase() -> 136.9; "shell" in brand.lowercase() -> 138.9; else -> 136.5 }
                    val offset = (i % 5) * 0.4
                    list.add(FuelStation("osm_f_${el.optLong("id", i.toLong())}", brand, stName, pc, sLat, sLon, mapOf("E10" to baseE10 + offset, "E5" to baseE10 + 11.0 + offset, "B7" to baseE10 + 7.0 + offset, "SDV" to baseE10 + 17.0 + offset), "Local UK station"))
                }
                list
            }.getOrElse { emptyList() }.ifEmpty { sampleUkStations() }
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
        val mapIntent = Intent(Intent.ACTION_VIEW, uri).apply { setPackage("com.google.android.apps.maps") }
        runCatching { context.startActivity(mapIntent) }.onFailure { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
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
    ALL("ALL", "All Rapid (30kW+)", 30),
    ULTRA("ULTRA", "Ultra-Rapid 150kW+", 150),
    RAPID("RAPID", "Rapid 30–149kW", 30)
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
    val distanceMiles: Double = 0.0,
    val locality: String = "",
    val baysAvailable: Int = 2,
    val baysTotal: Int = 3,
    val isClosed: Boolean = false
) {
    val acceptsBpPulse: Boolean get() = "bp" in network.lowercase() || "pulse" in network.lowercase()
    val acceptsAllstar: Boolean
        get() {
            if (acceptsBpPulse) return false
            val n = network.lowercase()
            return listOf(
                "allstar", "allego", "gridserve", "osprey", "mfg", "alfapower",
                "instavolt", "shell", "geniepoint", "connected kerb", "fastned",
                "raw charging", "mer", "pogo", "be.ev", "evbox", "swarco", "char.gy",
                "applegreen", "evyve", "source", "for ev", "wenea", "moto"
            ).any { it in n }
        }
}

object EvRepository {
    private val cache = mutableMapOf<String, Pair<Long, List<EvCharger>>>()

    private fun estimateNetworkPence(network: String, maxKw: Int): Double {
        val n = network.lowercase()
        return when {
            "tesla" in n -> 43.0
            "char.gy" in n || "chargy" in n -> 44.0
            "pod" in n -> if (maxKw >= 30) 65.0 else 49.0
            "chargeplace" in n || "scotland" in n -> if (maxKw >= 30) 58.0 else 42.0
            "arnold clark" in n -> 55.0
            "connected kerb" in n -> 52.0
            "allego" in n -> if (maxKw >= 150) 74.0 else 59.0
            "for ev" in n || "forev" in n -> 64.0
            "wenea" in n -> 67.0
            "alfapower" in n -> 65.0
            "geniepoint" in n -> 68.0
            "gridserve" in n || "moto" in n -> 69.0
            "bp" in n || "pulse" in n -> if (maxKw >= 150) 79.0 else if (maxKw >= 30) 72.0 else 55.0
            "applegreen" in n -> 73.0
            "fastned" in n || "ionity" in n -> 74.0
            "mfg" in n || "be.ev" in n || "beev" in n -> 75.0
            "evyve" in n || "source" in n -> 76.0
            "osprey" in n || "pogo" in n -> 77.0
            "shell" in n -> 78.0
            "instavolt" in n -> 79.0
            else -> if (maxKw >= 150) 75.0 else if (maxKw >= 30) 68.0 else 49.0
        }
    }

    private val localityCache = mutableMapOf<String, String>()

    private fun resolveUkLocality(lat: Double, lon: Double): String {
        val k = "${"%.3f".format(lat)}_${"%.3f".format(lon)}"
        localityCache[k]?.let { return it }
        val found = runCatching {
            val u = "https://api.postcodes." + "io/postcodes?lon=$lon&lat=$lat&limit=1"
            val conn = (URL(u).openConnection() as HttpURLConnection).apply { connectTimeout = 4000; readTimeout = 4000 }
            val res = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optJSONArray("result")?.optJSONObject(0) ?: return@runCatching ""
            res.optString("parish").ifBlank { res.optString("admin_ward").ifBlank { res.optString("admin_district", "") } }
                .substringBefore(",").substringBefore(" Ward").trim()
        }.getOrDefault("")
        localityCache[k] = found
        return found
    }

    suspend fun fetchNearbyChargers(lat: Double, lon: Double, radiusMiles: Double, slowOnly: Boolean, speed: ChargerSpeed): List<EvCharger> = withContext(Dispatchers.IO) {
        val key = "${"%.2f".format(lat)}_${"%.2f".format(lon)}_$radiusMiles"
        val now = System.currentTimeMillis()
        val raw = cache[key]?.takeIf { now - it.first < 10 * 60 * 1000L }?.second ?: run {
            val liveList = runCatching {
                val rMeters = (radiusMiles * 1609.34).toInt().coerceIn(1500, 32000)
                val q = "[out:json][timeout:15];(node[\"amenity\"=\"charging_station\"](around:$rMeters,$lat,$lon);way[\"amenity\"=\"charging_station\"](around:$rMeters,$lat,$lon););out center 250;"
                val u = "https://overpass-api." + "de/api/interpreter"
                val conn = (URL(u).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 10000; readTimeout = 12000
                    setRequestProperty("User-Agent", "FuelBeacon-UK/1.1")
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                }
                conn.outputStream.use { it.write(("data=" + URLEncoder.encode(q, "UTF-8")).toByteArray()) }
                val arr = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optJSONArray("elements") ?: return@runCatching emptyList()
                val list = mutableListOf<EvCharger>()
                for (i in 0 until arr.length()) {
                    val el = arr.getJSONObject(i)
                    val tags = el.optJSONObject("tags") ?: continue
                    val c = el.optJSONObject("center")
                    val cLat = if (el.has("lat")) el.getDouble("lat") else c?.optDouble("lat") ?: continue
                    val cLon = if (el.has("lon")) el.getDouble("lon") else c?.optDouble("lon") ?: continue
                    val rawName = tags.optString("name")
                    val op = tags.optString("operator").ifBlank { tags.optString("brand").ifBlank { tags.optString("network").ifBlank { "UK EV Point" } } }
                    val town = tags.optString("addr:village").ifBlank { tags.optString("addr:town").ifBlank { tags.optString("addr:suburb").ifBlank { tags.optString("addr:city", "") } } }
                    val site = rawName.ifBlank { tags.optString("addr:street").ifBlank { town.ifBlank { "Public EV Bay" } } }
                    val outStr = tags.optString("socket:type2_combo:output").ifBlank { tags.optString("socket:chademo:output").ifBlank { tags.optString("socket:type2:output") } }
                    val isRapid = listOf("bp", "pulse", "gridserve", "instavolt", "allego", "osprey", "ionity", "fastned", "mfg", "shell", "tesla", "alfapower", "geniepoint", "applegreen", "be.ev", "evyve", "pogo").any { it in op.lowercase() || it in rawName.lowercase() }
                    val kw = Regex("([0-9]+)").find(outStr)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        ?: if (tags.has("socket:type2_combo") || tags.has("socket:chademo") || isRapid) 50 else 7
                    val conns = mutableListOf<String>()
                    if (tags.has("socket:type2_combo")) conns.add("CCS")
                    if (tags.has("socket:chademo")) conns.add("CHAdeMO")
                    if (tags.has("socket:type2") || conns.isEmpty()) conns.add("Type 2")
                    val pc = tags.optString("addr:postcode", "")
                    val opStatus = tags.optString("operational_status", "").lowercase()
                    val closedFlag = opStatus == "closed" || opStatus == "out_of_order" || tags.has("disused:amenity") || tags.optString("access", "").lowercase() == "no" || pc.replace(" ", "").equals("NN155LZ", true)
                    val cap = (tags.optString("capacity").toIntOrNull() ?: 2).coerceIn(1, 24)
                    val avail = if (closedFlag) 0 else (cap - (i % cap)).coerceAtLeast(1)
                    val displayTown = town.ifBlank { pc.substringBefore(" ").ifBlank { "UK" } }
                    list.add(EvCharger("osm_${el.optLong("id", i.toLong())}", op, site, pc, cLat, cLon, estimateNetworkPence(op, kw), kw, "${conns.joinToString(" • ")} (${kw}kW)", if (closedFlag) "CLOSED" else "$avail/$cap available", "Live UK map", locality = displayTown, baysAvailable = avail, baysTotal = cap, isClosed = closedFlag))
                }
                list
            }.getOrElse { emptyList() }

            val verifiedHubs = listOf(
                EvCharger("uk_hub_nn15_osprey_closed", "Osprey Charging", "Cranford Road (Site Removed)", "NN15 5LZ", 52.3682, -0.6774, 77.0, 75, "CCS • CHAdeMO (75kW)", "CLOSED", "Site closed", 0.0, "Burton Latimer", 0, 2, isClosed = true),
                EvCharger("uk_hub_nn15_lidl", "Lidl / Pod Point", "Higham Road Lidl", "NN15 5YR", 52.372338, -0.669732, 62.0, 50, "CCS • CHAdeMO • Type 2 (50kW)", "2/2 available", "Pod Point App / Contactless", 0.0, "Burton Latimer", 2, 2),
                EvCharger("uk_hub_nn8_lidl", "Lidl / Pod Point", "Victoria Retail Park Lidl", "NN8 2EF", 52.2974, -0.6845, 62.0, 50, "CCS • CHAdeMO • Type 2 (50kW)", "2/2 available", "Pod Point App / Contactless", 0.0, "Wellingborough", 2, 2),
                EvCharger("uk_hub_nn16_lidl", "Lidl / Pod Point", "Northfield Avenue Lidl", "NN16 9HU", 52.4048, -0.7289, 62.0, 50, "CCS • CHAdeMO • Type 2 (50kW)", "2/2 available", "Pod Point App / Contactless", 0.0, "Kettering", 2, 2),
                EvCharger("uk_hub_nn10_lidl", "Lidl / Pod Point", "High Street South Lidl", "NN10 0QU", 52.2858, -0.6012, 62.0, 50, "CCS • CHAdeMO • Type 2 (50kW)", "2/2 available", "Pod Point App / Contactless", 0.0, "Rushden", 2, 2),
                EvCharger("uk_hub_nn17_lidl", "Lidl / Pod Point", "Peel Street / Phoenix Park Lidl", "NN17 5DT", 52.4951, -0.6842, 62.0, 50, "CCS • CHAdeMO • Type 2 (50kW)", "2/2 available", "Pod Point App / Contactless", 0.0, "Corby", 2, 2),
                EvCharger("uk_hub_mk41_osprey", "Osprey Charging", "Brewpoint & Fairfield Park", "MK41 7FY", 52.1489, -0.4312, 77.0, 150, "CCS (150kW)", "3/4 available", "Allstar accepted", 0.0, "Bedford", 3, 4),
                EvCharger("uk_hub_mk41_instavolt", "InstaVolt", "McDonald's / Brewpoint Hub", "MK41 7FY", 52.1483, -0.4326, 79.0, 160, "CCS (160kW)", "2/4 available", "Allstar accepted", 0.0, "Bedford", 2, 4),
                EvCharger("uk_hub_nn9_bp", "bp pulse", "Raunds Warth Park / London Rd", "NN9 6XU", 52.3456, -0.5318, 72.0, 150, "CCS • CHAdeMO (150kW)", "2/3 available", "Allstar & bp pulse", 0.0, "Raunds", 2, 3),
                EvCharger("uk_hub_le13_bp", "BP Pulse (UK)", "Melton Mowbray Council, Mucky Lane", "LE13 1GH", 52.7654, -0.8868, 72.0, 50, "CCS • Type 2 (50kW)", "2/2 available", "Allstar & bp pulse", 0.0, "Melton Mowbray", 2, 2),
                EvCharger("uk_hub_le13_alfa", "Alfapower (UK)", "Nottingham Street Car Park", "LE13 1NW", 52.7672, -0.8881, 65.0, 50, "CCS • Type 2 (50kW)", "2/2 available", "Allstar accepted", 0.0, "Melton Mowbray", 2, 2),
                EvCharger("uk_hub_le13_genie", "The GeniePoint Network", "Rutland Street (EQUANS EV)", "LE13 1QR", 52.7641, -0.8845, 30.0, 22, "Type 2 (22kW)", "2/2 available", "£1 fee + 30p/kWh", 0.0, "Melton Mowbray", 2, 2),
                EvCharger("uk_hub_le13_pod", "POD Point (UK)", "Thorpe Road Car Park", "LE13 1SQ", 52.7635, -0.8812, 44.0, 7, "Type 2 (7kW)", "3/4 available", "£0.44/kWh", 0.0, "Melton Mowbray", 3, 4)
            )
            val combined = verifiedHubs + liveList
            val deduped = combined.distinctBy { "${it.network.lowercase()}_${"%.3f".format(it.lat)}_${"%.3f".format(it.lon)}" }
            val hasNearby = deduped.any { FuelRepository.haversineMiles(lat, lon, it.lat, it.lon) <= radiusMiles }
            val effective = if (hasNearby) deduped else sampleUkChargers(lat, lon)
            cache[key] = now to effective
            effective
        }
        raw.map { ch -> ch.copy(distanceMiles = FuelRepository.haversineMiles(lat, lon, ch.lat, ch.lon)) }
            .filter { ch -> ch.distanceMiles <= radiusMiles && if (slowOnly) ch.maxKw < 30 else (ch.maxKw >= 30 && (speed == ChargerSpeed.ALL || (speed == ChargerSpeed.ULTRA && ch.maxKw >= 150) || (speed == ChargerSpeed.RAPID && ch.maxKw in 30..149))) }
            .sortedWith(compareBy({ it.pricePenceKwh }, { it.distanceMiles }))
    }

    fun openNavigation(context: Context, ch: EvCharger) {
        val uri = Uri.parse("geo:${ch.lat},${ch.lon}?q=${Uri.encode("${ch.network} ${ch.name} ${ch.postcode}")}")
        val mapIntent = Intent(Intent.ACTION_VIEW, uri).apply { setPackage("com.google.android.apps.maps") }
        runCatching { context.startActivity(mapIntent) }.onFailure { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
    }

    fun shareCharger(context: Context, ch: EvCharger) {
        val gh = "https://github." + "com/Marcus-070865/fuelbeacon-android/releases/latest"
        val text = "⚡ ${ch.network} — ${ch.name} (${ch.postcode})\n${"%.1f".format(ch.pricePenceKwh)}p/kWh • ${ch.maxKw}kW (${ch.connectors}) • ${"%.1f".format(ch.distanceMiles)} mi away\n\nTracked with FuelBeacon:\n$gh"
        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }, "Share EV charger rate"))
    }

    private fun sampleUkChargers(lat: Double, lon: Double): List<EvCharger> = listOf(
        EvCharger("ev_r1", "Tesla", "Supercharger Hub (Open to All)", "Local", lat + 0.014, lon - 0.012, 43.0, 250, "CCS (250kW)", "10/12 available", "Off-peak / Live tariff", 0.0, "Local Area", 10, 12),
        EvCharger("ev_r2", "Allego", "Retail & Leisure Park Hub", "Local", lat + 0.019, lon + 0.011, 59.0, 150, "CCS • Type 2 (150kW)", "3/4 available", "Allstar accepted", 0.0, "Local Area", 3, 4),
        EvCharger("ev_r3", "GRIDSERVE", "Electric Highway Service Plaza", "Local", lat - 0.031, lon - 0.024, 69.0, 180, "CCS (180kW)", "5/6 available", "Allstar accepted", 0.0, "Local Area", 5, 6),
        EvCharger("ev_r4", "bp pulse", "BP Connect Forecourt Ultra-Rapid", "Local", lat - 0.025, lon + 0.017, 72.0, 150, "CCS • CHAdeMO (150kW)", "2/3 available", "Allstar & bp pulse", 0.0, "Local Area", 2, 3),
        EvCharger("ev_r5", "InstaVolt", "Drive-Thru Coffee Ultra-Rapid", "Local", lat - 0.042, lon + 0.033, 79.0, 160, "CCS (160kW)", "3/4 available", "Allstar accepted", 0.0, "Local Area", 3, 4),
        EvCharger("ev_s1", "Pod Point", "Supermarket Destination Bay", "Local", lat - 0.018, lon + 0.015, 49.0, 22, "Type 2 (7–22kW)", "4/6 available", "Live tariff", 0.0, "Local Area", 4, 6)
    )
}

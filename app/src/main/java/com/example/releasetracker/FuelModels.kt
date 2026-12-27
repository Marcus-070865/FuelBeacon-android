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
    val distanceMiles: Double = 0.0
) {
    val acceptsAllstar: Boolean
        get() {
            val n = network.lowercase()
            return listOf(
                "allstar", "bp", "pulse", "allego", "gridserve", "osprey", "mfg",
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

    suspend fun fetchNearbyChargers(lat: Double, lon: Double, radiusMiles: Double, slowOnly: Boolean, speed: ChargerSpeed): List<EvCharger> = withContext(Dispatchers.IO) {
        val key = "${"%.2f".format(lat)}_${"%.2f".format(lon)}_$radiusMiles"
        val now = System.currentTimeMillis()
        val raw = cache[key]?.takeIf { now - it.first < 10 * 60 * 1000L }?.second ?: run {
            val ocmList = runCatching {
                val ocmBase = "https://api.openchargemap." + "io/v3/poi/"
                val ocmUrl = "$ocmBase?output=json&countrycode=GB&latitude=$lat&longitude=$lon&distance=$radiusMiles&distanceunit=Miles&maxresults=80&compact=true&verbose=false"
                val conn = (URL(ocmUrl).openConnection() as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 8000; setRequestProperty("User-Agent", "FuelBeacon-UK/1.1") }
                val arr = org.json.JSONArray(conn.inputStream.bufferedReader().use { it.readText() })
                val list = mutableListOf<EvCharger>()
                for (i in 0 until arr.length()) {
                    val item = arr.getJSONObject(i)
                    val addr = item.optJSONObject("AddressInfo") ?: continue
                    val opTitle = item.optJSONObject("OperatorInfo")?.optString("Title")?.takeIf { it.isNotBlank() } ?: "UK EV Point"
                    val conns = item.optJSONArray("Connections")
                    var maxKw = 7
                    val connLabels = mutableSetOf<String>()
                    if (conns != null) {
                        for (j in 0 until conns.length()) {
                            val cObj = conns.getJSONObject(j)
                            val kw = cObj.optDouble("PowerKW", 0.0).toInt()
                            if (kw > maxKw) maxKw = kw
                            val cType = cObj.optJSONObject("ConnectionType")?.optString("Title") ?: ""
                            if (cType.contains("CCS", true)) connLabels.add("CCS")
                            else if (cType.contains("CHAdeMO", true)) connLabels.add("CHAdeMO")
                            else if (cType.contains("Type 2", true)) connLabels.add("Type 2")
                        }
                    }
                    val usageCost = item.optString("UsageCost", "")
                    val parsedPence = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*p").find(usageCost)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: estimateNetworkPence(opTitle, maxKw)
                    val points = item.optInt("NumberOfPoints", 2).coerceAtLeast(1)
                    list.add(EvCharger("ocm_${item.optInt("ID", i)}", opTitle, addr.optString("Title", addr.optString("Town", "EV Charging Bay")), addr.optString("Postcode", ""), addr.optDouble("Latitude"), addr.optDouble("Longitude"), parsedPence, maxKw, if (connLabels.isEmpty()) "${maxKw}kW" else "${connLabels.joinToString(" • ")} (${maxKw}kW)", "$points bays • Open 24/7", if (usageCost.isNotBlank()) usageCost.take(28) else "Est. network tariff"))
                }
                list
            }.getOrElse { emptyList() }
            val effective = if (ocmList.isNotEmpty()) ocmList else sampleUkChargers(lat, lon)
            cache[key] = now to effective
            effective
        }
        raw.map { ch -> ch.copy(distanceMiles = FuelRepository.haversineMiles(lat, lon, ch.lat, ch.lon)) }
            .filter { ch -> ch.distanceMiles <= radiusMiles && if (slowOnly) ch.maxKw < 30 else (ch.maxKw >= 30 && (speed == ChargerSpeed.ALL || (speed == ChargerSpeed.ULTRA && ch.maxKw >= 150) || (speed == ChargerSpeed.RAPID && ch.maxKw in 30..149))) }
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
        EvCharger("ev_r1", "Tesla", "Supercharger Hub (Open to All)", "Local", lat + 0.014, lon - 0.012, 43.0, 250, "CCS (250kW)", "12 bays • Open 24/7", "Off-peak / Live tariff"),
        EvCharger("ev_r2", "Allego", "Retail & Leisure Park Hub", "Local", lat + 0.019, lon + 0.011, 59.0, 150, "CCS • Type 2 (150kW)", "4 bays • Open 24/7", "Allstar accepted"),
        EvCharger("ev_r3", "FOR EV", "Public Rapid Charging Bay", "Local", lat - 0.016, lon - 0.019, 64.0, 50, "CCS • CHAdeMO (50kW)", "2 bays • Open 24/7", "Allstar accepted"),
        EvCharger("ev_r4", "Wenea", "High Street Rapid Hub", "Local", lat + 0.024, lon - 0.021, 67.0, 100, "CCS (100kW)", "4 bays • Open 24/7", "Allstar accepted"),
        EvCharger("ev_r5", "GRIDSERVE", "Electric Highway Service Plaza", "Local", lat - 0.031, lon - 0.024, 69.0, 180, "CCS (180kW)", "6 bays • Open 24/7", "Allstar accepted"),
        EvCharger("ev_r6", "Moto Charge", "Motorway Services Rapid Hub", "Local", lat + 0.035, lon + 0.026, 69.0, 150, "CCS (150kW)", "6 bays • Open 24/7", "Allstar accepted"),
        EvCharger("ev_r7", "bp pulse", "BP Connect Forecourt Ultra-Rapid", "Local", lat - 0.025, lon + 0.017, 72.0, 150, "CCS • CHAdeMO (150kW)", "4 bays • Open 24/7", "Allstar accepted"),
        EvCharger("ev_r8", "Applegreen Fast Charge", "Service Area Ultra-Rapid", "Local", lat + 0.029, lon - 0.032, 73.0, 180, "CCS (180kW)", "4 bays • Open 24/7", "Allstar accepted"),
        EvCharger("ev_r9", "IONITY", "High-Power Corridor Plaza", "Local", lat - 0.038, lon - 0.015, 74.0, 350, "CCS (350kW)", "6 bays • Open 24/7", "Live tariff"),
        EvCharger("ev_r10", "Fastned", "Solar Canopy Ultra-Rapid Hub", "Local", lat + 0.041, lon + 0.018, 74.0, 300, "CCS (300kW)", "6 bays • Open 24/7", "Allstar accepted"),
        EvCharger("ev_r11", "MFG EV Power", "Forecourt Ultra-Rapid Hub", "Local", lat + 0.038, lon - 0.029, 75.0, 150, "CCS (150kW)", "4 bays • Open 24/7", "Allstar accepted"),
        EvCharger("ev_r12", "Be.EV", "Community Ultra-Rapid Hub", "Local", lat - 0.022, lon + 0.031, 75.0, 150, "CCS (150kW)", "4 bays • Open 24/7", "Allstar accepted"),
        EvCharger("ev_r13", "evyve", "Pub & Retail Rapid Charger", "Local", lat + 0.027, lon + 0.029, 76.0, 75, "CCS (75kW)", "2 bays • Open 24/7", "Allstar accepted"),
        EvCharger("ev_r14", "Source EV", "Urban Ultra-Rapid Hub", "Local", lat - 0.033, lon + 0.022, 76.0, 150, "CCS (150kW)", "4 bays • Open 24/7", "Allstar accepted"),
        EvCharger("ev_r15", "Osprey Charging", "Retail Park Rapid Hub", "Local", lat + 0.031, lon - 0.018, 77.0, 150, "CCS (150kW)", "4 bays • Open 24/7", "Allstar accepted"),
        EvCharger("ev_r16", "PoGo Charge", "Commercial Rapid Point", "Local", lat - 0.028, lon - 0.034, 77.0, 100, "CCS (100kW)", "2 bays • Open 24/7", "Allstar accepted"),
        EvCharger("ev_r17", "Shell Recharge", "Shell Forecourt Ultra-Rapid", "Local", lat + 0.044, lon - 0.014, 78.0, 175, "CCS • CHAdeMO (175kW)", "4 bays • Open 24/7", "Allstar accepted"),
        EvCharger("ev_r18", "InstaVolt", "Drive-Thru Coffee Ultra-Rapid", "Local", lat - 0.042, lon + 0.033, 79.0, 160, "CCS (160kW)", "4 bays • Open 24/7", "Allstar accepted"),
        EvCharger("ev_s1", "ChargePlace Scotland", "Public Town Car Park AC", "Local", lat + 0.012, lon + 0.009, 42.0, 22, "Type 2 (22kW)", "4 bays • Open 24/7", "Public tariff"),
        EvCharger("ev_s2", "char.gy", "Residential Street Lamppost", "Local", lat - 0.011, lon - 0.008, 44.0, 7, "Type 2 (7kW)", "On-street • Night Saver 44p", "Night Saver 44p/kWh"),
        EvCharger("ev_s3", "Pod Point", "Supermarket Destination Bay", "Local", lat - 0.018, lon + 0.015, 49.0, 22, "Type 2 (7–22kW)", "6 bays • Store hours", "Live tariff"),
        EvCharger("ev_s4", "Connected Kerb", "On-Street Bollard Charger", "Local", lat + 0.017, lon - 0.016, 52.0, 7, "Type 2 (7kW)", "4 bays • Open 24/7", "Allstar accepted"),
        EvCharger("ev_s5", "Arnold Clark Charge", "Branch Destination Charger", "Local", lat - 0.021, lon + 0.020, 55.0, 22, "Type 2 (22kW)", "4 bays • Branch hours", "Destination tariff")
    )
}

package com.example.releasetracker

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class HomeEvTariff(
    val id: String,
    val supplier: String,
    val tariffName: String,
    val offPeakPence: Double,
    val dayRatePence: Double,
    val windowText: String,
    val isLiveApi: Boolean = false
)

data class HomeTariffFeed(
    val liveHeadline: String,
    val tariffs: List<HomeEvTariff>
)

object HomeTariffRepository {
    private fun dnoForPostcode(pc: String): Pair<String, String> {
        val p = pc.trim().uppercase().takeWhile { it.isLetter() }
        return when (p) {
            "NN", "LE", "NG", "DE", "LN" -> "B" to "East Midlands"
            "MK", "LU", "SG", "CB", "PE", "IP", "NR", "CO", "CM", "SS", "AL", "EN", "WD" -> "A" to "Eastern England"
            "NW", "N", "E", "SE", "SW", "W", "WC", "EC", "HA", "UB", "TW", "KT", "SM", "CR", "BR", "DA", "RM", "IG" -> "C" to "London"
            "B", "CV", "DY", "WS", "WV", "ST", "TF", "SY", "WR", "HR" -> "E" to "West Midlands"
            "M", "OL", "BL", "BB", "PR", "FY", "LA", "WA", "WN", "CW", "CH", "L", "SK" -> "G" to "North West"
            "LS", "BD", "HX", "HD", "WF", "S", "DN", "HU", "YO", "HG" -> "M" to "Yorkshire"
            "NE", "SR", "DH", "TS", "DL", "CA" -> "F" to "North East"
            "BS", "BA", "GL", "SN", "TA", "EX", "TQ", "PL", "TR", "DT", "BH" -> "L" to "South West"
            "OX", "RG", "SL", "HP", "SO", "PO", "GU", "BN", "RH", "TN", "ME", "CT" -> "H" to "Southern / SE"
            "CF", "SA", "NP", "LD", "LL" -> "K" to "South Wales"
            "G", "ML", "KA", "PA", "FK", "KY", "EH", "TD", "DG" -> "N" to "South Scotland"
            "AB", "DD", "PH", "IV", "KW" -> "P" to "North Scotland"
            else -> "B" to "East Midlands"
        }
    }

    suspend fun loadLiveTariffs(postcode: String = "NN1"): HomeTariffFeed = withContext(Dispatchers.IO) {
        val (dno, regionName) = dnoForPostcode(postcode)
        var agileCurrent: Double? = null
        var agileMin: Double? = null
        var agileMinTime = ""

        runCatching {
            val u = "https://api.octopus." + "energy/v1/products/AGILE-24-10-01/electricity-tariffs/E-1R-AGILE-24-10-01-$dno/standard-unit-rates/?page_size=24"
            val conn = (URL(u).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000; readTimeout = 6000
                setRequestProperty("User-Agent", "FuelBeacon-UK/1.4")
            }
            val arr = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).getJSONArray("results")
            var best = 999.0
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val p = obj.optDouble("value_inc_vat", 999.0)
                if (i == 0 && p < 500.0) agileCurrent = p
                if (p < best) {
                    best = p
                    val vf = obj.optString("valid_from", "")
                    agileMinTime = if (vf.length >= 16) vf.substring(11, 16) + " UTC" else "Tonight"
                }
            }
            if (best < 500.0) agileMin = best
        }

        val liveRate = agileCurrent ?: 8.4
        val bestNote = if (agileMin != null) " • Lowest: ${"%.1f".format(agileMin)}p ($agileMinTime)" else ""
        val headline = if (agileCurrent != null) {
            "⚡ Live Octopus Agile ($regionName): ${"%.1f".format(agileCurrent)}p/kWh now$bestNote"
        } else {
            "⚡ UK Home EV Tariffs ($regionName) • Public rapid avg ~70.0p/kWh"
        }

        val list = listOf(
            HomeEvTariff("eon_drive", "E.ON Next", "Next Drive Smart EV", 6.7, 24.5, "00:00 – 07:00 (7 hrs off-peak)"),
            HomeEvTariff("octo_agile", "Octopus Energy", "Agile Octopus ($regionName Live)", liveRate, 26.8, "Live half-hourly wholesale tracking", isLiveApi = true),
            HomeEvTariff("octo_igo", "Octopus Energy", "Intelligent Octopus Go", 7.0, 24.5, "23:30 – 05:30 + dynamic smart slots"),
            HomeEvTariff("ovo_charge", "OVO Energy", "Charge Anytime Add-On", 7.0, 24.5, "24/7 smart-scheduled EV charging"),
            HomeEvTariff("bg_driver", "British Gas", "Electric Driver v14", 7.9, 24.6, "00:00 – 05:00 overnight window"),
            HomeEvTariff("edf_go", "EDF Energy", "GoElectric Overnight", 8.0, 24.5, "00:00 – 05:00 zero-carbon off-peak"),
            HomeEvTariff("std_cap", "Ofgem Price Cap", "Standard Variable (Non-EV Tariff)", 24.5, 24.5, "All day flat rate (no EV discount)")
        ).sortedBy { it.offPeakPence }

        HomeTariffFeed(headline, list)
    }
}

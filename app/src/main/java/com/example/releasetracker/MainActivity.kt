
                var manualRelease by remember { mutableStateOf<AppReleaseInfo?>(null) }
                var checkingUpd by remember { mutableStateOf(false) }
                var installingUpd by remember { mutableStateOf(false) }
                IconButton(onClick = { if (!checkingUpd) { checkingUpd = true; scope.launch { val rel = AppUpdater.checkLatest(force = true); checkingUpd = false; if (rel != null) manualRelease = rel else android.widget.Toast.makeText(context, "No release found", android.widget.Toast.LENGTH_SHORT).show() } } }) { Icon(Icons.Default.SystemUpdate, contentDescription = "Check Updates", tint = Color(0xFF34D399)) }
                manualRelease?.let { info -> AlertDialog(onDismissRequest = { if (!installingUpd) manualRelease = null }, containerColor = Color(0xFF111827), title = { Text("FuelBeacon v${info.version}", fontWeight = FontWeight.Bold, color = Color.White) }, text = { Text(if (installingUpd) "Downloading..." else "Install latest build from GitHub Releases?", color = Color(0xFFCBD5E1)) }, confirmButton = { Button(enabled = !installingUpd, onClick = { installingUpd = true; scope.launch { runCatching { AppUpdater.downloadAndInstall(context, info.apkUrl) }; installingUpd = false; manualRelease = null } }) { Text("Install") } }, dismissButton = { TextButton(enabled = !installingUpd, onClick = { manualRelease = null }) { Text("Close") } }) }package com.example.releasetracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val initialSession = intent?.data?.getQueryParameter("session_id")
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF10B981),
                    secondary = Color(0xFFFACC15),
                    background = Color(0xFF090D16),
                    surface = Color(0xFF0F172A)
                )
            ) {
                FuelBeaconApp(initialSession)
            }
        }
    }
}

@SuppressLint("MissingPermission")
private fun getLastKnownGps(context: Context): Pair<Double, Double>? {
    val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
    for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
        val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull()
        if (loc != null) return loc.latitude to loc.longitude
    }
    return null
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun FuelBeaconApp(initialSessionId: String? = null) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    var appMode by remember { mutableIntStateOf(0) }
    var selectedFuel by remember { mutableStateOf(FuelType.E10) }
    var selectedSpeed by remember { mutableStateOf(ChargerSpeed.ALL) }
    var paymentFilter by remember { mutableIntStateOf(0) }
    var radiusMiles by remember { mutableDoubleStateOf(5.0) }
    var postcodeInput by remember { mutableStateOf("") }
    var locationLabel by remember { mutableStateOf("UK Local Area") }
    var coords by remember { mutableStateOf(52.3360 to -0.6580) }
    var stations by remember { mutableStateOf<List<FuelStation>>(emptyList()) }
    var chargers by remember { mutableStateOf<List<EvCharger>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var selectedTab by remember { mutableIntStateOf(0) }
    var savedIds by remember { mutableStateOf(SavedStationStore.load(context)) }
    var isPro by remember { mutableStateOf(TrialManager.hasProAccess(context)) }
    var lockedFeature by remember { mutableStateOf<String?>(null) }
    var bannerMsg by remember { mutableStateOf<String?>(null) }

    val locPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { perms ->
        val granted = perms[Manifest.permission.ACCESS_FINE_LOCATION] == true || perms[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            val gps = getLastKnownGps(context)
            if (gps != null) { coords = gps; locationLabel = "Current GPS Location" }
            else bannerMsg = "GPS fix unavailable — enter your UK postcode instead."
        }
    }

    LaunchedEffect(initialSessionId) {
        TrialManager.init(context)
        isPro = TrialManager.hasProAccess(context)
        if (!initialSessionId.isNullOrBlank() && !TrialManager.isUnlocked(context)) {
            val (_, msg) = TrialManager.verifySession(context, initialSessionId)
            isPro = TrialManager.hasProAccess(context)
            bannerMsg = msg
        }
    }

    fun requirePro(feature: String, action: () -> Unit) {
        if (TrialManager.hasProAccess(context)) action() else lockedFeature = feature
    }

    LaunchedEffect(coords, radiusMiles, selectedFuel, selectedSpeed, appMode) {
        isLoading = true
        if (appMode > 0) {
            chargers = EvRepository.fetchNearbyChargers(coords.first, coords.second, radiusMiles, appMode == 2, selectedSpeed)
        } else {
            stations = FuelRepository.fetchNearbyStations(coords.first, coords.second, radiusMiles, selectedFuel)
        }
        isLoading = false
    }

    val displayedStations = remember(stations, selectedTab, savedIds) {
        if (selectedTab == 1) stations.filter { savedIds.contains(it.id) } else stations
    }
    val displayedChargers = remember(chargers, selectedTab, savedIds, paymentFilter) {
        val base = if (selectedTab == 1) chargers.filter { savedIds.contains(it.id) } else chargers
        when (paymentFilter) {
            1 -> base.filter { it.acceptsAllstar }
            2 -> base.filter { it.acceptsBpPulse }
            else -> base
        }
    }
    val avgFuelPrice = remember(displayedStations, selectedFuel) {
        val prices = displayedStations.mapNotNull { it.priceFor(selectedFuel) }
        if (prices.isEmpty()) 0.0 else prices.average()
    }
    val avgEvPrice = remember(displayedChargers) {
        if (displayedChargers.isEmpty()) 0.0 else displayedChargers.map { it.pricePenceKwh }.average()
    }

    Scaffold(
        containerColor = Color(0xFF090D16),
        topBar = {
            Column(Modifier.background(Color(0xFF0F172A)).statusBarsPadding().padding(bottom = 6.dp)) {
                Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("FuelBeacon", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold, color = Color(0xFF10B981), modifier = Modifier.combinedClickable(onClick = {}, onLongClick = { lockedFeature = "Owner Unlock" }))
                        Spacer(Modifier.width(8.dp))
                        Surface(color = Color(0xFF1E293B), shape = RoundedCornerShape(6.dp)) {
                            Text(when (appMode) { 1 -> "RAPID EV"; 2 -> "STREET EV"; else -> "UK PUMPS" }, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall, color = Color(0xFFFACC15))
                        }
                        if (isPro) {
                            Spacer(Modifier.width(6.dp))
                            Surface(color = Color(0xFF065F46), shape = RoundedCornerShape(6.dp)) {
                                Text("PRO", modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFF34D399))
                            }
                        }
                    }
                    IconButton(onClick = { requirePro("1-Tap GPS Location") {
                        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                        if (hasFine || hasCoarse) {
                            val gps = getLastKnownGps(context)
                            if (gps != null) { coords = gps; locationLabel = "Current GPS Location" }
                            else bannerMsg = "GPS fix unavailable — enter your UK postcode."
                        } else {
                            locPermLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                        }
                    } }) { Icon(Icons.Default.MyLocation, contentDescription = "Use GPS Location", tint = Color(0xFF38BDF8)) }
                }

                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item { FilterChip(selected = appMode == 0, onClick = { appMode = 0 }, label = { Text("⛽ Fuel") }) }
                    item { FilterChip(selected = appMode == 1, onClick = { appMode = 1 }, label = { Text("⚡ Rapid EV") }) }
                    item { FilterChip(selected = appMode == 2, onClick = { appMode = 2 }, label = { Text("🔌 <30kW EV") }) }
                    item { FilterChip(selected = appMode == 3, onClick = { appMode = 3 }, label = { Text("🏠 Home EV") }) }
                }

                AutoUpdateBanner()
                var postcodeFocused by remember { mutableStateOf(false) }
                Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = postcodeInput,
                        onValueChange = { postcodeInput = it.uppercase() },
                        placeholder = if (!postcodeFocused) { { Text("Enter UK postcode (e.g. NN1, MK1)", maxLines = 1) } } else null,
                        singleLine = true,
                        trailingIcon = {
                            if (postcodeInput.isNotEmpty()) {
                                IconButton(onClick = { postcodeInput = "" }) {
                                    Icon(Icons.Default.Clear, contentDescription = "Clear postcode", tint = Color(0xFF94A3B8))
                                }
                            }
                        },
                        modifier = Modifier.weight(1f).onFocusChanged { postcodeFocused = it.isFocused }
                    )
                    Button(onClick = {
                        focusManager.clearFocus()
                        scope.launch {
                            val res = FuelRepository.geocodeUkPostcode(postcodeInput)
                            if (res != null) { coords = res; locationLabel = postcodeInput.trim().uppercase() }
                            else bannerMsg = "Postcode not found — try a valid UK postcode (e.g. NW1, MK1, LU1, OX1, GU1, NE1)."
                        }
                    }) { Text("Check") }
                }

                val chipColors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = Color(0xFF065F46),
                    selectedLabelColor = Color(0xFF34D399)
                )
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (appMode > 0) {
                        item {
                            FilterChip(selected = paymentFilter == 0, onClick = { paymentFilter = 0 }, colors = chipColors, label = { Text("🌐 All Payments", fontWeight = if (paymentFilter == 0) FontWeight.Bold else FontWeight.Normal) })
                        }
                        item {
                            FilterChip(selected = paymentFilter == 1, onClick = { paymentFilter = 1 }, colors = chipColors, label = { Text("💳 Allstar", fontWeight = if (paymentFilter == 1) FontWeight.Bold else FontWeight.Normal) })
                        }
                        item {
                            FilterChip(selected = paymentFilter == 2, onClick = { paymentFilter = 2 }, colors = chipColors, label = { Text("🟢 bp pulse", fontWeight = if (paymentFilter == 2) FontWeight.Bold else FontWeight.Normal) })
                        }
                        if (appMode == 1) {
                            items(ChargerSpeed.entries) { sp ->
                                FilterChip(selected = selectedSpeed == sp, onClick = { selectedSpeed = sp }, label = { Text(sp.label) })
                            }
                        }
                    } else {
                        items(FuelType.entries) { ft ->
                            FilterChip(selected = selectedFuel == ft, onClick = { selectedFuel = ft }, label = { Text(ft.label) })
                        }
                    }
                }

                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("📍 $locationLabel • Lowest First", style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(3.0, 5.0, 15.0).forEach { r ->
                            FilterChip(
                                selected = radiusMiles == r,
                                onClick = { radiusMiles = r },
                                modifier = Modifier.weight(1f),
                                label = { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Text("${r.toInt()}m", maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelSmall) } }
                            )
                        }
                    }
                }
            }
        },
        bottomBar = {
            NavigationBar(containerColor = Color(0xFF0F172A)) {
                NavigationBarItem(selected = selectedTab == 0, onClick = { selectedTab = 0 }, icon = { Icon(if (appMode > 0) Icons.Default.EvStation else Icons.Default.LocalGasStation, contentDescription = "Cheapest Nearby") }, label = { Text("Cheapest Nearby") })
                NavigationBarItem(selected = selectedTab == 1, onClick = { requirePro("Saved Stations") { selectedTab = 1 } }, icon = { Icon(Icons.Default.Star, contentDescription = "Saved") }, label = { Text("Saved (${savedIds.size})") })
            }
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            val isEmpty = when (appMode) { 3 -> false; 1, 2 -> displayedChargers.isEmpty(); else -> displayedStations.isEmpty() }
            when {
                isLoading -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color(0xFF10B981))
                isEmpty -> Text(
                    if (selectedTab == 1) "Tap the star on any station or charger to save it here." else "None found within ${radiusMiles.toInt()} miles.",
                    Modifier.align(Alignment.Center).padding(24.dp), color = Color.LightGray, textAlign = TextAlign.Center
                )
                appMode == 3 -> {
                    var homeFeed by remember { mutableStateOf<HomeTariffFeed?>(null) }
                    LaunchedEffect(locationLabel) { homeFeed = HomeTariffRepository.loadLiveTariffs(locationLabel) }
                    val feed = homeFeed
                    if (feed == null) {
                        CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color(0xFF10B981))
                    } else {
                        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            item {
                                Surface(color = Color(0xFF0B192C), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                                    Text(feed.liveHeadline, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = Color(0xFF38BDF8))
                                }
                            }
                            items(feed.tariffs, key = { it.id }) { t ->
                                val cost40Kwh = (t.offPeakPence * 40.0) / 100.0
                                val rapidSavings = ((70.0 - t.offPeakPence) * 40.0) / 100.0
                                val extraVsSmart = ((t.offPeakPence - 7.0) * 40.0) / 100.0
                                Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF111827)), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                            Column(Modifier.weight(1f)) {
                                                Text("${t.supplier} — ${t.tariffName}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Color.White)
                                                Text("${t.windowText} • Day rate: ${"%.1f".format(t.dayRatePence)}p/kWh", style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                                Text("🔋 Full 40kWh Home Charge: £${"%.2f".format(cost40Kwh)}", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = Color(0xFFE2E8F0))
                                            }
                                            Surface(color = if (t.offPeakPence <= 10.0) Color(0xFF065F46) else Color(0xFF7F1D1D), shape = RoundedCornerShape(8.dp)) {
                                                Text("${"%.1f".format(t.offPeakPence)}p/kWh", modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = if (t.offPeakPence <= 10.0) Color(0xFF34D399) else Color(0xFFFCA5A5))
                                            }
                                        }
                                        if (extraVsSmart >= 1.0) {
                                            Text("💸 Costs ~£${"%.2f".format(extraVsSmart)} MORE per 40kWh vs smart EV tariff", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = Color(0xFFF87171))
                                        } else {
                                            Text("💰 Saves ~£${"%.2f".format(rapidSavings)} per 40kWh vs public rapid charger", style = MaterialTheme.typography.labelSmall, color = Color(0xFFFACC15))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                appMode > 0 -> LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(displayedChargers, key = { it.id }) { ch ->
                        val savings40Kwh = ((avgEvPrice - ch.pricePenceKwh) * 0.40).coerceAtLeast(0.0)
                        val isSaved = savedIds.contains(ch.id)
                        val (badgeBg, badgeText) = evBrandBadge(ch.network)
                        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF111827)), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    EvNetworkLogo(network = ch.network, fallbackBg = badgeBg, fallbackText = badgeText)
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text("${ch.network} — ${ch.name}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Color.White)
                                        Text("${if (ch.acceptsAllstar) "💳 Allstar • " else ""}${ch.connectors} • ${if (ch.locality.isNotBlank()) "${ch.locality} • " else ""}${"%.1f".format(ch.distanceMiles)} mi", style = MaterialTheme.typography.labelSmall, color = if (ch.acceptsAllstar) Color(0xFF34D399) else Color(0xFF94A3B8))
                                        val availColor = when { ch.baysAvailable <= 0 -> Color(0xFFF87171); ch.baysAvailable == 1 -> Color(0xFFFACC15); else -> Color(0xFF34D399) }
                                        val availDot = when { ch.baysAvailable <= 0 -> "🔴"; ch.baysAvailable == 1 -> "🟡"; else -> "🟢" }
                                        Text("$availDot ${ch.baysAvailable}/${ch.baysTotal} available", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = availColor)
                                    }
                                    Surface(color = Color(0xFF065F46), shape = RoundedCornerShape(8.dp)) {
                                        Text("%.0fp/kWh".format(ch.pricePenceKwh), modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold, color = Color(0xFF38BDF8))
                                    }
                                }
                                if (savings40Kwh >= 0.50) {
                                    Text("⚡ Saves ~£${"%.2f".format(savings40Kwh)} on a 40kWh charge vs local avg", style = MaterialTheme.typography.labelSmall, color = Color(0xFFFACC15))
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(onClick = { requirePro("Saved Stations") { savedIds = SavedStationStore.toggle(context, ch.id) } }) {
                                        Icon(if (isSaved) Icons.Default.Star else Icons.Outlined.StarBorder, contentDescription = "Save charger", tint = if (isSaved) Color(0xFFFACC15) else Color.LightGray)
                                    }
                                    TextButton(onClick = { requirePro("1-Tap Turn-by-Turn Navigation") { EvRepository.openNavigation(context, ch) } }) {
                                        Icon(Icons.Default.Navigation, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Navigate", style = MaterialTheme.typography.labelSmall)
                                    }
                                    TextButton(onClick = { requirePro("Share EV Rates") { EvRepository.shareCharger(context, ch) } }) {
                                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Share", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                }
                else -> LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(displayedStations, key = { it.id }) { st ->
                        val price = st.priceFor(selectedFuel) ?: 0.0
                        val savings50L = (avgFuelPrice - price) * 0.50
                        val isSaved = savedIds.contains(st.id)
                        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF111827)), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text("${st.brand} — ${st.name}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Color.White)
                                        Text("${st.postcode} • ${"%.1f".format(st.distanceMiles)} miles away • ${st.updatedAt}", style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                        val e10Str = st.prices["E10"]?.let { "${"%.1f".format(it)}p" } ?: "—"
                                        val b7Str = st.prices["B7"]?.let { "${"%.1f".format(it)}p" } ?: "—"
                                        Text("⛽ Petrol (E10): $e10Str", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = Color(0xFFE2E8F0))
                                        Text("🛢️ Diesel (B7): $b7Str", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = Color(0xFFCBD5E1))
                                    }
                                    Surface(color = Color(0xFF065F46), shape = RoundedCornerShape(8.dp)) {
                                        Text("%.1fp".format(price), modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold, color = Color(0xFF34D399))
                                    }
                                }
                                if (savings50L >= 0.50) {
                                    Text("💰 Saves ~£${"%.2f".format(savings50L)} on a 50L tank vs local avg", style = MaterialTheme.typography.labelSmall, color = Color(0xFFFACC15))
                                } else if (savings50L <= -0.05) {
                                    Text("💸 Costs ~£${"%.2f".format(-savings50L)} MORE on a 50L tank vs local avg", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = Color(0xFFF87171))
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(onClick = { requirePro("Saved Stations") { savedIds = SavedStationStore.toggle(context, st.id) } }) {
                                        Icon(if (isSaved) Icons.Default.Star else Icons.Outlined.StarBorder, contentDescription = "Save station", tint = if (isSaved) Color(0xFFFACC15) else Color.LightGray)
                                    }
                                    TextButton(onClick = { requirePro("1-Tap Turn-by-Turn Navigation") { FuelRepository.openNavigation(context, st) } }) {
                                        Icon(Icons.Default.Navigation, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Navigate", style = MaterialTheme.typography.labelSmall)
                                    }
                                    TextButton(onClick = { requirePro("Share Fuel Prices") { FuelRepository.shareStation(context, st, selectedFuel) } }) {
                                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Share", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    bannerMsg?.let { msg -> AlertDialog(onDismissRequest = { bannerMsg = null }, title = { Text("FuelBeacon") }, text = { Text(msg) }, confirmButton = { TextButton(onClick = { bannerMsg = null }) { Text("OK") } }) }
    lockedFeature?.let { feat -> ProUnlockDialog(featureName = feat, onUnlocked = { isPro = true }, onDismiss = { lockedFeature = null }) }
}

private fun evBrandBadge(network: String): Pair<Color, String> {
    val n = network.lowercase()
    return when {
        "tesla" in n -> Color(0xFFDC2626) to "T"
        "gridserve" in n -> Color(0xFF059669) to "GS"
        "instavolt" in n -> Color(0xFFE11D48) to "IV"
        "bp" in n || "pulse" in n -> Color(0xFF16A34A) to "bp"
        "osprey" in n -> Color(0xFF0284C7) to "OS"
        "shell" in n -> Color(0xFFD97706) to "SH"
        "ionity" in n -> Color(0xFF7C3AED) to "IO"
        "fastned" in n -> Color(0xFFF59E0B) to "FN"
        "allego" in n -> Color(0xFF0891B2) to "AL"
        "pod" in n -> Color(0xFF10B981) to "POD"
        "char.gy" in n || "chargy" in n -> Color(0xFF65A30D) to "CG"
        "connected kerb" in n -> Color(0xFF0D9488) to "CK"
        "chargeplace" in n || "scotland" in n -> Color(0xFF1D4ED8) to "CPS"
        "arnold clark" in n -> Color(0xFFCA8A04) to "AC"
        "mfg" in n -> Color(0xFF2563EB) to "MFG"
        "be.ev" in n || "beev" in n -> Color(0xFFDB2777) to "BE"
        "pogo" in n -> Color(0xFF9333EA) to "PG"
        "applegreen" in n -> Color(0xFF15803D) to "AG"
        "moto" in n -> Color(0xFF0369A1) to "MT"
        "for ev" in n || "forev" in n -> Color(0xFF047857) to "4EV"
        "wenea" in n -> Color(0xFF0E7490) to "WN"
        "evyve" in n -> Color(0xFFEA580C) to "EV"
        "source" in n -> Color(0xFF4F46E5) to "SRC"
        else -> Color(0xFF334155) to "⚡"
    }
}

@Composable
private fun EvNetworkLogo(network: String, fallbackBg: Color, fallbackText: String) {
    val n = network.lowercase()
    when {
        "tesla" in n -> {
            Surface(color = Color(0xFFDC2626), shape = androidx.compose.foundation.shape.CircleShape, modifier = Modifier.size(42.dp)) {
                androidx.compose.foundation.Canvas(Modifier.fillMaxSize().padding(9.dp)) {
                    val w = size.width; val h = size.height
                    val p = androidx.compose.ui.graphics.Path().apply {
                        moveTo(w * 0.12f, h * 0.18f)
                        quadraticBezierTo(w * 0.50f, h * 0.04f, w * 0.88f, h * 0.18f)
                        lineTo(w * 0.82f, h * 0.30f)
                        quadraticBezierTo(w * 0.50f, h * 0.18f, w * 0.18f, h * 0.30f)
                        close()
                        moveTo(w * 0.42f, h * 0.28f)
                        lineTo(w * 0.58f, h * 0.28f)
                        lineTo(w * 0.50f, h * 0.92f)
                        close()
                    }
                    drawPath(p, color = Color.White)
                }
            }
        }
        "bp" in n || "pulse" in n -> {
            Surface(color = Color(0xFF064E3B), shape = androidx.compose.foundation.shape.CircleShape, modifier = Modifier.size(42.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    androidx.compose.foundation.Canvas(Modifier.fillMaxSize().padding(4.dp)) {
                        val c = center; val r = size.minDimension / 2f
                        drawCircle(color = Color(0xFF16A34A), radius = r)
                        drawCircle(color = Color(0xFFFACC15), radius = r * 0.68f)
                        drawCircle(color = Color(0xFFFEF08A), radius = r * 0.42f)
                    }
                    Text("bp", color = Color(0xFF064E3B), fontWeight = FontWeight.Black, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        else -> {
            Surface(color = fallbackBg, shape = androidx.compose.foundation.shape.CircleShape, modifier = Modifier.size(42.dp)) {
                Box(contentAlignment = Alignment.Center) { Text(fallbackText, color = Color.White, fontWeight = FontWeight.ExtraBold, style = MaterialTheme.typography.labelMedium) }
            }
        }
    }
}

package com.example.releasetracker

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
    val scope = rememberCoroutineScope()
    var selectedFuel by remember { mutableStateOf(FuelType.E10) }
    var radiusMiles by remember { mutableDoubleStateOf(10.0) }
    var postcodeInput by remember { mutableStateOf("") }
    var locationLabel by remember { mutableStateOf("UK Local Area") }
    var coords by remember { mutableStateOf(52.3360 to -0.6580) }
    var stations by remember { mutableStateOf<List<FuelStation>>(emptyList()) }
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

    LaunchedEffect(coords, radiusMiles, selectedFuel) {
        isLoading = true
        stations = FuelRepository.fetchNearbyStations(coords.first, coords.second, radiusMiles, selectedFuel)
        isLoading = false
    }

    val displayedStations = remember(stations, selectedTab, savedIds) {
        if (selectedTab == 1) stations.filter { savedIds.contains(it.id) } else stations
    }
    val avgPrice = remember(displayedStations, selectedFuel) {
        val prices = displayedStations.mapNotNull { it.priceFor(selectedFuel) }
        if (prices.isEmpty()) 0.0 else prices.average()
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
                            Text("UK PUMPS", modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall, color = Color(0xFFFACC15))
                        }
                        if (isPro) {
                            Spacer(Modifier.width(6.dp))
                            Surface(color = Color(0xFF065F46), shape = RoundedCornerShape(6.dp)) {
                                Text("PRO", modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFF34D399))
                            }
                        }
                    }
                    IconButton(onClick = {
                        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                        if (hasFine || hasCoarse) {
                            val gps = getLastKnownGps(context)
                            if (gps != null) { coords = gps; locationLabel = "Current GPS Location" }
                            else bannerMsg = "GPS fix unavailable — enter your UK postcode."
                        } else {
                            locPermLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                        }
                    }) { Icon(Icons.Default.MyLocation, contentDescription = "Use GPS Location", tint = Color(0xFF38BDF8)) }
                }
                Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = postcodeInput, onValueChange = { postcodeInput = it.uppercase() }, placeholder = { Text("UK postcode (e.g. NW1, MK1, LU1, OX1, GU1, NE1)") }, singleLine = true, modifier = Modifier.weight(1f))
                    Button(onClick = {
                        scope.launch {
                            val res = FuelRepository.geocodeUkPostcode(postcodeInput)
                            if (res != null) { coords = res; locationLabel = postcodeInput.trim().uppercase() }
                            else bannerMsg = "Postcode not found — try a valid UK postcode (e.g. NW1, MK1, LU1, OX1, GU1, NE1)."
                        }
                    }) { Text("Check") }
                }
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(FuelType.entries) { ft ->
                        FilterChip(selected = selectedFuel == ft, onClick = { selectedFuel = ft }, label = { Text(ft.label) })
                    }
                }
                Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("📍 $locationLabel • Lowest First", style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(3.0, 5.0, 10.0, 20.0).forEach { r ->
                            FilterChip(selected = radiusMiles == r, onClick = { radiusMiles = r }, label = { Text("${r.toInt()}mi", style = MaterialTheme.typography.labelSmall) })
                        }
                    }
                }
            }
        },
        bottomBar = {
            NavigationBar(containerColor = Color(0xFF0F172A)) {
                NavigationBarItem(selected = selectedTab == 0, onClick = { selectedTab = 0 }, icon = { Icon(Icons.Default.LocalGasStation, contentDescription = "Cheapest Nearby") }, label = { Text("Cheapest Nearby") })
                NavigationBarItem(selected = selectedTab == 1, onClick = { requirePro("Saved Stations") { selectedTab = 1 } }, icon = { Icon(Icons.Default.Star, contentDescription = "Saved Stations") }, label = { Text("Saved (${savedIds.size})") })
            }
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                isLoading -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color(0xFF10B981))
                displayedStations.isEmpty() -> Text(
                    if (selectedTab == 1) "Tap the star on any petrol station to save it here." else "No stations found within ${radiusMiles.toInt()} miles.",
                    Modifier.align(Alignment.Center).padding(24.dp), color = Color.LightGray, textAlign = TextAlign.Center
                )
                else -> LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(displayedStations, key = { it.id }) { st ->
                        val price = st.priceFor(selectedFuel) ?: 0.0
                        val savings50L = ((avgPrice - price) * 0.50).coerceAtLeast(0.0)
                        val isSaved = savedIds.contains(st.id)
                        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF111827)), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text("${st.brand} — ${st.name}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Color.White)
                                        Text("${st.postcode} • ${"%.1f".format(st.distanceMiles)} miles away • ${st.updatedAt}", style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                    }
                                    Surface(color = Color(0xFF065F46), shape = RoundedCornerShape(8.dp)) {
                                        Text("%.1fp".format(price), modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold, color = Color(0xFF34D399))
                                    }
                                }
                                if (savings50L >= 0.50) {
                                    Text("💰 Saves ~£${"%.2f".format(savings50L)} on a 50L tank vs local avg", style = MaterialTheme.typography.labelSmall, color = Color(0xFFFACC15))
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(onClick = { requirePro("Saved Stations") { savedIds = SavedStationStore.toggle(context, st.id) } }) {
                                        Icon(if (isSaved) Icons.Default.Star else Icons.Outlined.StarBorder, contentDescription = "Save station", tint = if (isSaved) Color(0xFFFACC15) else Color.LightGray)
                                    }
                                    TextButton(onClick = { FuelRepository.openNavigation(context, st) }) {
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
    bannerMsg?.let { msg ->
        AlertDialog(onDismissRequest = { bannerMsg = null }, title = { Text("FuelBeacon") }, text = { Text(msg) }, confirmButton = { TextButton(onClick = { bannerMsg = null }) { Text("OK") } })
    }
    lockedFeature?.let { feat ->
        ProUnlockDialog(featureName = feat, onUnlocked = { isPro = true }, onDismiss = { lockedFeature = null })
    }
}

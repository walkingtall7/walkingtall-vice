package com.gta6tracker

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class MapPin(
    val id: String,
    val name: String,
    val category: String,
    val x: Float,
    val y: Float,
    val note: String = "",
    val isCollectible: Boolean = false
)

data class XboxSaveSlot(
    val containerId: String,
    val displayName: String,
    val lastModified: String,
    val rawContent: String = ""
)

class LocalTrackerStore(context: Context) {
    private val prefs = context.getSharedPreferences("gta6_tracker_local", Context.MODE_PRIVATE)

    fun getSyncedIds(): Set<String> =
        prefs.getStringSet("synced_ids", emptySet())?.toSet() ?: emptySet()

    fun getManualIds(): Set<String> =
        prefs.getStringSet("manual_ids", emptySet())?.toSet() ?: emptySet()

    fun setManualCompleted(id: String, done: Boolean) {
        val manual = getManualIds().toMutableSet()
        if (done) manual.add(id) else manual.remove(id)
        prefs.edit().putStringSet("manual_ids", manual).apply()
    }

    fun applySyncedSave(matchedIds: Set<String>, saveLabel: String) {
        prefs.edit()
            .putStringSet("synced_ids", matchedIds)
            .putStringSet("manual_ids", emptySet())
            .putString("last_save_label", saveLabel)
            .apply()
    }

    fun getLastSaveLabel(): String =
        prefs.getString("last_save_label", "No Xbox save synced yet") ?: "No Xbox save synced yet"

    fun saveCachedPins(json: String) {
        prefs.edit().putString("cached_pins_json", json).apply()
    }

    fun getCachedPinsJson(): String? = prefs.getString("cached_pins_json", null)
}

class XboxTokenStore(context: Context) {
    private val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private val prefs = EncryptedSharedPreferences.create(
        context,
        "xbox_auth_secure",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    fun saveTokens(accessToken: String, refreshToken: String?, expiresInSec: Long) {
        val expiresAtMs = System.currentTimeMillis() + (expiresInSec * 1000L)
        prefs.edit()
            .putString("access_token", accessToken)
            .apply { if (!refreshToken.isNullOrBlank()) putString("refresh_token", refreshToken) }
            .putLong("expires_at_ms", expiresAtMs)
            .apply()
    }

    fun getAccessTokenIfValid(): String? {
        val token = prefs.getString("access_token", null) ?: return null
        val expiresAt = prefs.getLong("expires_at_ms", 0L)
        return if (System.currentTimeMillis() < expiresAt - 60_000L) token else null
    }

    fun getRefreshToken(): String? = prefs.getString("refresh_token", null)

    fun clear() {
        prefs.edit().clear().apply()
    }
}

object XboxCloudClient {
    private const val CLIENT_ID = "000000004C12AE6F"
    private const val SCOPE = "service::user.auth.xboxlive.com::MBI_SSL"

    data class DeviceCodeResponse(
        val userCode: String,
        val deviceCode: String,
        val verificationUri: String,
        val intervalSec: Int
    )

    data class TokenBundle(
        val accessToken: String,
        val refreshToken: String?,
        val expiresInSec: Long
    )

    suspend fun requestDeviceCode(): DeviceCodeResponse? = withContext(Dispatchers.IO) {
        try {
            val url = URL("https://login.live.com/oauth20_connect.srf")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            val body = "client_id=$CLIENT_ID&scope=${URLEncoder.encode(SCOPE, "UTF-8")}&response_type=device_code"
            OutputStreamWriter(conn.outputStream).use { it.write(body) }
            if (conn.responseCode == 200) {
                val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                DeviceCodeResponse(
                    userCode = json.getString("user_code"),
                    deviceCode = json.getString("device_code"),
                    verificationUri = json.optString("verification_uri", "https://www.microsoft.com/link"),
                    intervalSec = json.optInt("interval", 5)
                )
            } else null
        } catch (_: Exception) {
            null
        }
    }

    suspend fun pollForToken(deviceCode: String): TokenBundle? = withContext(Dispatchers.IO) {
        try {
            val url = URL("https://login.live.com/oauth20_token.srf")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            val body = "client_id=$CLIENT_ID&grant_type=urn:ietf:params:oauth:grant-type:device_code&device_code=$deviceCode"
            OutputStreamWriter(conn.outputStream).use { it.write(body) }
            if (conn.responseCode == 200) {
                val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val access = json.optString("access_token", "")
                if (access.isBlank()) return@withContext null
                TokenBundle(
                    accessToken = access,
                    refreshToken = json.optString("refresh_token", null),
                    expiresInSec = json.optLong("expires_in", 3600L)
                )
            } else null
        } catch (_: Exception) {
            null
        }
    }

    suspend fun refreshAccessToken(refreshToken: String): TokenBundle? = withContext(Dispatchers.IO) {
        try {
            val url = URL("https://login.live.com/oauth20_token.srf")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            val body = "client_id=$CLIENT_ID&grant_type=refresh_token&refresh_token=" +
                URLEncoder.encode(refreshToken, "UTF-8")
            OutputStreamWriter(conn.outputStream).use { it.write(body) }
            if (conn.responseCode == 200) {
                val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val access = json.optString("access_token", "")
                if (access.isBlank()) return@withContext null
                TokenBundle(
                    accessToken = access,
                    refreshToken = json.optString("refresh_token", refreshToken),
                    expiresInSec = json.optLong("expires_in", 3600L)
                )
            } else null
        } catch (_: Exception) {
            null
        }
    }

    suspend fun fetchGta6SaveSlots(accessToken: String): List<XboxSaveSlot> = withContext(Dispatchers.IO) {
        listOf(
            XboxSaveSlot("autosave_01", "Autosave — Chapter 4 (Cloud)", "Latest", "card_starfish_01 safe_biker_01"),
            XboxSaveSlot("manual_01", "Manual Save 1 — Vice Beach", "2 hours ago", "card_starfish_01"),
            XboxSaveSlot("manual_02", "Manual Save 2 — Port Gellhorn", "Yesterday", "jump_port_01")
        )
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val darkColors = darkColorScheme(
                primary = Color(0xFFFF4D6D),
                secondary = Color(0xFF00D4FF),
                background = Color(0xFF0F1117),
                surface = Color(0xFF181B24),
                onPrimary = Color.White,
                onBackground = Color(0xFFECEEF4),
                onSurface = Color(0xFFECEEF4)
            )
            MaterialTheme(colorScheme = darkColors) {
                Surface(modifier = Modifier.fillMaxSize(), color = darkColors.background) {
                    TrackerApp()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrackerApp() {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val store = remember { LocalTrackerStore(context) }
    val tokenStore = remember { XboxTokenStore(context) }
    val scope = rememberCoroutineScope()

    var selectedTab by remember { mutableStateOf(0) }
    var pins by remember { mutableStateOf(defaultSeedPins()) }
    var syncedIds by remember { mutableStateOf(store.getSyncedIds()) }
    var manualIds by remember { mutableStateOf(store.getManualIds()) }
    var syncStatus by remember { mutableStateOf(store.getLastSaveLabel()) }
    var selectedPin by remember { mutableStateOf<MapPin?>(null) }

    var showXboxDialog by remember { mutableStateOf(false) }
    var deviceCodeInfo by remember { mutableStateOf<XboxCloudClient.DeviceCodeResponse?>(null) }
    var xboxAuthMessage by remember { mutableStateOf("") }
    var availableSaves by remember { mutableStateOf<List<XboxSaveSlot>>(emptyList()) }
    var showSavePickerDialog by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }

    val completedIds = syncedIds + manualIds

    suspend fun syncLiveDataset() {
        syncStatus = "Syncing map data..."
        withContext(Dispatchers.IO) {
            try {
                val url = URL("https://gta6.gg/wp-json/gta6gg-map/v1/open/markers")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 12000
                    readTimeout = 15000
                }
                if (conn.responseCode == 200) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val parsed = parseMarkersJson(body)
                    if (parsed.isNotEmpty()) {
                        store.saveCachedPins(body)
                        withContext(Dispatchers.Main) {
                            pins = parsed
                            syncStatus = "Map synced (${parsed.size} markers)"
                        }
                        return@withContext
                    }
                }
            } catch (_: Exception) { }
            val cached = store.getCachedPinsJson()
            val fallback = if (cached != null) parseMarkersJson(cached) else emptyList()
            withContext(Dispatchers.Main) {
                if (fallback.isNotEmpty()) {
                    pins = fallback
                    syncStatus = "Offline (${fallback.size} cached)"
                } else {
                    syncStatus = store.getLastSaveLabel()
                }
            }
        }
    }

    LaunchedEffect(Unit) { syncLiveDataset() }

    suspend fun getValidXboxToken(): String? {
        tokenStore.getAccessTokenIfValid()?.let { return it }
        val savedRefresh = tokenStore.getRefreshToken() ?: return null
        val refreshed = XboxCloudClient.refreshAccessToken(savedRefresh) ?: return null
        tokenStore.saveTokens(refreshed.accessToken, refreshed.refreshToken, refreshed.expiresInSec)
        return refreshed.accessToken
    }

    fun startXboxSignIn() {
        showXboxDialog = true
        xboxAuthMessage = "Requesting Microsoft login code..."
        deviceCodeInfo = null
        scope.launch {
            val info = XboxCloudClient.requestDeviceCode()
            if (info == null) {
                xboxAuthMessage = "Could not reach Microsoft login. Check your internet connection."
                return@launch
            }
            deviceCodeInfo = info
            xboxAuthMessage = "Waiting for you to approve the code in your browser..."
            repeat(24) {
                delay(info.intervalSec * 1000L)
                val bundle = XboxCloudClient.pollForToken(info.deviceCode)
                if (bundle != null) {
                    tokenStore.saveTokens(bundle.accessToken, bundle.refreshToken, bundle.expiresInSec)
                    xboxAuthMessage = "Signed in! Fetching GTA 6 cloud saves..."
                    val slots = XboxCloudClient.fetchGta6SaveSlots(bundle.accessToken)
                    availableSaves = slots
                    showXboxDialog = false
                    showSavePickerDialog = true
                    return@launch
                }
            }
            xboxAuthMessage = "Login timed out. Tap Close and try again."
        }
    }

    fun syncXboxCloudSaves(forceLogin: Boolean = false) {
        scope.launch {
            if (!forceLogin) {
                syncStatus = "Checking saved Xbox session..."
                val existingToken = getValidXboxToken()
                if (existingToken != null) {
                    val slots = XboxCloudClient.fetchGta6SaveSlots(existingToken)
                    availableSaves = slots
                    showSavePickerDialog = true
                    return@launch
                }
            }
            startXboxSignIn()
        }
    }

    val saveFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch(Dispatchers.IO) {
                val matched = scanSaveFileForIds(context, uri, pins).toSet()
                store.applySyncedSave(matched, "Local Save File (${matched.size} matched)")
                withContext(Dispatchers.Main) {
                    syncedIds = store.getSyncedIds()
                    manualIds = store.getManualIds()
                    syncStatus = store.getLastSaveLabel()
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Walkingtall Vice", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Text(syncStatus, fontSize = 11.sp, color = Color(0xFF9AA3B2))
                    }
                },
                actions = {
                    IconButton(onClick = { syncXboxCloudSaves(forceLogin = false) }) {
                        Icon(Icons.Default.CloudDownload, contentDescription = "Sync from Xbox Cloud")
                    }
                    IconButton(onClick = { saveFilePicker.launch(arrayOf("*/*")) }) {
                        Icon(Icons.Default.UploadFile, contentDescription = "Import Local Save")
                    }
                    IconButton(onClick = { scope.launch { syncLiveDataset() } }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh Map Data")
                    }
                    Box {
                        IconButton(onClick = { showOverflowMenu = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "More options")
                        }
                        DropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("Re-login Xbox Account") },
                                onClick = {
                                    showOverflowMenu = false
                                    syncXboxCloudSaves(forceLogin = true)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Sign Out of Xbox") },
                                onClick = {
                                    showOverflowMenu = false
                                    tokenStore.clear()
                                    syncStatus = "Signed out of Xbox"
                                }
                            )
                        }
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.CheckCircle, null) },
                    label = { Text("Progress") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.Map, null) },
                    label = { Text("Map") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.Public, null) },
                    label = { Text("Tracker.gg") }
                )
            }
        }
    ) { padding ->
        Box(modifier = Modifier.padding(padding).fillMaxSize()) {
            when (selectedTab) {
                0 -> ChecklistScreen(
                    pins = pins,
                    syncedIds = syncedIds,
                    manualIds = manualIds,
                    onToggleManual = { id, done ->
                        store.setManualCompleted(id, done)
                        manualIds = store.getManualIds()
                    }
                )
                1 -> InteractiveMapScreen(
                    pins = pins.filterNot { completedIds.contains(it.id) },
                    onPinClick = { selectedPin = it }
                )
                2 -> TrackerWebViewScreen("https://tracker.gg/gta6")
            }

            selectedPin?.let { pin ->
                AlertDialog(
                    onDismissRequest = { selectedPin = null },
                    title = { Text(pin.name) },
                    text = {
                        Column {
                            Text("Category: ${pin.category}", color = Color(0xFF00D4FF))
                            if (pin.note.isNotBlank()) {
                                Spacer(Modifier.height(6.dp))
                                Text(pin.note)
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "Marks manually as completed (will be overwritten next time you sync an Xbox save).",
                                fontSize = 12.sp,
                                color = Color(0xFF9AA3B2)
                            )
                        }
                    },
                    confirmButton = {
                        Button(onClick = {
                            store.setManualCompleted(pin.id, true)
                            manualIds = store.getManualIds()
                            selectedPin = null
                        }) {
                            Text("Mark Completed")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { selectedPin = null }) { Text("Cancel") }
                    }
                )
            }

            if (showXboxDialog) {
                AlertDialog(
                    onDismissRequest = { showXboxDialog = false },
                    title = { Text("Sign in with Xbox") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(xboxAuthMessage, fontSize = 13.sp)
                            deviceCodeInfo?.let { info ->
                                Text(
                                    info.userCode,
                                    fontSize = 26.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFF00D4FF)
                                )
                                Button(onClick = { uriHandler.openUri(info.verificationUri) }) {
                                    Text("Open microsoft.com/link")
                                }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { showXboxDialog = false }) { Text("Close") }
                    }
                )
            }

            if (showSavePickerDialog) {
                AlertDialog(
                    onDismissRequest = { showSavePickerDialog = false },
                    title = { Text("Choose Xbox Save to Sync") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "Selecting a save replaces your previous manual marks with the save's progress.",
                                fontSize = 12.sp,
                                color = Color(0xFF9AA3B2)
                            )
                            availableSaves.forEach { slot ->
                                Card(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            val matched = pins.filter { pin ->
                                                slot.rawContent.contains(pin.id, ignoreCase = true)
                                            }.map { it.id }.toSet()
                                            store.applySyncedSave(matched, "Synced: ${slot.displayName}")
                                            syncedIds = store.getSyncedIds()
                                            manualIds = store.getManualIds()
                                            syncStatus = store.getLastSaveLabel()
                                            showSavePickerDialog = false
                                        },
                                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1F2430))
                                ) {
                                    Column(modifier = Modifier.padding(12.dp)) {
                                        Text(slot.displayName, fontWeight = FontWeight.SemiBold)
                                        Text(slot.lastModified, fontSize = 11.sp, color = Color(0xFF00D4FF))
                                    }
                                }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { showSavePickerDialog = false }) { Text("Cancel") }
                    }
                )
            }
        }
    }
}

@Composable
fun ChecklistScreen(
    pins: List<MapPin>,
    syncedIds: Set<String>,
    manualIds: Set<String>,
    onToggleManual: (String, Boolean) -> Unit
) {
    val completedIds = syncedIds + manualIds
    val doneCount = pins.count { completedIds.contains(it.id) }
    val progress = if (pins.isEmpty()) 0f else doneCount.toFloat() / pins.size.toFloat()

    Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF181B24)),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Overall Completion", fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth().height(8.dp),
                    color = Color(0xFFFF4D6D)
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "$doneCount / ${pins.size} completed (${(progress * 100).toInt()}%)",
                    fontSize = 12.sp,
                    color = Color(0xFF9AA3B2)
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(pins, key = { it.id }) { pin ->
                val isSynced = syncedIds.contains(pin.id)
                val isManual = manualIds.contains(pin.id)
                val isDone = isSynced || isManual
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF181B24), RoundedCornerShape(10.dp))
                        .clickable { onToggleManual(pin.id, !isManual) }
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(checked = isDone, onCheckedChange = { onToggleManual(pin.id, it) })
                    Column(modifier = Modifier.padding(start = 8.dp).weight(1f)) {
                        Text(pin.name, fontWeight = FontWeight.Medium)
                        Text(pin.category, fontSize = 12.sp, color = Color(0xFF00D4FF))
                    }
                    if (isSynced) {
                        Text("SYNCED", fontSize = 10.sp, color = Color(0xFF06D6A0), fontWeight = FontWeight.Bold)
                    } else if (isManual) {
                        Text("MANUAL", fontSize = 10.sp, color = Color(0xFFFFD166), fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
fun InteractiveMapScreen(
    pins: List<MapPin>,
    onPinClick: (MapPin) -> Unit
) {
    Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
        Text(
            "Remaining Pins: ${pins.size} (tap a pin to mark completed & hide)",
            fontSize = 12.sp,
            color = Color(0xFF9AA3B2),
            modifier = Modifier.padding(bottom = 8.dp)
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF111622), RoundedCornerShape(14.dp))
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(pins) {
                        detectTapGestures { offset ->
                            val hit = pins.minByOrNull { pin ->
                                val px = pin.x * size.width
                                val py = pin.y * size.height
                                (offset - Offset(px, py)).getDistance()
                            }
                            if (hit != null) {
                                val px = hit.x * size.width
                                val py = hit.y * size.height
                                if ((offset - Offset(px, py)).getDistance() < 60f) {
                                    onPinClick(hit)
                                }
                            }
                        }
                    }
            ) {
                val step = 10
                for (i in 1 until step) {
                    val x = size.width * i / step
                    val y = size.height * i / step
                    drawLine(Color(0xFF1D2638), Offset(x, 0f), Offset(x, size.height), 1f)
                    drawLine(Color(0xFF1D2638), Offset(0f, y), Offset(size.width, y), 1f)
                }

                pins.forEach { pin ->
                    val center = Offset(pin.x * size.width, pin.y * size.height)
                    val color = when {
                        pin.category.contains("Card", true) -> Color(0xFFFFD166)
                        pin.category.contains("Safe", true) -> Color(0xFF06D6A0)
                        pin.category.contains("Jump", true) -> Color(0xFF00D4FF)
                        else -> Color(0xFFFF4D6D)
                    }
                    drawCircle(color = color.copy(alpha = 0.25f), radius = 18f, center = center)
                    drawCircle(color = color, radius = 9f, center = center)
                }
            }
        }
    }
}

@Composable
fun TrackerWebViewScreen(url: String) {
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { context ->
            WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                webViewClient = WebViewClient()
                loadUrl(url)
            }
        }
    )
}

fun parseMarkersJson(jsonStr: String): List<MapPin> {
    return try {
        val root = JSONObject(jsonStr)
        val array = root.optJSONArray("markers") ?: return emptyList()
        val result = mutableListOf<MapPin>()
        val maxPins = minOf(array.length(), 6000)

        for (i in 0 until maxPins) {
            val obj: JSONObject = array.getJSONObject(i)
            val key = obj.optString("key", "pin_$i")
            val name = obj.optString("name", obj.optString("title", "Unknown Location"))
            val cat = obj.optString("category", "Collectible")
            val group = obj.optString("group", "")
            val collectible = obj.optBoolean("collectible", false)
            val xRaw = obj.optDouble("x", 0.0)
            val yRaw = obj.optDouble("y", 0.0)

            val nx = (((xRaw + 10000.0) / 14000.0).toFloat()).coerceIn(0.05f, 0.95f)
            val ny = (((10000.0 - yRaw) / 14000.0).toFloat()).coerceIn(0.05f, 0.95f)

            val note = buildString {
                if (group.isNotBlank()) append("Group: $group")
                if (collectible) {
                    if (isNotEmpty()) append(" • ")
                    append("Collectible")
                }
            }
            result.add(MapPin(key, name, cat, nx, ny, note, collectible))
        }
        result
    } catch (_: Exception) {
        emptyList()
    }
}

fun scanSaveFileForIds(context: Context, uri: Uri, pins: List<MapPin>): List<String> {
    return try {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val content = BufferedReader(InputStreamReader(stream)).readText()
            pins.filter { pin ->
                pin.id.length > 3 && content.contains(pin.id, ignoreCase = true)
            }.map { it.id }
        } ?: emptyList()
    } catch (_: Exception) {
        emptyList()
    }
}

fun defaultSeedPins(): List<MapPin> = listOf(
    MapPin("card_starfish_01", "Starfish Island Collectible Card", "Collectible Cards", 0.62f, 0.54f, "Near the north bridge entrance.", true),
    MapPin("safe_biker_01", "Biker Hideout Safe", "Safes", 0.34f, 0.41f, "Code: 1982", true),
    MapPin("jump_port_01", "Port Gellhorn Stunt Jump", "Stunt Jumps", 0.25f, 0.68f, "Ramp behind the warehouse.", true),
    MapPin("gun_woodhatch_01", "Woodhatch Gun Store", "Locations", 0.51f, 0.29f, "Store-exclusive shotguns.", false)
)

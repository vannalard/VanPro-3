package com.example.vanproremote

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { RemoteScreen() }
    }
}

private data class RemoteSong(val videoId: String, val title: String, val thumbnail: String)

@Composable
private fun RemoteScreen() {
    val context = LocalContext.current
    val adapter = remember { context.getSystemService(BluetoothManager::class.java)?.adapter }
    val scope = rememberCoroutineScope()
    val devices = remember { mutableStateListOf<BluetoothDevice>() }
    val results = remember { mutableStateListOf<RemoteSong>() }
    val queue = remember { mutableStateListOf<RemoteSong>() }
    var selectedDevice by remember { mutableStateOf<BluetoothDevice?>(null) }
    var client by remember { mutableStateOf<BluetoothRemoteClient?>(null) }
    var connectedName by remember { mutableStateOf<String?>(null) }
    var currentTitle by remember { mutableStateOf<String?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    var currentIndex by remember { mutableStateOf(-1) }
    var searchText by remember { mutableStateOf("") }
    var suggestions by remember { mutableStateOf(emptyList<String>()) }
    var nextPageToken by remember { mutableStateOf<String?>(null) }
    var isBusy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var language by remember { mutableStateOf("th") }
    val isThai = language == "th"
    fun tr(th: String, lo: String) = if (isThai) th else lo
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 2 })

    fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    fun refreshDevices() {
        if (!hasConnectPermission()) return
        try {
            devices.clear()
            devices.addAll(adapter?.bondedDevices.orEmpty().sortedBy { it.name ?: it.address })
            error = if (adapter == null) "This phone does not support Bluetooth." else null
        } catch (exception: SecurityException) {
            error = exception.message ?: "Allow Nearby devices to find paired phones."
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) refreshDevices()
        else error = "Allow Nearby devices to connect to VanPro."
    }

    DisposableEffect(client) {
        val activeClient = client
        onDispose { runCatching { activeClient?.close() } }
    }

    suspend fun refreshState(activeClient: BluetoothRemoteClient) {
        val response = withContext(Dispatchers.IO) {
            activeClient.request(JSONObject().put("command", "state"))
        }
        currentTitle = response.optString("title").takeUnless { it == "null" || it.isBlank() }
        isPlaying = response.optBoolean("isPlaying")
        currentIndex = response.optInt("currentIndex", -1)
        queue.clear()
        val items = response.optJSONArray("queue") ?: JSONArray()
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            queue.add(item.toRemoteSong())
        }
    }

    fun sendCommand(payload: JSONObject, onResponse: (JSONObject) -> Unit = {}) {
        val activeClient = client ?: return
        scope.launch {
            try {
                val response = withContext(Dispatchers.IO) { activeClient.request(payload) }
                response.optString("error").takeIf { it.isNotBlank() && it != "null" }?.let {
                    error = it
                }
                onResponse(response)
            } catch (exception: Exception) {
                error = exception.message ?: "Could not communicate with VanPro."
                client = null
                connectedName = null
            }
        }
    }

    fun appendSearchResults(response: JSONObject) {
        response.optString("error").takeIf { it.isNotBlank() && it != "null" }?.let {
            error = it
            return
        }
        val items = response.optJSONArray("items") ?: JSONArray()
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            results.add(item.toRemoteSong())
        }
        nextPageToken = response.optString("nextPageToken").takeIf { it.isNotBlank() && it != "null" }
    }

    LaunchedEffect(Unit) {
        if (hasConnectPermission()) refreshDevices()
        else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    LaunchedEffect(client, searchText) {
        suggestions = emptyList()
        val activeClient = client ?: return@LaunchedEffect
        val query = searchText.trim()
        if (query.isBlank()) return@LaunchedEffect
        delay(300)
        try {
            val response = withContext(Dispatchers.IO) {
                activeClient.request(JSONObject().put("command", "suggestions").put("query", query))
            }
            val items = response.optJSONArray("items") ?: JSONArray()
            suggestions = (0 until items.length()).mapNotNull { items.optString(it).takeIf(String::isNotBlank) }
        } catch (_: Exception) {
            suggestions = emptyList()
        }
    }

    LaunchedEffect(client) {
        val activeClient = client ?: return@LaunchedEffect
        while (client === activeClient) {
            try {
                refreshState(activeClient)
                error = null
            } catch (exception: Exception) {
                error = exception.message ?: "VanPro disconnected."
                client = null
                connectedName = null
            }
            delay(1500)
        }
    }

    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("VanPro Remote", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        Text(
                            connectedName?.let { if (isThai) "เชื่อมต่อกับ $it แล้ว" else "ເຊື່ອມຕໍ່ກັບ $it ແລ້ວ" }
                                ?: tr("จับคู่กับ VanPro ในการตั้งค่า Bluetooth ก่อน", "ຈັບຄູ່ກັບ VanPro ໃນການຕັ້ງຄ່າ Bluetooth ກ່ອນ"),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(onClick = { language = "th" }) { Text("ไทย") }
                        Button(onClick = { language = "lo" }) { Text("ລາວ") }
                    }
                    Button(
                        enabled = if (client == null) selectedDevice != null && !isBusy else true,
                        onClick = {
                            if (client != null) {
                                client?.close()
                                client = null
                                connectedName = null
                                results.clear()
                                queue.clear()
                            } else {
                                val device = selectedDevice ?: return@Button
                                isBusy = true
                                error = null
                                scope.launch {
                                    var connected: BluetoothRemoteClient? = null
                                    try {
                                        val opened = withContext(Dispatchers.IO) {
                                            BluetoothRemoteClient.connect(device)
                                        }
                                        connected = opened
                                        refreshState(opened)
                                        client = opened
                                        connectedName = if (hasConnectPermission()) device.name ?: device.address else device.address
                                    } catch (exception: Exception) {
                                        runCatching { connected?.close() }
                                        client = null
                                        connectedName = null
                                        error = exception.message ?: tr("เชื่อมต่อไม่สำเร็จ กรุณาเปิด Bluetooth Remote ใน VanPro", "ເຊື່ອມຕໍ່ບໍ່ສຳເລັດ ກະລຸນາເປີດ Bluetooth Remote ໃນ VanPro")
                                    } finally {
                                        isBusy = false
                                    }
                                }
                            }
                        }
                    ) {
                        Text(when {
                            isBusy -> tr("กำลังเชื่อมต่อ…", "ກຳລັງເຊື່ອມຕໍ່…")
                            client != null -> tr("ตัดการเชื่อมต่อ", "ຕັດການເຊື່ອມຕໍ່")
                            else -> tr("เชื่อมต่อ", "ເຊື່ອມຕໍ່")
                        })
                    }
                }
                if (client == null) {
                        selectedDevice?.let { device ->
                            Button(
                                enabled = !isBusy,
                                onClick = {
                                    isBusy = true
                                    error = null
                                    scope.launch {
                                        var connected: BluetoothRemoteClient? = null
                                        try {
                                            val opened = withContext(Dispatchers.IO) {
                                                BluetoothRemoteClient.connect(device)
                                            }
                                            connected = opened
                                            refreshState(opened)
                                            client = opened
                                            connectedName = if (hasConnectPermission()) {
                                                device.name ?: device.address
                                            } else {
                                                device.address
                                            }
                                        } catch (exception: Exception) {
                                            runCatching { connected?.close() }
                                            client = null
                                            connectedName = null
                                            error = exception.message
                                                ?: "Could not connect. Start Bluetooth remote in VanPro."
                                        } finally {
                                            isBusy = false
                                        }
                                    }
                                }
                            ) { Text(if (isBusy) "Connecting…" else "Connect") }
                        }
                    } else {
                        Button(
                            onClick = {
                                client?.close()
                                client = null
                                connectedName = null
                                results.clear()
                                queue.clear()
                            }
                        ) { Text("Disconnect") }
                    }
                }
                if (client == null) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            if (hasConnectPermission()) refreshDevices()
                            else permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                        }) { Text(tr("รีเฟรชอุปกรณ์ที่จับคู่", "ໂຫຼດອຸປະກອນທີ່ຈັບຄູ່ຄືນໃໝ່")) }
                    }
                    devices.forEach { device ->
                        val deviceLabel = if (hasConnectPermission()) device.name ?: device.address else device.address
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { selectedDevice = device },
                            colors = CardDefaults.cardColors(
                                containerColor = if (selectedDevice == device) {
                                    MaterialTheme.colorScheme.secondaryContainer
                                } else MaterialTheme.colorScheme.surfaceVariant
                            )
                        ) {
                            Text(deviceLabel, modifier = Modifier.padding(14.dp))
                        }
                    }
                    }
                } else {
                    currentTitle?.let {
                        Text("${tr("กำลังเล่น", "ກຳລັງຫຼິ້ນ")}: $it", style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { sendCommand(JSONObject().put("command", "toggle")) }) {
                            Text(if (isPlaying) tr("หยุดชั่วคราว", "ຢຸດຊົ່ວຄາວ") else tr("เล่น", "ຫຼິ້ນ"))
                        }
                        Button(onClick = { sendCommand(JSONObject().put("command", "next")) }) { Text(tr("ถัดไป", "ຕໍ່ໄປ")) }
                    }
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                scope.launch {
                                    pagerState.animateScrollToPage(0)
                                }
                            }
                        ) { Text(tr("1 ค้นหา", "1 ຄົ້ນຫາ")) }
                        Button(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                scope.launch {
                                    pagerState.animateScrollToPage(1)
                                }
                            }
                        ) { Text(tr("2 คิวเพลง", "2 ຄິວເພງ")) }
                    }
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                    ) { page ->
                        if (page == 0) {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                item {
                                    Text(tr("ค้นหาเพลง", "ຄົ້ນຫາເພງ"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                }
                                item {
                                    OutlinedTextField(
                                        value = searchText,
                                        onValueChange = { searchText = it },
                                        modifier = Modifier.fillMaxWidth(),
                                        label = { Text(tr("ชื่อเพลงหรือศิลปิน", "ຊື່ເພງ ຫຼື ນັກຮ້ອງ")) },
                                        singleLine = true
                                    )
                                }
                                items(suggestions) { suggestion ->
                                    Text(
                                        suggestion,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { searchText = suggestion }
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                item {
                                    Button(
                                        enabled = searchText.isNotBlank(),
                                        onClick = {
                                            nextPageToken = null
                                            results.clear()
                                            sendCommand(
                                                JSONObject().put("command", "search").put("query", searchText.trim()),
                                                ::appendSearchResults
                                            )
                                        }
                                    ) { Text(tr("ค้นหา", "ຄົ້ນຫາ")) }
                                }
                                items(results) { song ->
                                    SongRow(
                                        song = song,
                                        onPlay = {
                                            sendCommand(
                                                JSONObject().put("command", "play").put("videoId", song.videoId).put("title", song.title)
                                            )
                                        },
                                        onEnqueue = {
                                            sendCommand(
                                                JSONObject().put("command", "enqueue").put("videoId", song.videoId).put("title", song.title)
                                            )
                                        }
                                    )
                                }
                                item {
                                    nextPageToken?.let { token ->
                                        Button(onClick = {
                                            sendCommand(
                                                JSONObject().put("command", "search")
                                                    .put("query", searchText.trim())
                                                    .put("pageToken", token),
                                                ::appendSearchResults
                                            )
                                        }) { Text(tr("โหลดผลลัพธ์เพิ่มเติม", "ໂຫຼດຜົນຄົ້ນຫາເພີ່ມ")) }
                                    }
                                }
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                item {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text("${tr("คิวเพลง", "ຄິວເພງ")} (${queue.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                        Button(onClick = {
                                            sendCommand(JSONObject().put("command", "clearQueue"))
                                        }) { Text(tr("ล้างคิว", "ລ້າງຄິວ")) }
                                    }
                                }
                                itemsIndexed(queue) { index, song ->
                                    SongRow(
                                        song = song,
                                        active = index == currentIndex,
                                        onPlay = {
                                            sendCommand(JSONObject().put("command", "playQueue").put("index", index))
                                        },
                                        onRemove = if (index == currentIndex) null else {
                                            { sendCommand(JSONObject().put("command", "removeQueue").put("index", index)) }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
                if (error != null) {
                    Text(error.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }

}

@Composable
private fun SongRow(
    song: RemoteSong,
    active: Boolean = false,
    onPlay: () -> Unit,
    onEnqueue: (() -> Unit)? = null,
    onRemove: (() -> Unit)? = null
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (active) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Row(
            modifier = Modifier.padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            AsyncImage(
                model = song.thumbnail,
                contentDescription = null,
                modifier = Modifier
                    .size(88.dp, 50.dp)
                    .clickable(onClick = onPlay)
            )
            Text(song.title, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            onEnqueue?.let { add ->
                Button(onClick = add) { Text("Queue") }
            }
            onRemove?.let { remove ->
                Text(
                    text = "×",
                    modifier = Modifier
                        .clickable(onClick = remove)
                        .padding(horizontal = 8.dp),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

private fun JSONObject.toRemoteSong() = RemoteSong(
    videoId = optString("videoId"),
    title = optString("title"),
    thumbnail = optString("thumbnail")
)

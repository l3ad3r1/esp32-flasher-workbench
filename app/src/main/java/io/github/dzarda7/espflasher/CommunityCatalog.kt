package io.github.dzarda7.espflasher

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

private const val INDEX = "https://raw.githubusercontent.com/l3ad3r1/esp32-community-firmware/main/index.json"
private const val SUBMIT = "https://github.com/l3ad3r1/esp32-community-firmware/issues/new?template=firmware.yml"
private val releaseHosts = setOf("github.com", "release-assets.githubusercontent.com",
    "objects.githubusercontent.com", "github-releases.githubusercontent.com")

data class CommunityItem(val name: String, val version: String, val creator: String,
    val description: String, val repository: String, val documentation: String, val license: String,
    val board: String, val chip: String, val imageUrl: String, val imageHash: String, val partitionUrl: String,
    val layout: JSONObject, val requirements: List<String>, val hardwareTestUrl: String?, val publisherReviewUrl: String?)

private fun fetchBytes(address: String, hosts: Set<String>, limit: Int): ByteArray {
    var url = URL(address)
    repeat(6) {
        require(url.protocol == "https" && url.host in hosts && url.userInfo == null) { "Untrusted host" }
        val c = url.openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 15000
        c.readTimeout = 30000
        try {
            val status = c.responseCode
            if (status in 300..399) {
                url = URL(url, c.getHeaderField("Location") ?: error("Missing redirect"))
            } else {
                require(status == 200) { "HTTP $status" }
                return c.inputStream.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        require(out.size() + n <= limit) { "Download too large" }
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            }
        } finally { c.disconnect() }
    }
    error("Too many redirects")
}

private fun parseCommunity(raw: ByteArray): List<CommunityItem> {
    val root = JSONObject(raw.toString(Charsets.UTF_8))
    require(root.getInt("schema_version") == 1) { "Unsupported catalog version" }
    val list = root.getJSONArray("firmware")
    require(list.length() <= 1000)
    val hash = Regex("[0-9a-f]{64}")
    fun evidence(review: JSONObject?, key: String): String? = review?.optString(key)?.takeIf {
        runCatching { URL(it).let { url -> url.protocol == "https" && url.host == "github.com" && url.userInfo == null } }
            .getOrDefault(false)
    }
    return (0 until list.length()).map { i ->
        val o = list.getJSONObject(i)
        val repo = o.getString("repository")
        require(Regex("https://github\\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+").matches(repo))
        val imageUrl = o.getString("image_url")
        require(imageUrl.startsWith("$repo/releases/download/"))
        val partitionUrl = o.getString("partition_url")
        require(partitionUrl.startsWith("$repo/releases/download/"))
        val docs = o.getString("documentation")
        require(URL(docs).let { it.protocol == "https" && it.host == "github.com" && it.userInfo == null })
        val chip = o.getString("chip")
        require(chip in setOf("ESP32-C3", "ESP32-S3"))
        val size = o.getInt("flash_bytes")
        require(size in 0x100000..0x2000000 && size % 4096 == 0)
        val fingerprint = o.getString("partition_entries_sha256")
        val imageHash = o.getString("image_sha256")
        require(hash.matches(fingerprint) && hash.matches(imageHash))
        val offsets = o.getJSONArray("allowed_offsets")
        require(offsets.length() in 1..16)
        for (j in 0 until offsets.length()) {
            val offset = offsets.getString(j)
            require(Regex("0x[0-9a-fA-F]+").matches(offset))
            val n = offset.substring(2).toLong(16)
            require(n in 0x10000L until size.toLong() && n % 0x10000 == 0L)
        }
        val req = o.getJSONArray("requirements")
        CommunityItem(o.getString("name"), o.getString("version"), o.getString("creator"),
            o.getString("description"), repo, docs, o.getString("license"), o.getString("board"),
            chip, imageUrl, imageHash, partitionUrl, JSONObject().put("image_sha256", imageHash)
                .put("partition_entries_sha256", fingerprint).put("flash_bytes", size)
                .put("allowed_offsets", offsets), (0 until req.length()).map { req.getString(it) },
            evidence(o.optJSONObject("review"), "hardware_test_url"),
            evidence(o.optJSONObject("review"), "publisher_verification_url"))
    }
}

private fun downloadCommunity(item: CommunityItem): ByteArray {
    val data = fetchBytes(item.imageUrl, releaseHosts, 16 * 1024 * 1024)
    require(data.size >= 24 && data[0] == 0xe9.toByte()) { "Invalid ESP image" }
    val chip = (data[12].toInt() and 255) or ((data[13].toInt() and 255) shl 8)
    require(chip == if (item.chip == "ESP32-C3") 5 else 9) { "Chip mismatch" }
    val digest = MessageDigest.getInstance("SHA-256").digest(data)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    require(digest == item.imageHash) { "Image SHA-256 mismatch" }
    return data
}

@Composable
fun CommunityPanel(onInstall: (suspend (CommunityItem, ByteArray) -> Unit)? = null) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    var items by remember { mutableStateOf<List<CommunityItem>>(emptyList()) }
    var message by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<ByteArray?>(null) }
    fun refresh() {
        scope.launch {
            loading = true
            message = ""
            try {
                items = withContext(Dispatchers.IO) {
                    parseCommunity(fetchBytes(INDEX + "?t=" + System.currentTimeMillis() / 600000,
                        setOf("raw.githubusercontent.com"), 1024 * 1024))
                }
                if (items.isEmpty()) message = "No community releases published yet."
            } catch (e: Exception) { message = "Catalog unavailable: ${e.message}" }
            finally { loading = false }
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { target ->
        val data = pending
        pending = null
        if (target != null && data != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(target)?.use { it.write(data) } ?: error("Cannot save file")
                }
                message = "Verified image saved."
            } catch (e: Exception) { message = "Save failed: ${e.message}" }
        }
    }
    LaunchedEffect(Unit) { refresh() }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Community firmware", style = MaterialTheme.typography.titleLarge)
        Text("Creator-published releases reviewed for catalog inclusion.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { runCatching { uri.openUri(SUBMIT) } }) { Text("Submit firmware") }
            TextButton(onClick = { refresh() }, enabled = !loading) { Text("Refresh") }
        }
        TextButton(onClick = {
            runCatching { uri.openUri("https://github.com/l3ad3r1/esp32-community-firmware#build-and-prepare-a-release") }
        }) { Text("Build and publishing guide") }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (message.isNotEmpty()) Text(message)
        if (items.isNotEmpty()) OutlinedTextField(query, { query = it }, label = { Text("Search community") }, singleLine = true)
        items.filter { "${it.name} ${it.creator} ${it.board} ${it.chip}".contains(query.trim(), true) }.forEach { item ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${item.name} · ${item.version}", style = MaterialTheme.typography.titleMedium)
                    Text("${item.board} · ${item.chip} · ${item.layout.getInt("flash_bytes") / 1048576} MB")
                    Text(item.description)
                    Text("By ${item.creator} · ${item.license}")
                    item.hardwareTestUrl?.let { url ->
                        TextButton(onClick = { runCatching { uri.openUri(url) } }) { Text("Hardware test documented") }
                    }
                    item.publisherReviewUrl?.let { url ->
                        TextButton(onClick = { runCatching { uri.openUri(url) } }) { Text("Publisher identity reviewed") }
                    }
                    if (item.requirements.isNotEmpty()) Text("Requirements: " + item.requirements.joinToString())
                    TextButton(onClick = { runCatching { uri.openUri(item.repository) } }) { Text("Source") }
                    TextButton(onClick = { runCatching { uri.openUri(item.documentation) } }) { Text("Installation guide") }
                    TextButton(onClick = { runCatching { uri.openUri(item.partitionUrl) } }) { Text("Partition table") }
                    Button(onClick = {
                        scope.launch {
                            loading = true
                            try {
                                val data = withContext(Dispatchers.IO) { downloadCommunity(item) }
                                if (onInstall != null) {
                                    onInstall(item, data)
                                    message = "Verified image added to library."
                                } else {
                                    pending = data
                                    save.launch(item.imageHash.take(12) + ".bin")
                                }
                            } catch (e: Exception) { message = "Download failed: ${e.message}" }
                            finally { loading = false }
                        }
                    }, enabled = !loading) { Text(if (onInstall != null) "Add verified image" else "Save verified image") }
                }
            }
        }
    }
}

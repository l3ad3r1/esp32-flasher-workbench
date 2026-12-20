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

private const val INDEX = "https://github.com/l3ad3r1/esp32-community-firmware/releases/latest/download/catalog.sig"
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
        c.useCaches = false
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
    val revoked = root.getJSONArray("revoked")
    val blocked = (0 until revoked.length()).map { revoked.getString(it) }.toSet()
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
        require(imageHash !in blocked && hash.matches(o.getString("partition_sha256")))
        val review = o.optJSONObject("review")?.takeIf { it.optString("image_sha256") == imageHash }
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
                .put("partition_sha256", o.getString("partition_sha256"))
                .put("partition_entries_sha256", fingerprint).put("flash_bytes", size)
                .put("allowed_offsets", offsets), (0 until req.length()).map { req.getString(it) },
            evidence(review?.takeIf { it.optString("hardware_test_board") == o.getString("board") }, "hardware_test_url"),
            evidence(review, "publisher_verification_url"))
    }
}

private fun cache(ctx: android.content.Context) =
    android.util.AtomicFile(java.io.File(ctx.noBackupFilesDir, "catalog.sig"))

@Synchronized
private fun cached(ctx: android.content.Context): SignedIndex =
    CatalogSignature.verify(cache(ctx).readFully())

@Synchronized
private fun accept(ctx: android.content.Context, raw: ByteArray): List<CommunityItem> {
    val file = cache(ctx)
    val previous = if (file.baseFile.exists()) file.readFully() else null
    val timestamp = previous?.let { String(it, Charsets.US_ASCII).lineSequence().drop(1).first().toLong() } ?: 0
    val signed = CatalogSignature.verify(raw, minimum = timestamp)
    require(signed.issued != timestamp || raw.contentEquals(previous)) { "Conflicting catalog release" }
    val items = parseCommunity(signed.json)
    val out = file.startWrite()
    try {
        out.write(raw)
        file.finishWrite(out)
    } catch (t: Throwable) {
        file.failWrite(out)
        throw t
    }
    return items
}

internal fun checkCommunity(ctx: android.content.Context, id: String, layout: JSONObject? = null) {
    if (layout == null && !cache(ctx).baseFile.exists()) return
    val signed = if (layout != null) cached(ctx) else {
        // Apply known withdrawals even after expiry without blocking unrelated offline files.
        val raw = cache(ctx).readFully()
        val issued = String(raw, Charsets.US_ASCII).lineSequence().drop(1).first().toLong()
        CatalogSignature.verify(raw, now = issued)
    }
    val revoked = JSONObject(String(signed.json, Charsets.UTF_8)).getJSONArray("revoked")
    require((0 until revoked.length()).none { revoked.getString(it) == id }) { "Withdrawn firmware" }
    if (layout != null) {
        val entry = parseCommunity(signed.json).singleOrNull { it.imageHash == id }
        require(entry != null && entry.layout.toString() == layout.toString()) { "Refresh the community release" }
    }
}

private fun digestHex(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
    .joinToString("") { "%02x".format(it.toInt() and 255) }

private fun downloadCommunity(ctx: android.content.Context, item: CommunityItem, zip: Boolean): ByteArray {
    checkCommunity(ctx, item.imageHash, item.layout)
    val data = fetchBytes(item.imageUrl, releaseHosts, 16 * 1024 * 1024)
    val flash = item.layout.getInt("flash_bytes")
    require(data.size in 64..flash && data[0] == 0xe9.toByte() && data[1].toInt() in 1..16 &&
        data[23].toInt() in 0..1 && (0x100000L shl ((data[3].toInt() and 255) shr 4)) <= flash &&
        java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(32) == 0xabcd5432.toInt()
    ) { "Invalid ESP application" }
    val chip = (data[12].toInt() and 255) or ((data[13].toInt() and 255) shl 8)
    require(chip == if (item.chip == "ESP32-C3") 5 else 9) { "Chip mismatch" }
    require(digestHex(data) == item.imageHash) { "Image SHA-256 mismatch" }
    val table = fetchBytes(item.partitionUrl, releaseHosts, 4096)
    val layout = item.layout
    require(digestHex(table) == layout.getString("partition_sha256")) { "Partition SHA-256 mismatch" }
    require(table.size == 3072 || table.size == 4096)
    val buf = java.nio.ByteBuffer.wrap(table).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    var pos = 0
    var end = 0x9000
    val slots = mutableSetOf<Int>()
    while (pos < 3072 && buf.getShort(pos).toInt() == 0x50aa) {
        val start = buf.getInt(pos + 4)
        val size = buf.getInt(pos + 8)
        require(start >= end && size > 0 && start.toLong() + size <= layout.getInt("flash_bytes"))
        require(start % 4096 == 0 && size % 4096 == 0)
        if (buf[pos + 2].toInt() == 0) {
            val subtype = buf[pos + 3].toInt()
            require((subtype == 0 || subtype in 16..31) && start % 65536 == 0)
            if (size >= data.size) slots.add(start)
        }
        end = start + size
        pos += 32
    }
    require((pos + 32 until table.size).all { table[it].toInt() == -1 }) { "Unexpected partition trailer" }
    require(pos in 32 until 3072 && buf.getShort(pos) == 0xebeb.toShort())
    require((pos + 2 until pos + 16).all { table[it].toInt() == -1 })
    val entries = table.copyOf(pos)
    require(MessageDigest.getInstance("MD5").digest(entries).contentEquals(table.copyOfRange(pos + 16, pos + 32)))
    require(digestHex(entries) == layout.getString("partition_entries_sha256"))
    val offsets = layout.getJSONArray("allowed_offsets")
    require((0 until offsets.length()).all { offsets.getString(it).substring(2).toInt(16) in slots })
    checkCommunity(ctx, item.imageHash, layout)
    if (!zip) return data
    val output = java.io.ByteArrayOutputStream()
    java.util.zip.ZipOutputStream(output).use { stream ->
        for ((name, bytes) in listOf("firmware.bin" to data, "partitions.bin" to table,
            "layout.json" to layout.toString().toByteArray())) {
            stream.putNextEntry(java.util.zip.ZipEntry(name))
            stream.write(bytes)
            stream.closeEntry()
        }
    }
    return output.toByteArray()
}

@Composable
fun CommunityPanel(filter: String? = null, chip: String = "All chips", favorites: Set<String> = emptySet(),
    favoritesOnly: Boolean = false, toggle: ((String) -> Unit)? = null, onInstall: (suspend (CommunityItem, ByteArray) -> Unit)? = null) {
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
                val result = withContext(Dispatchers.IO) {
                    try {
                        accept(context, fetchBytes(INDEX, releaseHosts, 1500000)) to "Signed catalog"
                    } catch (e: Exception) {
                        val prior = runCatching { cached(context) }.getOrNull() ?: throw e
                        parseCommunity(prior.json) to "Refresh failed. Showing cached signed catalog."
                    }
                }
                items = result.first
                message = result.second
                if (items.isEmpty()) message += " No releases available."
            } catch (e: Exception) { items = emptyList(); message = "Catalog unavailable: ${e.message}" }
            finally { loading = false }
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { target ->
        val data = pending
        pending = null
        if (target != null && data != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(target)?.use { it.write(data) } ?: error("Cannot save file")
                }
                message = "Saved image, partition table and layout in ZIP."
            } catch (e: Exception) { message = "Save failed: ${e.message}" }
        }
    }
    LaunchedEffect(Unit) { refresh() }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Community firmware", style = MaterialTheme.typography.titleLarge)
        Text("Signed listings. Image and table hashes are checked on download. Hardware testing is listed separately.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { runCatching { uri.openUri(SUBMIT) } }) { Text("Submit firmware") }
            TextButton(onClick = { refresh() }, enabled = !loading) { Text("Refresh") }
        }
        TextButton(onClick = {
            runCatching { uri.openUri("https://github.com/l3ad3r1/esp32-community-firmware#build-and-prepare-a-release") }
        }) { Text("Build and publishing guide") }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (message.isNotEmpty()) Text(message)
        if (filter == null && items.isNotEmpty()) OutlinedTextField(query, { query = it }, label = { Text("Search community") }, singleLine = true)
        items.filter { "${it.name} ${it.creator} ${it.board} ${it.chip}".contains((filter ?: query).trim(), true) &&
            (chip == "All chips" || it.chip == chip) && (!favoritesOnly || it.imageHash in favorites) }.forEach { item ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${item.name} · ${item.version}", style = MaterialTheme.typography.titleMedium)
                    Text("${item.board} · ${item.chip} · ${item.layout.getInt("flash_bytes") / 1048576} MB")
                    if (toggle != null) TextButton(onClick = { toggle(item.imageHash) }) {
                        Text(if (item.imageHash in favorites) "★ Favorited" else "☆ Favorite")
                    }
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
                    if (onInstall == null) Text("Export only. This ZIP contains no bootloader and is not a Companion recovery bundle.")
                    Button(onClick = {
                        scope.launch {
                            loading = true
                            try {
                                val data = withContext(Dispatchers.IO) { downloadCommunity(context, item, onInstall == null) }
                                if (onInstall != null) {
                                    onInstall(item, data)
                                    message = "Image and partition hashes matched. Added to library."
                                } else {
                                    pending = data
                                    save.launch(item.imageHash.take(12) + ".zip")
                                }
                            } catch (e: Exception) { message = "Download failed: ${e.message}" }
                            finally { loading = false }
                        }
                    }, enabled = !loading) { Text(if (onInstall != null) "Check and add image" else "Check and save ZIP") }
                }
            }
        }
    }
}

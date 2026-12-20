package io.github.dzarda7.espflasher

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

private const val MAX_IMAGE = 8 * 1024 * 1024

@Composable
fun WifiOtaScreen(onBusy: (Boolean) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var host by rememberSaveable { mutableStateOf("192.168.4.1") }
    var cert by remember { mutableStateOf<ByteArray?>(null) }
    var token by remember { mutableStateOf("") }
    var uri by rememberSaveable { mutableStateOf<String?>(null) }
    var filename by rememberSaveable { mutableStateOf("No file selected") }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var status by remember { mutableStateOf("Connect to the board's Wi-Fi network first.") }
    var confirm by remember { mutableStateOf(false) }
    val permission = "android.permission.ACCESS_LOCAL_NETWORK"
    fun allowed() = android.os.Build.VERSION.SDK_INT < 37 ||
        context.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
    var granted by remember { mutableStateOf(allowed()) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        if (!it) status = "Local network access denied. Enable Nearby devices in Android settings."
    }
    val certPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { selected ->
        if (selected != null) scope.launch {
            cert = null
            runCatching {
                withContext(Dispatchers.IO) {
                    val bytes = context.contentResolver.openInputStream(selected)?.use { bounded(it, 8192) }
                        ?: error("Cannot read certificate")
                    boardTls(bytes)
                    bytes
                }
            }.onSuccess { cert = it; status = "Certificate loaded. Confirm the board before uploading." }
                .onFailure { status = "Invalid or expired board certificate" }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { selected ->
        if (selected != null) {
            uri = selected.toString()
            filename = runCatching {
                context.contentResolver.query(selected, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull() ?: "firmware.bin"
        }
    }
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Wi-Fi OTA", style = MaterialTheme.typography.headlineSmall)
        Text("Use a C3 HTTPS receiver. Import its certificate from your trusted setup computer.")
        if (!granted || !allowed()) OutlinedButton(onClick = { ask.launch(permission) }) {
            Text("Allow local network access")
        }
        OutlinedButton(enabled = !busy, onClick = { certPicker.launch(arrayOf("*/*")) }) {
            Text(if (cert == null) "Choose board certificate" else "Change board certificate")
        }
        OutlinedTextField(host, { host = it.trim() }, label = { Text("Board IPv4 address") },
            singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(token, { token = it }, label = { Text("OTA token") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), enabled = !busy, modifier = Modifier.fillMaxWidth())
        OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy,
            modifier = Modifier.fillMaxWidth()) { Text("Select app .bin") }
        Text(filename)
        Button(onClick = {
            busy = true
            onBusy(true)
            progress = 0f
            status = "Checking board…"
            scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        otaRequest(context, host, cert ?: error("Load certificate"), token, null) { progress = it }
                    }
                    status = result
                } catch (e: Exception) {
                    status = "Check failed: ${e.message}"
                } finally { busy = false; onBusy(false) }
            }
        }, enabled = !busy && granted && allowed() && cert != null && host.isNotBlank() && token.length >= 16, modifier = Modifier.fillMaxWidth()) {
            Text("Check board")
        }
        Button(onClick = { confirm = true }, enabled = !busy && granted && allowed() && cert != null && uri != null && token.length >= 16,
            modifier = Modifier.fillMaxWidth()) { Text("Upload OTA") }
        if (busy) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        Text(status)
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Upload firmware?") },
        text = { Text("Upload $filename to $host? The board will reboot after a successful update.") },
        confirmButton = {
            TextButton(onClick = {
                confirm = false
                val selected = uri
                if (selected != null) {
                    busy = true
                    onBusy(true)
                    progress = 0f
                    status = "Uploading…"
                    scope.launch {
                        try {
                            status = withContext(Dispatchers.IO) {
                                otaRequest(context, host, cert ?: error("Load certificate"), token, Uri.parse(selected)) { progress = it }
                            }
                        } catch (e: Exception) {
                            status = "Upload failed: ${e.message}. Check the board before retrying."
                        } finally { busy = false; onBusy(false) }
                    }
                }
            }) { Text("Upload") }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
    )
}

internal fun privateAddress(host: String): Boolean {
    val parts = host.split(".")
    if (parts.size != 4 || parts.any { it.isEmpty() || it.any { c -> c !in '0'..'9' } }) return false
    val octets = parts.map { it.toIntOrNull() ?: return false }
    if (octets.any { it !in 0..255 } || parts.any { it.length > 1 && it.startsWith("0") }) return false
    return octets[0] == 10 || (octets[0] == 172 && octets[1] in 16..31) ||
        (octets[0] == 192 && octets[1] == 168)
}

internal fun bounded(input: java.io.InputStream, limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(1024)
    while (true) {
        val count = input.read(buf)
        if (count < 0) break
        require(out.size() + count <= limit) { "Response too large" }
        out.write(buf, 0, count)
    }
    return out.toByteArray()
}

internal fun boardTls(bytes: ByteArray): javax.net.ssl.SSLSocketFactory {
    val cert = CertificateFactory.getInstance("X.509").generateCertificate(bytes.inputStream()) as X509Certificate
    cert.checkValidity()
    require(cert.basicConstraints < 0) { "Choose the board leaf certificate" }
    val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setCertificateEntry("board", cert)
    }
    val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
    return SSLContext.getInstance("TLS").apply { init(null, tm.trustManagers, null) }.socketFactory
}

private fun otaRequest(context: Context, host: String, cert: ByteArray, token: String, uri: Uri?, progress: (Float) -> Unit): String {
    require(privateAddress(host)) { "Enter a private IPv4 address" }
    require(token.length >= 16 && token.all { it.code in 33..126 }) { "Enter a token of at least 16 ASCII characters" }
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val wifi = connectivity.allNetworks.firstOrNull {
        connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    } ?: error("Connect the phone to Wi-Fi first")
    val pinned = boardTls(cert)
    fun open(path: String): HttpURLConnection {
        val connection = wifi.openConnection(URL("https://$host$path")) as HttpsURLConnection
        connection.sslSocketFactory = pinned
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 8000
        connection.readTimeout = 30000
        connection.setRequestProperty("Authorization", "Bearer $token")
        return connection
    }
    val check = open("/ota/status")
    val info = try {
        check.requestMethod = "GET"
        val code = check.responseCode
        require(code == 200) { "Board returned HTTP $code" }
        JSONObject(check.inputStream.use { bounded(it, 4096).decodeToString() })
    } finally { check.disconnect() }
    require(info.optString("protocol") == "esp-c3-ota-v2" && info.optString("chip") == "ESP32-C3") {
        "This is not the supported C3 OTA receiver"
    }
    val slot = info.optInt("slot_size", 0)
    require(slot > 0) { "Board has no OTA slot" }
    if (uri == null) return "Connected to ESP32-C3. OTA slot: $slot bytes."
    val bytes = context.contentResolver.openInputStream(uri)?.use { stream ->
        val output = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            require(output.size() + n <= minOf(MAX_IMAGE, slot)) { "Image exceeds OTA slot" }
            output.write(buf, 0, n)
        }
        output.toByteArray()
    } ?: error("Cannot read selected file")
    require(FirmwareLibrary.imageChip(bytes) == "ESP32-C3") { "Select an ESP32-C3 application image" }
    val sha = FirmwareLibrary.sha256(bytes)
    val library = FirmwareLibrary(context)
    val entry = FirmwareEntry(sha, "OTA image", "ESP32-C3", bytes.size)
    library.checkAllowed(entry)
    val layout = library.layout(entry) ?: error("Import this image and its layout manifest in Library first")
    require((0x100000L shl ((bytes[3].toInt() and 255) shr 4)) <= layout.flashBytes) { "Image header exceeds flash size" }
    val offset = info.optInt("slot_offset", -1)
    require(info.optInt("flash_bytes", -1) == layout.flashBytes &&
        info.optString("partition_entries_sha256") == layout.fingerprint && offset in layout.offsets) {
        "Board partition layout or OTA slot does not match firmware instructions"
    }
    FirmwareLibrary.checkRevision(bytes, if (info.has("chip_revision")) info.getInt("chip_revision") else null)
    val upload = open("/ota")
    return try {
        upload.requestMethod = "POST"
        upload.doOutput = true
        upload.setRequestProperty("Content-Type", "application/octet-stream")
        upload.setRequestProperty("X-Image-Size", bytes.size.toString())
        upload.setRequestProperty("X-SHA256", sha)
        upload.setRequestProperty("X-Partition-SHA256", layout.fingerprint)
        upload.setRequestProperty("X-Slot-Offset", offset.toString())
        upload.setFixedLengthStreamingMode(bytes.size)
        upload.outputStream.use { out ->
            var offset = 0
            while (offset < bytes.size) {
                val n = minOf(8192, bytes.size - offset)
                out.write(bytes, offset, n)
                offset += n
                progress(offset.toFloat() / bytes.size)
            }
        }
        val code = upload.responseCode
        require(code == 200) { "Board returned HTTP $code" }
        val response = JSONObject(upload.inputStream.use { bounded(it, 4096).decodeToString() })
        require(response.optBoolean("ok")) { "Board did not confirm the update" }
        "Update accepted. Board is rebooting."
    } finally { upload.disconnect() }
}

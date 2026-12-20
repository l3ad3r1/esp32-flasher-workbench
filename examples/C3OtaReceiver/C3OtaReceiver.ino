#include <WiFi.h>
#include <esp_chip_info.h>
#include <esp_flash.h>
#include <esp_https_server.h>
#include <esp_ota_ops.h>
#include <mbedtls/md.h>
#include <mbedtls/sha256.h>
#include "private_config.h"  // Run configure.py once per board.

#ifndef CONFIG_IDF_TARGET_ESP32C3
#error Select ESP32-C3 for this receiver.
#endif

static_assert(sizeof(AP_PASSWORD) >= 9 && sizeof(AP_PASSWORD) <= 64);
static_assert(sizeof(OTA_TOKEN) >= 17 && sizeof(OTA_TOKEN) <= 65);
constexpr size_t FLASH_BYTES = 4 * 1024 * 1024;
// Handlers run serially on the HTTPS server task. Keep large buffers off its stack.
static uint8_t buffer[4096];

static void hexDigest(const uint8_t *hash, char *hex) {
  for (size_t i = 0; i < 32; ++i) snprintf(hex + i * 2, 3, "%02x", hash[i]);
}

static bool partitionFingerprint(char *hex) {
  if (esp_flash_read(nullptr, buffer, 0x8000, sizeof(buffer)) != ESP_OK) return false;
  size_t n = 0;
  while (n < 3072 && buffer[n] == 0xAA && buffer[n + 1] == 0x50) n += 32;
  if (!n || n >= 3072 || buffer[n] != 0xEB || buffer[n + 1] != 0xEB) return false;
  for (size_t i = n + 2; i < n + 16; ++i) if (buffer[i] != 0xFF) return false;
  for (size_t i = n + 32; i < sizeof(buffer); ++i) if (buffer[i] != 0xFF) return false;
  const auto *md5 = mbedtls_md_info_from_type(MBEDTLS_MD_MD5);
  uint8_t hash[32];
  if (!md5 || mbedtls_md(md5, buffer, n, hash) != 0 || memcmp(hash, buffer + n + 16, 16)) return false;
  if (mbedtls_sha256(buffer, n, hash, 0) != 0) return false;
  hexDigest(hash, hex);
  return true;
}

static const esp_partition_t *nextSlot(char *fingerprint) {
  const auto *slot = esp_ota_get_next_update_partition(nullptr);
  uint32_t size = 0;
  if (!slot || slot == esp_ota_get_running_partition() ||
      esp_flash_get_size(nullptr, &size) != ESP_OK || size != FLASH_BYTES ||
      slot->size != 0x1D0000 || (slot->address != 0x10000 && slot->address != 0x1E0000) ||
      !partitionFingerprint(fingerprint)) return nullptr;
  return slot;
}

static bool authenticated(httpd_req_t *req) {
  constexpr size_t length = 7 + sizeof(OTA_TOKEN) - 1;
  char value[length + 1];
  if (httpd_req_get_hdr_value_len(req, "Authorization") != length ||
      httpd_req_get_hdr_value_str(req, "Authorization", value, sizeof(value)) != ESP_OK ||
      memcmp(value, "Bearer ", 7)) return false;
  volatile uint8_t diff = 0;
  for (size_t i = 0; i < sizeof(OTA_TOKEN) - 1; ++i) diff = diff | (value[7 + i] ^ OTA_TOKEN[i]);
  return diff == 0;
}

static bool headerEquals(httpd_req_t *req, const char *name, const char *expected) {
  char value[65];
  return httpd_req_get_hdr_value_str(req, name, value, sizeof(value)) == ESP_OK &&
         strcmp(value, expected) == 0;
}

static esp_err_t reject(httpd_req_t *req, const char *status) {
  httpd_resp_set_status(req, status);
  httpd_resp_set_type(req, "application/json");
  httpd_resp_set_hdr(req, "Connection", "close");
  httpd_resp_sendstr(req, "{\"ok\":false}");
  return ESP_FAIL;  // Discard any unread request body before accepting another request.
}

static esp_err_t otaStatus(httpd_req_t *req) {
  if (!authenticated(req)) return reject(req, "401 Unauthorized");
  char fingerprint[65];
  const auto *slot = nextSlot(fingerprint);
  if (!slot) return reject(req, "503 Service Unavailable");
  esp_chip_info_t chip;
  esp_chip_info(&chip);
  String body = String("{\"protocol\":\"esp-c3-ota-v2\",\"chip\":\"ESP32-C3\",\"slot_size\":") +
    String(slot->size) + ",\"slot_offset\":" + String(slot->address) +
    ",\"flash_bytes\":" + String(FLASH_BYTES) + ",\"chip_revision\":" + String(chip.revision) +
    ",\"partition_entries_sha256\":\"" + fingerprint + "\"}";
  httpd_resp_set_type(req, "application/json");
  httpd_resp_set_hdr(req, "Cache-Control", "no-store");
  return httpd_resp_sendstr(req, body.c_str());
}

static bool receiveBytes(httpd_req_t *req, size_t count) {
  size_t pos = 0;
  while (pos < count) {
    int n = httpd_req_recv(req, reinterpret_cast<char *>(buffer + pos), count - pos);
    if (n <= 0) return false;
    pos += n;
  }
  return true;
}

static bool validHeader() {
  esp_chip_info_t chip;
  esp_chip_info(&chip);
  const uint16_t minRev = buffer[15] | (buffer[16] << 8);
  const uint16_t maxRev = buffer[17] | (buffer[18] << 8);
  return buffer[0] == 0xE9 && buffer[1] >= 1 && buffer[1] <= 16 && (buffer[3] >> 4) <= 2 &&
         buffer[12] == 5 && !buffer[13] && buffer[23] <= 1 &&
         !memcmp(buffer + 32, "\x32\x54\xCD\xAB", 4) &&
         chip.revision >= minRev && (!maxRev || chip.revision <= maxRev);
}

// Hash exactly the bytes written, including any trailing ESP image digest.
static bool verifyReadback(const esp_partition_t *slot, size_t size, const char *expected) {
  mbedtls_sha256_context ctx;
  mbedtls_sha256_init(&ctx);
  bool ok = mbedtls_sha256_starts(&ctx, 0) == 0;
  for (size_t pos = 0; ok && pos < size; pos += sizeof(buffer)) {
    const size_t n = min(sizeof(buffer), size - pos);
    ok = esp_partition_read(slot, pos, buffer, n) == ESP_OK &&
         mbedtls_sha256_update(&ctx, buffer, n) == 0;
  }
  uint8_t hash[32];
  ok = ok && mbedtls_sha256_finish(&ctx, hash) == 0;
  mbedtls_sha256_free(&ctx);
  if (!ok) return false;
  char hex[65];
  hexDigest(hash, hex);
  return strcmp(hex, expected) == 0;
}

static esp_err_t otaUpload(httpd_req_t *req) {
  if (!authenticated(req)) return reject(req, "401 Unauthorized");
  char fingerprint[65], expected[65];
  const auto *slot = nextSlot(fingerprint);
  if (!slot || !headerEquals(req, "X-Partition-SHA256", fingerprint) ||
      !headerEquals(req, "X-Slot-Offset", String(slot->address).c_str()))
    return reject(req, "409 Conflict");
  const size_t size = req->content_len;
  if (size < 64 || size > slot->size ||
      !headerEquals(req, "Content-Type", "application/octet-stream") ||
      !headerEquals(req, "X-Image-Size", String(size).c_str()) ||
      httpd_req_get_hdr_value_str(req, "X-SHA256", expected, sizeof(expected)) != ESP_OK ||
      strspn(expected, "0123456789abcdef") != 64) return reject(req, "400 Bad Request");

  size_t count = min(sizeof(buffer), size);
  if (!receiveBytes(req, count) || !validHeader()) return reject(req, "400 Bad Request");
  esp_ota_handle_t handle;
  if (esp_ota_begin(slot, OTA_WITH_SEQUENTIAL_WRITES, &handle) != ESP_OK)
    return reject(req, "500 Internal Server Error");
  for (size_t pos = 0; pos < size; pos += count) {
    count = min(sizeof(buffer), size - pos);
    if ((pos && !receiveBytes(req, count)) || esp_ota_write(handle, buffer, count) != ESP_OK) {
      esp_ota_abort(handle);
      return reject(req, "400 Bad Request");
    }
  }
  // esp_ota_end releases the handle even on failure. Switch slots only after both checks.
  if (esp_ota_end(handle) != ESP_OK || !verifyReadback(slot, size, expected))
    return reject(req, "400 Bad Request");
  if (esp_ota_set_boot_partition(slot) != ESP_OK) return reject(req, "500 Internal Server Error");
  httpd_resp_set_type(req, "application/json");
  httpd_resp_set_hdr(req, "Connection", "close");
  esp_err_t result = httpd_resp_sendstr(req, "{\"ok\":true}");
  delay(750);
  ESP.restart();
  return result;
}

void setup() {
  Serial.begin(115200);
  WiFi.mode(WIFI_AP);
  if (!WiFi.softAP("C3-OTA", AP_PASSWORD)) {
    Serial.println("Cannot start access point");
    return;
  }
  httpd_ssl_config_t config = HTTPD_SSL_CONFIG_DEFAULT();
  config.httpd.stack_size = 16384;
  config.httpd.max_open_sockets = 2;
  config.servercert = reinterpret_cast<const uint8_t *>(TLS_CERT);
  config.servercert_len = sizeof(TLS_CERT);
  config.prvtkey_pem = reinterpret_cast<const uint8_t *>(TLS_KEY);
  config.prvtkey_len = sizeof(TLS_KEY);
  httpd_handle_t server = nullptr;
  const httpd_uri_t status = { .uri = "/ota/status", .method = HTTP_GET, .handler = otaStatus };
  const httpd_uri_t upload = { .uri = "/ota", .method = HTTP_POST, .handler = otaUpload };
  if (httpd_ssl_start(&server, &config) != ESP_OK ||
      httpd_register_uri_handler(server, &status) != ESP_OK ||
      httpd_register_uri_handler(server, &upload) != ESP_OK) {
    if (server) httpd_ssl_stop(server);
    WiFi.softAPdisconnect(true);
    Serial.println("Cannot start HTTPS receiver");
    return;
  }
  Serial.println("C3-OTA ready at https://192.168.4.1");
}

void loop() {
  delay(1000);
}

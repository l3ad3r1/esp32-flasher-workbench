#include <WiFi.h>
#include <WebServer.h>
#include <Update.h>
#include <esp_ota_ops.h>
#include <esp_flash.h>
#include <esp_chip_info.h>
#include <mbedtls/md.h>

// Replace both values with unique secrets before uploading over USB.
const char *AP_PASSWORD = "CHANGE_AP_PASSWORD";
const char *OTA_TOKEN = "CHANGE_OTA_TOKEN";
const char *AP_NAME = "C3-OTA";

WebServer server(80);
mbedtls_md_context_t digest;
bool started = false;
bool ready = false;
bool authorized = false;
size_t expectedSize = 0;
size_t received = 0;
String expectedHash;
String failure;

// This example supports the standard partition table offset only.
bool partitionFingerprint(String &result) {
  uint8_t table[0xC00];
  if (esp_flash_read(nullptr, table, 0x8000, sizeof(table)) != ESP_OK) return false;
  size_t n = 0;
  while (n + 32 <= sizeof(table) && table[n] == 0xAA && table[n + 1] == 0x50) n += 32;
  if (!n || n + 32 > sizeof(table) || table[n] != 0xEB || table[n + 1] != 0xEB) return false;
  const mbedtls_md_info_t *md = mbedtls_md_info_from_type(MBEDTLS_MD_SHA256);
  uint8_t hash[32];
  if (!md || mbedtls_md(md, table, n, hash) != 0) return false;
  char hex[65];
  for (size_t i = 0; i < sizeof(hash); ++i) snprintf(hex + i * 2, 3, "%02x", hash[i]);
  result = String(hex);
  return true;
}

bool equalSecret(const String &a, const String &b) {
  if (a.length() != b.length()) return false;
  unsigned char diff = 0;
  for (size_t i = 0; i < a.length(); ++i) diff |= a[i] ^ b[i];
  return diff == 0;
}

bool authenticated() {
  return equalSecret(server.header("Authorization"), String("Bearer ") + OTA_TOKEN);
}

void abortUpdate() {
  if (started) Update.abort();
  started = false;
  mbedtls_md_free(&digest);
  mbedtls_md_init(&digest);
}

void receiveFirmware() {
  HTTPUpload &upload = server.upload();
  if (upload.status == UPLOAD_FILE_START) {
    abortUpdate();
    ready = false;
    received = 0;
    failure = "";
    authorized = authenticated();
    if (!authorized) { failure = "Unauthorized"; return; }
    String sizeText = server.header("X-Image-Size");
    expectedHash = server.header("X-SHA256");
    expectedHash.toLowerCase();
    const esp_partition_t *slot = esp_ota_get_next_update_partition(nullptr);
    String fingerprint;
    if (!slot || !partitionFingerprint(fingerprint) ||
        server.header("X-Partition-SHA256") != fingerprint ||
        strtoul(server.header("X-Slot-Offset").c_str(), nullptr, 10) != slot->address) {
      failure = "Partition layout changed"; return;
    }
    if (!slot || sizeText.length() == 0 || expectedHash.length() != 64) {
      failure = "Missing OTA slot or metadata"; return;
    }
    for (size_t i = 0; i < sizeText.length(); ++i) {
      if (!isDigit(sizeText[i])) { failure = "Invalid size"; return; }
    }
    unsigned long size = strtoul(sizeText.c_str(), nullptr, 10);
    if (size < 24 || size > slot->size) { failure = "Invalid image size"; return; }
    expectedSize = size;
    const mbedtls_md_info_t *md = mbedtls_md_info_from_type(MBEDTLS_MD_SHA256);
    if (!md || mbedtls_md_setup(&digest, md, 0) != 0 ||
        mbedtls_md_starts(&digest) != 0 || !Update.begin(expectedSize, U_FLASH)) {
      failure = "Cannot start update"; abortUpdate(); return;
    }
    started = true;
  } else if (upload.status == UPLOAD_FILE_WRITE && started) {
    if (received == 0 && (upload.currentSize < 24 || upload.buf[0] != 0xE9 ||
        upload.buf[12] != 5 || upload.buf[13] != 0)) {
      failure = "Expected ESP32-C3 app image"; abortUpdate(); return;
    }
    if (upload.currentSize > expectedSize - received ||
        mbedtls_md_update(&digest, upload.buf, upload.currentSize) != 0 ||
        Update.write(upload.buf, upload.currentSize) != upload.currentSize) {
      failure = "Write failed"; abortUpdate(); return;
    }
    received += upload.currentSize;
  } else if (upload.status == UPLOAD_FILE_END && started) {
    unsigned char hash[32];
    char hex[65];
    if (received != expectedSize || mbedtls_md_finish(&digest, hash) != 0) {
      failure = "Incomplete image"; abortUpdate(); return;
    }
    for (size_t i = 0; i < sizeof(hash); ++i) snprintf(hex + i * 2, 3, "%02x", hash[i]);
    if (!equalSecret(String(hex), expectedHash)) {
      failure = "SHA-256 mismatch"; abortUpdate(); return;
    }
    ready = Update.end();
    started = false;
    mbedtls_md_free(&digest);
    mbedtls_md_init(&digest);
    if (!ready) failure = "Image validation failed";
  } else if (upload.status == UPLOAD_FILE_ABORTED) {
    abortUpdate();
    ready = false;
  }
}

void setup() {
  Serial.begin(115200);
  if (String(AP_PASSWORD) == "CHANGE_AP_PASSWORD" || String(OTA_TOKEN) == "CHANGE_OTA_TOKEN" ||
      strlen(AP_PASSWORD) < 8 || strlen(OTA_TOKEN) < 16) {
    Serial.println("Set unique AP_PASSWORD and OTA_TOKEN before using OTA.");
    return;
  }
  mbedtls_md_init(&digest);
  WiFi.mode(WIFI_AP);
  if (!WiFi.softAP(AP_NAME, AP_PASSWORD)) {
    Serial.println("Cannot start access point");
    return;
  }
  const char *headers[] = {"Authorization", "X-Image-Size", "X-SHA256", "X-Partition-SHA256", "X-Slot-Offset"};
  server.collectHeaders(headers, 5);
  server.on("/ota/status", HTTP_GET, []() {
    if (!authenticated()) { server.send(401, "application/json", "{}"); return; }
    const esp_partition_t *slot = esp_ota_get_next_update_partition(nullptr);
    String fingerprint;
    uint32_t flashSize = 0;
    esp_chip_info_t chip;
    esp_chip_info(&chip);
    if (!slot || !partitionFingerprint(fingerprint) || esp_flash_get_size(nullptr, &flashSize) != ESP_OK) {
      server.send(503, "application/json", "{}"); return;
    }
    String body = String("{\"protocol\":\"esp-c3-ota-v1\",\"chip\":\"ESP32-C3\",\"slot_size\":") +
      String(slot->size) + ",\"slot_offset\":" + String(slot->address) +
      ",\"flash_bytes\":" + String(flashSize) + ",\"chip_revision\":" + String(chip.revision) +
      ",\"partition_entries_sha256\":\"" + fingerprint + "\"}";
    server.send(200, "application/json", body);
  });
  server.on("/ota", HTTP_POST, []() {
    if (!authenticated()) { server.send(401, "application/json", "{}"); return; }
    if (!ready) {
      server.send(400, "application/json", "{\"ok\":false}");
      Serial.println(failure);
      abortUpdate();
      return;
    }
    server.send(200, "application/json", "{\"ok\":true}");
    delay(750);
    ESP.restart();
  }, receiveFirmware);
  server.begin();
  Serial.print("OTA AP: ");
  Serial.println(WiFi.softAPIP());
}

void loop() {
  server.handleClient();
  delay(2);
}

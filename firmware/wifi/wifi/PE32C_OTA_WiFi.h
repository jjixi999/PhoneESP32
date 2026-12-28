// PE32C Wi-Fi update service. Keep this file and its two calls in every firmware
// you install over Wi-Fi, or the next update will need a USB cable.
#pragma once
#include <WiFi.h>
#include <ESPmDNS.h>
#include <Update.h>
#include <Preferences.h>
#include <esp_ota_ops.h>
#include <esp_partition.h>
#include <esp_random.h>
#include <mbedtls/md.h>

class Pe32cWifiOta {
 public:
  // Returns the device key, creating a random one in NVS on first boot.
  static String deviceKey() {
    Preferences p;
    p.begin("pe32c", false);
    String key = p.getString("key", "");
    if (key.length() < 8) {
      char buf[17];
      snprintf(buf, sizeof buf, "%08lx%04lx", (unsigned long)esp_random(), (unsigned long)(esp_random() & 0xffff));
      key = buf;
      p.putString("key", key);
    }
    p.end();
    return key;
  }

  // Call after Wi-Fi is up (station or access point).
  void begin(const String &name, const String &key) {
    name_ = name;
    key_ = key;
    newNonce();
    server_.begin();
    if (MDNS.begin(name.c_str())) MDNS.addService("pe32c", "tcp", 80);
  }

  // Call often from loop().
  void handle() {
    WiFiClient c = server_.accept();
    if (!c) return;
    c.setTimeout(5000);
    String request = line(c);
    size_t size = 0;
    String sha, auth;
    for (int i = 0; i < 40; i++) {
      String h = line(c);
      if (h.length() == 0) break;
      int colon = h.indexOf(':');
      if (colon < 0) continue;
      String k = h.substring(0, colon), v = h.substring(colon + 1);
      k.toLowerCase();
      v.trim();
      if (k == "x-pe32c-size") size = strtoul(v.c_str(), nullptr, 10);
      else if (k == "x-pe32c-sha256") sha = v;
      else if (k == "x-pe32c-auth") auth = v;
    }
    if (request.startsWith("GET /pe32c/info ")) reply(c, 200, info());
    else if (request.startsWith("POST /pe32c/update ")) update(c, size, sha, auth);
    else reply(c, 404, "{\"ok\":false}");
    c.stop();
  }

 private:
  WiFiServer server_{80};
  String name_, key_, nonce_;

  static String hex(const uint8_t *d, size_t n) {
    String s;
    char b[3];
    for (size_t i = 0; i < n; i++) {
      snprintf(b, sizeof b, "%02x", d[i]);
      s += b;
    }
    return s;
  }

  void newNonce() {
    uint8_t r[16];
    esp_fill_random(r, sizeof r);
    nonce_ = hex(r, sizeof r);
  }

  static String line(WiFiClient &c) {
    String s = c.readStringUntil('\n');
    s.trim();
    return s;
  }

  String info() {
    uint8_t digest[32] = {0};
    esp_partition_get_sha256(esp_ota_get_running_partition(), digest);
    const esp_partition_t *next = esp_ota_get_next_update_partition(nullptr);
    return String("{\"proto\":1,\"lib\":\"PE32C_OTA_WIFI_V1\",\"name\":\"") + name_ + "\",\"chip\":\"" + CONFIG_IDF_TARGET +
           "\",\"app_sha256\":\"" + hex(digest, 32) + "\",\"slot_size\":" + String(next ? next->size : 0) +
           ",\"flash_size\":" + String(ESP.getFlashChipSize()) + ",\"nonce\":\"" + nonce_ + "\"}";
  }

  static void reply(WiFiClient &c, int code, const String &body) {
    c.printf("HTTP/1.1 %d X\r\nContent-Type: application/json\r\nContent-Length: %u\r\nConnection: close\r\n\r\n",
             code, (unsigned)body.length());
    c.print(body);
    c.flush();
  }

  bool authorised(size_t size, const String &sha, const String &auth) {
    String msg = nonce_ + ":" + String(size) + ":" + sha;
    uint8_t mac[32];
    mbedtls_md_hmac(mbedtls_md_info_from_type(MBEDTLS_MD_SHA256), (const uint8_t *)key_.c_str(), key_.length(),
                    (const uint8_t *)msg.c_str(), msg.length(), mac);
    String want = hex(mac, 32);
    if (auth.length() != want.length()) return false;
    uint8_t diff = 0;
    for (size_t i = 0; i < want.length(); i++) diff |= want[i] ^ auth[i];
    return diff == 0;
  }

  // Reads away a refused upload, so the phone receives the reason instead of a reset.
  static void drain(WiFiClient &c, size_t size) {
    uint8_t junk[512];
    size_t got = 0;
    uint32_t last = millis();
    while (got < size && got < 4 * 1024 * 1024 && millis() - last < 3000) {
      int n = c.read(junk, min(sizeof junk, size - got));
      if (n > 0) {
        got += n;
        last = millis();
      } else delay(1);
    }
  }

  void update(WiFiClient &c, size_t size, const String &sha, const String &auth) {
    const esp_partition_t *next = esp_ota_get_next_update_partition(nullptr);
    if (!authorised(size, sha, auth)) {
      delay(1000);  // slows key guessing
      drain(c, size);
      newNonce();
      reply(c, 401, "{\"ok\":false,\"error\":\"wrong key\"}");
      return;
    }
    newNonce();
    if (!next || size == 0 || size > next->size || !Update.begin(size)) {
      drain(c, size);
      reply(c, 400, "{\"ok\":false,\"error\":\"does not fit the OTA partition\"}");
      return;
    }
    mbedtls_md_context_t ctx;
    mbedtls_md_init(&ctx);
    mbedtls_md_setup(&ctx, mbedtls_md_info_from_type(MBEDTLS_MD_SHA256), 0);
    mbedtls_md_starts(&ctx);
    static uint8_t buf[2048];
    size_t got = 0;
    uint32_t last = millis();
    while (got < size && millis() - last < 10000) {
      int n = c.read(buf, min(sizeof buf, size - got));
      if (n <= 0) {
        if (!c.connected() && !c.available()) break;
        delay(1);
        continue;
      }
      if (Update.write(buf, n) != (size_t)n) break;
      mbedtls_md_update(&ctx, buf, n);
      got += n;
      last = millis();
    }
    uint8_t digest[32];
    mbedtls_md_finish(&ctx, digest);
    mbedtls_md_free(&ctx);
    // Only switch boot partition once every byte arrived and the hash matches.
    if (got != size || !hex(digest, 32).equalsIgnoreCase(sha) || !Update.end(true)) {
      Update.abort();
      reply(c, 400, "{\"ok\":false,\"error\":\"transfer or verification failed\"}");
      return;
    }
    reply(c, 200, "{\"ok\":true}");
    c.stop();
    delay(800);
    ESP.restart();
  }
};

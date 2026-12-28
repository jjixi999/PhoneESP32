// PE32C Bluetooth LE update service. Keep this file and its begin()/handle() calls in every
// firmware you install over Bluetooth, or the next update will need a USB cable.
#pragma once
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLE2902.h>
#include <Update.h>
#include <Preferences.h>
#include <esp_ota_ops.h>
#include <esp_partition.h>
#include <esp_random.h>
#include <mbedtls/md.h>

#define PE32C_UUID(n) "50453332-4300-4f54-a000-00000000000" n

class Pe32cBleOta : public BLECharacteristicCallbacks, public BLEServerCallbacks {
 public:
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

  void begin(const String &name) {
    name_ = name;
    BLEDevice::init(name.c_str());
    BLEDevice::setMTU(247);
    key_ = deviceKey();  // after init, so the radio feeds the random generator
    newNonce();
    BLEServer *server = BLEDevice::createServer();
    server->setCallbacks(this);
    BLEService *service = server->createService(PE32C_UUID("0"));
    control_ = service->createCharacteristic(PE32C_UUID("1"),
        BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_NOTIFY);
    control_->addDescriptor(new BLE2902());
    control_->setCallbacks(this);
    data_ = service->createCharacteristic(PE32C_UUID("2"), BLECharacteristic::PROPERTY_WRITE_NR);
    data_->setCallbacks(this);
    info_ = service->createCharacteristic(PE32C_UUID("3"), BLECharacteristic::PROPERTY_READ);
    info_->setCallbacks(this);
    service->start();
    BLEAdvertising *adv = BLEDevice::getAdvertising();
    adv->addServiceUUID(PE32C_UUID("0"));
    adv->setScanResponse(true);
    BLEDevice::startAdvertising();
  }

  const String &key() const { return key_; }

  // Call often from loop(): restarts into new firmware once the app has been told.
  void handle() {
    if (restartAt_ && millis() > restartAt_) ESP.restart();
  }

  void onDisconnect(BLEServer *) override {
    abortUpdate();
    BLEDevice::startAdvertising();
  }

  void onRead(BLECharacteristic *c) override {
    if (c != info_) return;
    uint8_t digest[32] = {0};
    esp_partition_get_sha256(esp_ota_get_running_partition(), digest);
    const esp_partition_t *next = esp_ota_get_next_update_partition(nullptr);
    String json = String("{\"proto\":1,\"lib\":\"PE32C_OTA_BLE_V1\",\"name\":\"") + name_ + "\",\"chip\":\"" + CONFIG_IDF_TARGET +
        "\",\"app_sha256\":\"" + hex(digest, 32) + "\",\"slot_size\":" + String(next ? next->size : 0) +
        ",\"flash_size\":" + String(ESP.getFlashChipSize()) + ",\"nonce\":\"" + nonce_ + "\"}";
    info_->setValue((uint8_t *)json.c_str(), json.length());
  }

  void onWrite(BLECharacteristic *c) override {
    uint8_t *d = c->getData();
    size_t n = c->getLength();
    if (c == control_) command(d, n);
    else if (c == data_) chunk(d, n);
  }

 private:
  BLECharacteristic *control_ = nullptr, *data_ = nullptr, *info_ = nullptr;
  String name_, key_, nonce_;
  mbedtls_md_context_t ctx_;
  bool active_ = false, asked_ = false;
  size_t size_ = 0, received_ = 0, reported_ = 0;
  uint8_t expected_[32];
  uint32_t restartAt_ = 0;

  static uint32_t u32(const uint8_t *d) {
    return d[0] | (d[1] << 8) | (d[2] << 16) | ((uint32_t)d[3] << 24);
  }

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

  void say(uint8_t code) {
    uint8_t m[5] = {code, (uint8_t)received_, (uint8_t)(received_ >> 8), (uint8_t)(received_ >> 16), (uint8_t)(received_ >> 24)};
    control_->setValue(m, sizeof m);
    control_->notify();
  }

  void abortUpdate() {
    if (!active_) return;
    active_ = false;
    Update.abort();
    mbedtls_md_free(&ctx_);
  }

  void command(const uint8_t *d, size_t n) {
    if (n == 0) return;
    if (d[0] == 1 && n == 69) {  // BEGIN: size, sha256, hmac
      abortUpdate();
      received_ = reported_ = 0;
      asked_ = false;
      size_ = u32(d + 1);
      memcpy(expected_, d + 5, 32);
      String msg = nonce_ + ":" + String(size_) + ":" + hex(expected_, 32);
      uint8_t mac[32];
      mbedtls_md_hmac(mbedtls_md_info_from_type(MBEDTLS_MD_SHA256), (const uint8_t *)key_.c_str(), key_.length(),
                      (const uint8_t *)msg.c_str(), msg.length(), mac);
      uint8_t diff = 0;
      for (int i = 0; i < 32; i++) diff |= mac[i] ^ d[37 + i];
      newNonce();
      if (diff) {
        delay(1000);
        say(0x80);
        return;
      }
      const esp_partition_t *next = esp_ota_get_next_update_partition(nullptr);
      if (!next || size_ == 0 || size_ > next->size || !Update.begin(size_)) {
        say(0x81);
        return;
      }
      mbedtls_md_init(&ctx_);
      mbedtls_md_setup(&ctx_, mbedtls_md_info_from_type(MBEDTLS_MD_SHA256), 0);
      mbedtls_md_starts(&ctx_);
      active_ = true;
      say(0x00);
    } else if (d[0] == 2) {  // END
      if (!active_) {
        say(0x84);
        return;
      }
      uint8_t digest[32];
      mbedtls_md_finish(&ctx_, digest);
      mbedtls_md_free(&ctx_);
      active_ = false;
      if (received_ != size_ || memcmp(digest, expected_, 32) != 0 || !Update.end(true)) {
        Update.abort();
        say(0x83);
        return;
      }
      say(0x02);
      restartAt_ = millis() + 1500;
    } else if (d[0] == 3) {
      abortUpdate();
    }
  }

  void chunk(uint8_t *d, size_t n) {
    if (!active_ || n < 5) return;
    if (u32(d) != received_ || received_ + n - 4 > size_) {
      if (!asked_) {
        asked_ = true;
        say(0x03);
      }
      return;
    }
    asked_ = false;
    if (Update.write(d + 4, n - 4) != n - 4) {
      abortUpdate();
      say(0x82);
      return;
    }
    mbedtls_md_update(&ctx_, d + 4, n - 4);
    received_ += n - 4;
    if (received_ - reported_ >= 4096 || received_ == size_) {
      reported_ = received_;
      say(0x01);
    }
  }
};

// MemoryLink e-ink frame for an ESP32 with a TWE0368NW34 (E Ink Spectra 6,
// 528 x 792) on a DESPI-C02 adapter.
//
// Each wake-up: connect to Wi-Fi, ask the server for the frame's state,
// pick the photo to show (the chosen photo, or the next one of the
// slideshow), stream it from the server (already scaled, turned and
// dithered to the panel's colours, format raw4) straight to the panel,
// report what is shown, then deep sleep for the slideshow interval.
//
// The splash screen is only shown when the server can't be reached at
// power-on (or nothing was ever shown); during a later outage the last
// photo simply stays on the screen.

#include <Arduino.h>
#include <ArduinoJson.h>
#include <HTTPClient.h>
#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <esp_sleep.h>

#if __has_include("config.h")
#include "config.h"
#else
#warning "No src/config.h: using config.example.h (copy it to config.h and fill it in)"
#include "config.example.h"
#endif

#include "epd_spectra6.h"

#define FIRMWARE_VERSION_CODE 1
#define FIRMWARE_VERSION_NAME "0.1.0"

// Splash images (palette indices, raw4), embedded from data/ by PlatformIO.
extern const uint8_t splash_portrait_start[] asm("_binary_data_splash_portrait_bin_start");
extern const uint8_t splash_landscape_start[] asm("_binary_data_splash_landscape_bin_start");

// Kept in RTC memory across deep sleep.
RTC_DATA_ATTR int32_t lastImageId = -1;     // photo on the screen (-1: none / splash)
RTC_DATA_ATTR bool splashOnScreen = false;
RTC_DATA_ATTR uint32_t wakeCount = 0;

static EpdSpectra6 epd(PIN_SCK, PIN_MOSI, PIN_CS, PIN_DC, PIN_RST, PIN_BUSY, SPI_HZ);
static const uint8_t panelCodes[] = PANEL_CODES;
static uint8_t byteMap[256];  // two palette indices -> two panel colour codes
static String frameId;

// ---- helpers ---------------------------------------------------------------

static void buildByteMap() {
    const size_t n = sizeof(panelCodes);
    for (int b = 0; b < 256; b++) {
        uint8_t hi = b >> 4, lo = b & 0x0F;
        uint8_t ch = hi < n ? panelCodes[hi] : panelCodes[1];  // unknown: white
        uint8_t cl = lo < n ? panelCodes[lo] : panelCodes[1];
        byteMap[b] = (ch << 4) | cl;
    }
}

static String urlEncode(const String& s) {
    String out;
    const char* hex = "0123456789ABCDEF";
    for (size_t i = 0; i < s.length(); i++) {
        char c = s[i];
        if (isalnum((unsigned char)c) || c == '-' || c == '_' || c == '.' || c == '~') {
            out += c;
        } else {
            out += '%';
            out += hex[(c >> 4) & 0x0F];
            out += hex[c & 0x0F];
        }
    }
    return out;
}

static void deepSleep(uint32_t seconds) {
    Serial.printf("Sleeping %lu s\n", (unsigned long)seconds);
    Serial.flush();
    WiFi.disconnect(true);
    WiFi.mode(WIFI_OFF);
    esp_sleep_enable_timer_wakeup((uint64_t)seconds * 1000000ULL);
    esp_deep_sleep_start();
}

static bool connectWifi() {
    WiFi.mode(WIFI_STA);
    WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
    uint32_t start = millis();
    while (WiFi.status() != WL_CONNECTED) {
        if (millis() - start > WIFI_TIMEOUT_MS) {
            Serial.println("Wi-Fi: no connection");
            return false;
        }
        delay(200);
    }
    Serial.printf("Wi-Fi: %s\n", WiFi.localIP().toString().c_str());
    return true;
}

// An HTTP(S) request to the server, with Basic auth if configured.
struct ServerRequest {
    WiFiClientSecure tls;
    WiFiClient plain;
    HTTPClient http;

    bool begin(const String& path) {
        String url = String(SERVER_URL) + path;
        bool ok;
        if (url.startsWith("https://")) {
            const char* ca = SERVER_CA_CERT;
            if (ca) tls.setCACert(ca);
            else tls.setInsecure();
            ok = http.begin(tls, url);
        } else {
            ok = http.begin(plain, url);
        }
        if (!ok) return false;
        http.useHTTP10(true);  // no chunked encoding, so the body can be streamed
        http.setTimeout(20000);
        if (strlen(SERVER_USER) > 0) http.setAuthorization(SERVER_USER, SERVER_PASSWORD);
        return true;
    }
};

static String framePath(const String& path) {
    return path + (path.indexOf('?') >= 0 ? "&" : "?") + "frame_id=" + urlEncode(frameId);
}

// Logical screen size as the frame is seen (the server lays photos out for it).
static uint16_t screenWidth() {
    return (PANEL_ROTATION % 180) ? EpdSpectra6::HEIGHT : EpdSpectra6::WIDTH;
}
static uint16_t screenHeight() {
    return (PANEL_ROTATION % 180) ? EpdSpectra6::WIDTH : EpdSpectra6::HEIGHT;
}

// ---- talking to the server ---------------------------------------------------

struct FrameState {
    bool ok = false;
    String mode;
    uint32_t interval = 600;
    bool random = false;
    int32_t single = -1;
    std::vector<int32_t> images;
};

static FrameState fetchState() {
    FrameState st;
    ServerRequest req;
    if (!req.begin(framePath("/api/frame/current"))) return st;
    int code = req.http.GET();
    if (code != 200) {
        Serial.printf("State: HTTP %d\n", code);
        req.http.end();
        return st;
    }
    // Only what the frame needs (the library list can be long).
    JsonDocument filter;
    filter["mode"] = true;
    filter["interval_seconds"] = true;
    filter["random"] = true;
    filter["image"]["id"] = true;
    filter["images"][0]["id"] = true;
    JsonDocument doc;
    DeserializationError err =
        deserializeJson(doc, req.http.getStream(), DeserializationOption::Filter(filter));
    req.http.end();
    if (err) {
        Serial.printf("State: %s\n", err.c_str());
        return st;
    }
    st.mode = doc["mode"] | "slideshow";
    st.interval = doc["interval_seconds"] | 600;
    st.random = doc["random"] | false;
    if (!doc["image"].isNull()) st.single = doc["image"]["id"] | -1;
    for (JsonVariant v : doc["images"].as<JsonArray>()) st.images.push_back(v["id"] | -1);
    st.ok = true;
    Serial.printf("State: %s, %u photos, every %lu s\n", st.mode.c_str(), (unsigned)st.images.size(),
                  (unsigned long)st.interval);
    return st;
}

static int32_t pickImage(const FrameState& st) {
    if (st.mode == "single" && st.single >= 0) return st.single;
    if (st.images.empty()) return -1;
    size_t n = st.images.size();
    if (st.random) {
        if (n == 1) return st.images[0];
        int32_t pick;
        do {
            pick = st.images[esp_random() % n];
        } while (pick == lastImageId);
        return pick;
    }
    for (size_t i = 0; i < n; i++) {
        if (st.images[i] == lastImageId) return st.images[(i + 1) % n];
    }
    return st.images[0];
}

// Stream the photo from the server to the panel and show it.
static bool showImage(int32_t id) {
    ServerRequest req;
    String path = "/api/frame/image/" + String(id) + "?format=raw4&rotate=" + String(PANEL_ROTATION);
    if (!req.begin(framePath(path))) return false;
    int code = req.http.GET();
    if (code != 200) {
        Serial.printf("Photo %ld: HTTP %d\n", (long)id, code);
        req.http.end();
        return false;
    }
    int length = req.http.getSize();
    if (length >= 0 && (uint32_t)length != EpdSpectra6::BYTES) {
        Serial.printf("Photo %ld: %d bytes, expected %lu (does the server know the panel size?)\n",
                      (long)id, length, (unsigned long)EpdSpectra6::BYTES);
        req.http.end();
        return false;
    }
    if (!epd.begin()) {
        Serial.println("Panel does not respond");
        req.http.end();
        return false;
    }
    epd.startImage();
    WiFiClient* stream = req.http.getStreamPtr();
    static uint8_t buf[2048];
    uint32_t received = 0;
    uint32_t lastData = millis();
    while (received < EpdSpectra6::BYTES) {
        size_t want = min((uint32_t)sizeof(buf), EpdSpectra6::BYTES - received);
        int got = stream->readBytes(buf, want);
        if (got <= 0) {
            if (!req.http.connected() || millis() - lastData > 20000) break;
            delay(5);
            continue;
        }
        lastData = millis();
        for (int i = 0; i < got; i++) buf[i] = byteMap[buf[i]];
        epd.send(buf, got);
        received += got;
    }
    req.http.end();
    if (received != EpdSpectra6::BYTES) {
        // Don't show half a picture: the old one stays.
        Serial.printf("Photo %ld: only %lu of %lu bytes\n", (long)id, (unsigned long)received,
                      (unsigned long)EpdSpectra6::BYTES);
        epd.sleep();
        return false;
    }
    Serial.printf("Photo %ld: refreshing\n", (long)id);
    bool ok = epd.refresh();
    epd.sleep();
    return ok;
}

static void showSplash() {
    Serial.println("Showing the splash");
    if (!epd.begin()) {
        Serial.println("Panel does not respond");
        return;
    }
    const bool landscape = PANEL_ROTATION % 180;
    const uint8_t* src = landscape ? splash_landscape_start : splash_portrait_start;
    // The images are stored for 0 and 90 degrees; 180 and 270 are the same
    // read backwards (pixel order reversed: bytes and nibbles).
    const bool reversed = PANEL_ROTATION >= 180;
    epd.startImage();
    static uint8_t buf[2048];
    for (uint32_t pos = 0; pos < EpdSpectra6::BYTES; pos += sizeof(buf)) {
        size_t n = min((uint32_t)sizeof(buf), EpdSpectra6::BYTES - pos);
        for (size_t i = 0; i < n; i++) {
            uint8_t b = reversed ? src[EpdSpectra6::BYTES - 1 - (pos + i)] : src[pos + i];
            if (reversed) b = (b << 4) | (b >> 4);
            buf[i] = byteMap[b];
        }
        epd.send(buf, n);
    }
    epd.refresh();
    epd.sleep();
}

static void reportShown(int32_t id) {
    ServerRequest req;
    if (!req.begin(framePath("/api/frame/shown"))) return;
    req.http.addHeader("Content-Type", "application/json");
    int code = req.http.POST("{\"image_id\":" + String(id) + "}");
    Serial.printf("Shown %ld: HTTP %d\n", (long)id, code);
    req.http.end();
}

static void heartbeat(uint32_t sleepSeconds) {
    String path = "/api/frame/heartbeat?platform=esp32&display_type=eink";
    path += "&display_colors=" + urlEncode(PANEL_COLORS);
    path += "&screen_width=" + String(screenWidth()) + "&screen_height=" + String(screenHeight());
    path += "&version_code=" + String(FIRMWARE_VERSION_CODE);
    path += "&version_name=" + urlEncode(FIRMWARE_VERSION_NAME);
    path += "&device_model=" + urlEncode("ESP32 + TWE0368NW34 (Spectra 6, DESPI-C02)");
    path += "&os_version=" + urlEncode(String("ESP-IDF ") + ESP.getSdkVersion());
    path += "&sleep_seconds=" + String(sleepSeconds);
    path += "&asleep=false";
    ServerRequest req;
    if (!req.begin(framePath(path))) return;
    int code = req.http.POST("");
    Serial.printf("Heartbeat: HTTP %d\n", code);
    req.http.end();
}

// ---- main ------------------------------------------------------------------

void setup() {
    Serial.begin(115200);
    delay(50);
    wakeCount++;
    const uint32_t started = millis();
    const bool coldStart = esp_reset_reason() != ESP_RST_DEEPSLEEP;
    if (coldStart) {
        lastImageId = -1;
        splashOnScreen = false;
    }
    Serial.printf("\nMemoryLink e-ink frame %s, wake %lu%s\n", FIRMWARE_VERSION_NAME, (unsigned long)wakeCount,
                  coldStart ? " (power-on)" : "");
    buildByteMap();
    frameId = FRAME_ID;
    if (frameId.length() == 0) {
        uint64_t mac = ESP.getEfuseMac();
        char id[32];
        snprintf(id, sizeof(id), "esp32-%012llx", (unsigned long long)mac);
        frameId = id;
    }

    FrameState st;
    if (connectWifi()) st = fetchState();
    if (!st.ok) {
        // No server: the splash, but only if nothing else is on the screen
        // (power-on); otherwise the last photo stays. Try again later.
        if (lastImageId < 0 && !splashOnScreen) {
            showSplash();
            splashOnScreen = true;
        }
        deepSleep(RETRY_SECONDS);
    }

    uint32_t interval = max((uint32_t)MIN_SLEEP_SECONDS, st.interval);
    int32_t id = pickImage(st);
    if (id >= 0 && id != lastImageId) {
        if (showImage(id)) {
            lastImageId = id;
            splashOnScreen = false;
            reportShown(id);
        }
    } else if (id >= 0) {
        Serial.printf("Photo %ld is already on the screen\n", (long)id);
    } else {
        Serial.println("No photos to show");
    }

    uint32_t spent = (millis() - started) / 1000;
    uint32_t sleepFor = interval > spent + 10 ? interval - spent : 10;
    heartbeat(sleepFor);
    deepSleep(sleepFor);
}

void loop() {
    // Not reached: setup() ends in deep sleep.
}

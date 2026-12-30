// MemoryLink e-ink frame for an ESP32 or ESP8266 with a TWE0368NW58 (sold
// as TWE0368NW34; E Ink Spectra 6, 528 x 792) on a DESPI-C02 adapter.
// The panel scans landscape (528 lines of 792); the rotation setting turns photos
// to fit.
//
// Each wake-up: connect to Wi-Fi, ask the server for the frame's state,
// pick the photo to show (the chosen photo, or the next one of the
// slideshow), stream it from the server (already scaled, turned and
// dithered to the panel's colours, format raw4) to the panel (twice: the
// panel draws a picture in two passes; the second is kept in RAM, or on an
// ESP8266, with too little RAM, the photo is simply fetched twice),
// report what is shown, tell the server when it will check in again, then
// deep sleep until then.
//
// The splash screen is only shown when the server can't be reached at
// power-on (or nothing was ever shown), with a box saying what went wrong
// (Wi-Fi network not found, wrong password, no DHCP, DNS, no connection,
// login refused, no reply). During a later outage the last photo simply
// stays on the screen.

#include <Arduino.h>
#include <ArduinoJson.h>
#ifdef ESP8266
#include <ESP8266HTTPClient.h>
#include <ESP8266WiFi.h>
#include <Updater.h>
#include <WiFiClientSecureBearSSL.h>
#include <user_interface.h>

#include <sys/time.h>
#include <time.h>

#include <memory>
#define FW_PLATFORM "esp8266"
// The boot ROM's own speed: its start-up line and the firmware's log are
// then both readable (pio device monitor uses monitor_speed = 74880).
#define SERIAL_BAUD 74880
#define FW_CHIP "ESP8266"
#include <StreamString.h>
// The updater's error as text (printError: in every ESP8266 core version;
// getErrorString() only in newer ones).
static String updateErrorText() {
    StreamString text;
    Update.printError(text);
    text.trim();
    return text;
}
#define UPDATE_ERROR() updateErrorText()
#else
#include <HTTPClient.h>
#include <Update.h>
#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <driver/gpio.h>
#include <esp_sleep.h>
#include <mbedtls/x509_crt.h>
#include <Preferences.h>
#include <sys/time.h>
#define SERIAL_BAUD 115200
#if CONFIG_IDF_TARGET_ESP32C3
// ESP32-C3 (e.g. a "C3 Super Mini"): another processor (RISC-V), so its
// own firmware target; the log goes over its built-in USB.
#define FW_PLATFORM "esp32c3"
#define FW_CHIP "ESP32-C3"
#define BOOT_PIN 9  // the BOOT button
#elif CONFIG_IDF_TARGET_ESP32S3
#define FW_PLATFORM "esp32s3"
#define FW_CHIP "ESP32-S3"
#define BOOT_PIN 0  // the BOOT button
#else
#define FW_PLATFORM "esp32"
#define FW_CHIP "ESP32"
#define BOOT_PIN 0  // the BOOT button
#endif
#define UPDATE_ERROR() String(Update.errorString())
#endif

// MEMORYLINK_HAS_CONFIG: set by tools/build_flags.py when src/config.h
// exists (__has_include would also find the ESP8266 core's own config.h).
#if defined(MEMORYLINK_HAS_CONFIG)
#include "config.h"
#define FW_GENERIC 0
#else
// A generic build (GitHub Actions): no settings of its own. It uses the
// ones the frame has in NVS, or opens the setup page.
#include "config.example.h"
#define FW_GENERIC 1
#endif

#if !defined(CONFIG_VERSION) || CONFIG_VERSION < 5
#error "src/config.h is older than firmware 0.3.2: PANEL_ROTATION counts from the panel's landscape scan order (portrait with the FPC at the top is 270). Compare with config.example.h, then set CONFIG_VERSION 5."
#endif
#ifndef PANEL_SCAN
#define PANEL_SCAN 3
#endif
#ifndef NTP_SERVER
#define NTP_SERVER ""
#endif
#ifndef PANEL_FALLBACK_TEMP
#define PANEL_FALLBACK_TEMP 20
#endif

#include "epd_spectra6.h"
#include "settings.h"
#include "setup_portal.h"
#include "text_box.h"

#define FIRMWARE_VERSION_CODE 13
#define FIRMWARE_VERSION_NAME "0.7.2"

// Found by the server in an uploaded firmware.bin: version and target.
#define FW_STR2(x) #x
#define FW_STR(x) FW_STR2(x)
// The last field says whether this build carries its own settings (custom,
// from a config.h) or not (generic: the server only offers it to frames
// whose settings are in NVS).
__attribute__((used)) static const char FIRMWARE_MARKER[] =
    "MemoryLinkFW:" FW_STR(FIRMWARE_VERSION_CODE) ":" FIRMWARE_VERSION_NAME ":" FW_PLATFORM "-eink:"
#if FW_GENERIC
    "generic";
#else
    "custom";
#endif

// The datasheet suggests updating the panel at least once a day: what is on
// the screen is redrawn when it hasn't been for this long (a little under a
// day, so a frame waking every 24 h redraws every time).
#define DAILY_REFRESH_SECONDS (24 * 3600)
#define REFRESH_DUE_SECONDS (23 * 3600)

// Splash images (palette indices, raw4), embedded from data/ by PlatformIO.
extern const uint8_t splash_portrait_start[] asm("_binary_data_splash_portrait_bin_start");
extern const uint8_t splash_landscape_start[] asm("_binary_data_splash_landscape_bin_start");

// Why the frame couldn't get its photo.
enum ErrorCode : uint8_t {
    ERR_NONE = 0,
    ERR_WIFI_NOT_FOUND,  // the network (SSID) isn't there
    ERR_WIFI_AUTH,       // the network refused the password
    ERR_WIFI_NO_IP,      // connected, but no address from DHCP
    ERR_WIFI_OTHER,      // some other Wi-Fi failure (reason code in detail)
    ERR_DNS,             // the server's name can't be looked up
    ERR_CONNECT,         // no connection to the server (TCP or TLS)
    ERR_AUTH,            // the server refused the login (401/403)
    ERR_NO_REPLY,        // connected, but no (complete) answer
    ERR_HTTP,            // the server answered with an error status
    ERR_BAD_REPLY,       // the answer wasn't what the frame expects
    ERR_SETUP,           // not an error: the setup page is open
    ERR_TIME,            // no clock (NTP) to check the server's certificate (ESP8266)
};

struct Failure {
    ErrorCode code = ERR_NONE;
    int detail = 0;  // Wi-Fi reason, HTTP status or HTTPClient error
};

// Kept in RTC memory across deep sleep (on the ESP32 as it is; the ESP8266
// copies it to and from its RTC user memory, with a checksum).
struct RtcState {
    uint32_t magic;
    int32_t lastImageId;   // photo on the screen (-1: none / splash)
    uint8_t splashOnScreen;
    uint8_t splashError;   // the error shown on the splash
    uint8_t spare[2];
    int32_t splashDetail;
    uint32_t wakeCount;
    int64_t lastRefreshAt;  // on rtcSeconds()
    int64_t clock;          // ESP8266: seconds counted at this wake-up (sleep included)
    uint32_t sleepLeft;     // ESP8266: still to sleep after this short hop
    // Quick Wi-Fi: the access point and the address DHCP gave (see connectWifi).
    uint8_t bssid[6];
    uint8_t channel;        // 0: nothing remembered
    uint8_t tlsRecords;     // 0: not asked yet, 1: small records, 2: full-size
    uint32_t ip, gateway, mask, dns;
    int64_t wifiAt;         // rtcSeconds() of the last DHCP
    int64_t epochOffset;    // ESP8266: real time minus rtcSeconds() (0: unknown)
    int64_t epochAt;        // ESP8266: rtcSeconds() of the last NTP answer
    uint32_t check;         // ESP8266: checksum of the above
};
static const uint32_t RTC_MAGIC = 0x4D4C4B31;  // "MLK1"
#ifdef ESP8266
static RtcState rtc;
#else
RTC_DATA_ATTR static RtcState rtc;  // set to its start values at power-on (rtcReset)
#endif

static void rtcReset() {
    memset(&rtc, 0, sizeof(rtc));
    rtc.magic = RTC_MAGIC;
    rtc.lastImageId = -1;
}
static int32_t& lastImageId = rtc.lastImageId;
static int32_t& splashDetail = rtc.splashDetail;
static uint32_t& wakeCount = rtc.wakeCount;
static int64_t& lastRefreshAt = rtc.lastRefreshAt;
static uint8_t& splashOnScreen = rtc.splashOnScreen;  // (bytes: same layout on both chips)
static uint8_t& splashError = rtc.splashError;

// Pins and scan direction come from the settings (set up in setup()).
static EpdSpectra6 epd(18, 23, 5, 17, 16, 4, SPI_HZ, 3);
static const uint8_t panelCodes[] = PANEL_CODES;
static String frameId;

// Buffers for streaming photos and the splash: small on the ESP8266, whose
// RAM Wi-Fi and TLS need.
#ifdef ESP8266
static const size_t STREAM_BUF = 512;
#else
static const size_t STREAM_BUF = 2048;
#endif

// ---- helpers ---------------------------------------------------------------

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

// The host name in the server URL ("https://name:port/..." -> "name").
static String serverHost() {
    String url = cfg.serverUrl;
    int start = url.indexOf("://");
    start = start < 0 ? 0 : start + 3;
    int end = start;
    while (end < (int)url.length() && url[end] != '/' && url[end] != ':') end++;
    return url.substring(start, end);
}

// Seconds on the RTC clock: counts on through deep sleep (from power-on; no
// real time needed). The ESP8266 keeps no time in deep sleep: it adds up
// how long it slept and was awake itself.
static int64_t rtcSeconds() {
#ifdef ESP8266
    return rtc.clock + millis() / 1000;
#else
    struct timeval tv;
    gettimeofday(&tv, nullptr);
    return tv.tv_sec;
#endif
}

#ifdef ESP8266
static uint32_t rtcChecksum(const RtcState& r) {
    const uint8_t* p = (const uint8_t*)&r;
    uint32_t h = 2166136261u;
    for (size_t i = 0; i < offsetof(RtcState, check); i++) h = (h ^ p[i]) * 16777619u;
    return h;
}

// The first 128 bytes of the RTC user memory belong to the boot loader
// (eboot: the command that installs an update over the air); ours start
// after them (offset in 4-byte words).
static const uint32_t RTC_OFFSET = 32;
static_assert(RTC_OFFSET * 4 + sizeof(RtcState) <= 512, "RTC user memory is 512 bytes");

static void rtcSave() {
    rtc.check = rtcChecksum(rtc);
    ESP.rtcUserMemoryWrite(RTC_OFFSET, (uint32_t*)&rtc, sizeof(rtc));
}

// False (and fresh values) after a power-on or if the memory was garbled.
static bool rtcLoad() {
    ESP.rtcUserMemoryRead(RTC_OFFSET, (uint32_t*)&rtc, sizeof(rtc));
    if (rtc.magic == RTC_MAGIC && rtc.check == rtcChecksum(rtc)) return true;
    rtcReset();
    return false;
}

// The ESP8266 sleeps at most about 3.5 hours at a time: a longer sleep is
// made of hops of HOP_SECONDS. In between it wakes for a moment with the
// radio off and goes straight back to sleep (see setup()).
static const uint32_t HOP_SECONDS = 3 * 3600;

static void hopSleep() {
    uint32_t hop = rtc.sleepLeft > HOP_SECONDS ? HOP_SECONDS : rtc.sleepLeft;
    rtc.sleepLeft -= hop;
    rtc.clock += millis() / 1000 + hop;  // the clock at the next wake-up
    rtcSave();
    // The radio stays off at the next wake-up if that is only a hop.
    ESP.deepSleep((uint64_t)hop * 1000000ULL, rtc.sleepLeft ? WAKE_RF_DISABLED : WAKE_RF_DEFAULT);
}
#endif

static uint32_t sinceRefresh() {
    int64_t d = rtcSeconds() - lastRefreshAt;
    return d > 0 ? (uint32_t)d : 0;
}

static bool refreshDue() {
    return sinceRefresh() >= REFRESH_DUE_SECONDS;
}

static void deepSleep(uint32_t seconds) {
    Serial.printf("Sleeping %lu s\n", (unsigned long)seconds);
    Serial.flush();
    WiFi.disconnect(true);
    WiFi.mode(WIFI_OFF);
#ifdef ESP8266
    // GPIO15 must be low when the ESP8266 starts, or it won't boot from its
    // flash (after deep sleep too). The panel driver leaves CS (D8) high;
    // the panel is asleep, so CS low without clock pulses does nothing.
    if (cfg.pinCs == 15) {
        pinMode(15, OUTPUT);
        digitalWrite(15, LOW);
    }
    rtc.sleepLeft = seconds;
    hopSleep();
#else
    esp_sleep_enable_timer_wakeup((uint64_t)seconds * 1000000ULL);
    esp_deep_sleep_start();
#endif
}

static uint32_t frameRandom() {
#ifdef ESP8266
    return ESP.random();
#else
    return esp_random();
#endif
}

// ---- Wi-Fi -------------------------------------------------------------------

static volatile bool wifiAssociated = false;  // ever joined the network this time
static volatile bool wifiGotIp = false;
static volatile int wifiReason = 0;           // last disconnect reason

#ifdef ESP8266
static WiFiEventHandler onConnected, onGotIp, onDisconnected;

static void watchWifi() {
    onConnected = WiFi.onStationModeConnected([](const WiFiEventStationModeConnected&) { wifiAssociated = true; });
    onGotIp = WiFi.onStationModeGotIP([](const WiFiEventStationModeGotIP&) { wifiGotIp = true; });
    onDisconnected = WiFi.onStationModeDisconnected(
        [](const WiFiEventStationModeDisconnected& e) { wifiReason = (int)e.reason; });
}
#else
static void onWifiEvent(WiFiEvent_t event, WiFiEventInfo_t info) {
    switch (event) {
        case ARDUINO_EVENT_WIFI_STA_CONNECTED:
            wifiAssociated = true;
            break;
        case ARDUINO_EVENT_WIFI_STA_GOT_IP:
            wifiGotIp = true;
            break;
        case ARDUINO_EVENT_WIFI_STA_DISCONNECTED:
            wifiReason = info.wifi_sta_disconnected.reason;
            break;
        default:
            break;
    }
}

static void watchWifi() {
    WiFi.onEvent(onWifiEvent);
}
#endif

// How long the address DHCP gave is reused without asking again (leases
// last longer; a fresh DHCP now and then keeps it honest).
static const int64_t WIFI_REUSE_SECONDS = 6 * 3600;

static bool waitForIp(uint32_t timeoutMs) {
    uint32_t start = millis();
    while (!wifiGotIp) {
        if (millis() - start > timeoutMs) return false;
        delay(20);
    }
    return true;
}

// Connect quickly with what the last wake-up learned: the access point and
// its channel (no scan) and the address DHCP gave (no DHCP). Saves one to
// three seconds of radio on every wake-up. Falls back to a normal
// connection if that doesn't work within a few seconds.
static bool quickConnect() {
    if (rtc.channel == 0 || rtcSeconds() - rtc.wifiAt > WIFI_REUSE_SECONDS) return false;
    WiFi.config(IPAddress(rtc.ip), IPAddress(rtc.gateway), IPAddress(rtc.mask), IPAddress(rtc.dns));
    WiFi.begin(cfg.wifiSsid.c_str(), cfg.wifiPassword.c_str(), rtc.channel, rtc.bssid);
    if (waitForIp(4000)) {
        Serial.printf("Wi-Fi: %s (quick, channel %u)\n", WiFi.localIP().toString().c_str(), rtc.channel);
        return true;
    }
    Serial.println("Wi-Fi: quick connect failed, connecting normally");
    rtc.channel = 0;
    WiFi.disconnect();
    WiFi.config(IPAddress((uint32_t)0), IPAddress((uint32_t)0), IPAddress((uint32_t)0));  // DHCP again
    wifiAssociated = false;
    wifiGotIp = false;
    wifiReason = 0;
    return false;
}

static Failure connectWifi() {
    Failure f;
    watchWifi();
#ifdef ESP8266
    WiFi.persistent(false);  // don't write the network to flash on every wake-up
#endif
    WiFi.mode(WIFI_STA);
    if (quickConnect()) return f;
    WiFi.begin(cfg.wifiSsid.c_str(), cfg.wifiPassword.c_str());
    if (waitForIp(WIFI_TIMEOUT_MS)) {
        Serial.printf("Wi-Fi: %s\n", WiFi.localIP().toString().c_str());
        // For the next wake-up.
        memcpy(rtc.bssid, WiFi.BSSID(), 6);
        rtc.channel = WiFi.channel();
        rtc.ip = (uint32_t)WiFi.localIP();
        rtc.gateway = (uint32_t)WiFi.gatewayIP();
        rtc.mask = (uint32_t)WiFi.subnetMask();
        rtc.dns = (uint32_t)WiFi.dnsIP(0);
        rtc.wifiAt = rtcSeconds();
        return f;
    }
    int reason = wifiReason;
    // Reason codes from esp_wifi_types.h (numbers, so they work with
    // every ESP-IDF version; the ESP8266 uses the same ones).
    if (wifiAssociated) {
        f.code = ERR_WIFI_NO_IP;
    } else if (reason == 201 || reason == 210 || reason == 211 || reason == 212) {
        f.code = ERR_WIFI_NOT_FOUND;  // NO_AP_FOUND (and variants)
    } else if (reason == 202 || reason == 15 || reason == 204 || reason == 14 || reason == 23 ||
               reason == 2) {
        f.code = ERR_WIFI_AUTH;  // AUTH_FAIL, 4-way/handshake timeout, MIC failure, 802.1X
    } else {
        f.code = ERR_WIFI_OTHER;
    }
    f.detail = reason;
    Serial.printf("Wi-Fi: failed (error %d, reason %d)\n", f.code, reason);
    return f;
}

// ---- talking to the server ---------------------------------------------------

#ifdef ESP8266
// BearSSL needs the time to check the server's certificate: from NTP, once
// per wake-up (only with a CA certificate set).
static bool clockSynced = false;

static bool syncClock() {
    if (clockSynced) return true;
    // Asked NTP less than a day ago: the frame's own second counter is
    // close enough for certificate dates (a few percent off at most).
    if (rtc.epochOffset != 0 && rtcSeconds() - rtc.epochAt < 24 * 3600) {
        struct timeval tv = {(time_t)(rtc.epochOffset + rtcSeconds()), 0};
        settimeofday(&tv, nullptr);
        clockSynced = true;
        return true;
    }
    // The configured server first, then a public pool, then the router
    // (many answer NTP themselves). The ESP8266 moves on to the next server
    // only after about 15 s without an answer.
    static String gateway;  // configTime keeps the pointers
    gateway = WiFi.gatewayIP().toString();
    const char* first = cfg.ntpServer.length() ? cfg.ntpServer.c_str() : "pool.ntp.org";
    const char* second = cfg.ntpServer.length() ? "pool.ntp.org" : "time.google.com";
    Serial.printf("Clock: asking NTP (%s, %s, %s)\n", first, second, gateway.c_str());
    configTime(0, 0, first, second, gateway.c_str());
    uint32_t start = millis();
    while (time(nullptr) < 1700000000) {
        if (millis() - start > 40000) {
            // Known from an earlier answer: the frame's own counter will do
            // for certificate dates (a few percent off per day at most).
            if (rtc.epochOffset != 0) {
                Serial.println("Clock: no answer from NTP, using the time from the last answer");
                struct timeval tv = {(time_t)(rtc.epochOffset + rtcSeconds()), 0};
                settimeofday(&tv, nullptr);
                clockSynced = true;
                return true;
            }
            Serial.println("Clock: no answer from NTP (UDP port 123 blocked? set NTP_SERVER or the setup "
                           "page's time server)");
            return false;
        }
        delay(100);
    }
    rtc.epochOffset = (int64_t)time(nullptr) - rtcSeconds();
    rtc.epochAt = rtcSeconds();
    clockSynced = true;
    time_t t = time(nullptr);
    Serial.printf("Clock: %s", asctime(gmtime(&t)));
    return true;
}
#endif

// An HTTP(S) request to the server, with Basic auth if configured.
struct ServerRequest {
#ifdef ESP8266
    std::unique_ptr<BearSSL::X509List> trust;  // declared first: freed last
    BearSSL::WiFiClientSecure tls;
#else
    WiFiClientSecure tls;
#endif
    WiFiClient plain;
    HTTPClient http;

    bool begin(const String& path) {
        String url = cfg.serverUrl + path;
        bool ok;
        if (url.startsWith("https://")) {
            const char* ca = cfg.caCert.length() ? cfg.caCert.c_str() : nullptr;
#ifdef ESP8266
            if (ca) {
                trust.reset(new BearSSL::X509List(ca));
                tls.setTrustAnchors(trust.get());
            } else {
                tls.setInsecure();
            }
            // Whether the server can do TLS with small (1 KB) records: then
            // BearSSL needs about 2 KB of buffers instead of 17 KB. Asked
            // once (an extra connection), remembered across deep sleep.
            if (rtc.tlsRecords == 0) {
                int port = 443;
                int colon = url.indexOf(':', 8), slash = url.indexOf('/', 8);
                if (colon > 0 && (slash < 0 || colon < slash)) port = url.substring(colon + 1).toInt();
                rtc.tlsRecords = tls.probeMaxFragmentLength(serverHost(), port, 1024) ? 1 : 2;
                Serial.printf("TLS: %s records\n", rtc.tlsRecords == 1 ? "small (1 KB)" : "full-size");
            }
            if (rtc.tlsRecords == 1) tls.setBufferSizes(1024, 1024);
#else
            if (ca) tls.setCACert(ca);
            else tls.setInsecure();
#endif
            ok = http.begin(tls, url);
        } else {
            ok = http.begin(plain, url);
        }
        if (!ok) return false;
        http.useHTTP10(true);  // no chunked encoding, so the body can be streamed
        http.setTimeout(20000);
        if (cfg.serverUser.length() > 0)
            http.setAuthorization(cfg.serverUser.c_str(), cfg.serverPassword.c_str());
        return true;
    }
};

// What an HTTPClient result means for the frame.
static Failure httpFailure(int code) {
    Failure f;
    f.detail = code;
    if (code == -1) {
        f.code = ERR_CONNECT;  // HTTPC_ERROR_CONNECTION_REFUSED/_FAILED: TCP or TLS
        rtc.tlsRecords = 0;    // ask the server again next time (it may have changed)
    }
    else if (code < 0) f.code = ERR_NO_REPLY;
    else if (code == 401 || code == 403) f.code = ERR_AUTH;
    else f.code = ERR_HTTP;
    return f;
}

static String framePath(const String& path) {
    return path + (path.indexOf('?') >= 0 ? "&" : "?") + "frame_id=" + urlEncode(frameId);
}

// Logical screen size as the frame is seen (the server lays photos out for it).
static uint16_t screenWidth() {
    return (cfg.rotation % 180) ? EpdSpectra6::HEIGHT : EpdSpectra6::WIDTH;
}
static uint16_t screenHeight() {
    return (cfg.rotation % 180) ? EpdSpectra6::WIDTH : EpdSpectra6::HEIGHT;
}

struct FrameState {
    Failure failure;
    String mode;
    uint32_t interval = 600;
    bool random = false;
    int32_t single = -1;
    std::vector<int32_t> images;
    // Firmware the server offers (version code 0: none).
    int32_t fwCode = 0;
    String fwName, fwUrl, fwMd5;
    uint32_t fwSize = 0;
    // From /api/frame/wake (0.7.0): a picture follows in the same answer.
    bool viaWake = false;
    bool oldServer = false;  // no /api/frame/wake: use the separate calls
    uint32_t sleep = 0;
    int32_t pictureId = -1;
    uint32_t pictureBytes = 0;
};

static FrameState fetchState() {
    FrameState st;
    // Look the name up first, so a DNS problem is told apart.
    IPAddress ip;
    String host = serverHost();
    if (!WiFi.hostByName(host.c_str(), ip)) {
        Serial.printf("DNS: can't find %s\n", host.c_str());
        st.failure.code = ERR_DNS;
        return st;
    }
    ServerRequest req;
    if (!req.begin(framePath("/api/frame/current"))) {
        st.failure.code = ERR_CONNECT;
        return st;
    }
    int code = req.http.GET();
    if (code != 200) {
        Serial.printf("State: HTTP %d\n", code);
        req.http.end();
        st.failure = httpFailure(code);
        return st;
    }
    // Only what the frame needs (the library list can be long).
    JsonDocument filter;
    filter["mode"] = true;
    filter["interval_seconds"] = true;
    filter["random"] = true;
    filter["image"]["id"] = true;
    filter["images"][0]["id"] = true;
    filter["firmware"] = true;
    JsonDocument doc;
    DeserializationError err =
        deserializeJson(doc, req.http.getStream(), DeserializationOption::Filter(filter));
    req.http.end();
    if (err) {
        Serial.printf("State: %s\n", err.c_str());
        st.failure.code = err == DeserializationError::IncompleteInput ? ERR_NO_REPLY : ERR_BAD_REPLY;
        return st;
    }
    st.mode = doc["mode"] | "slideshow";
    st.interval = doc["interval_seconds"] | 600;
    st.random = doc["random"] | false;
    if (!doc["image"].isNull()) st.single = doc["image"]["id"] | -1;
    for (JsonVariant v : doc["images"].as<JsonArray>()) st.images.push_back(v["id"] | -1);
    if (!doc["firmware"].isNull()) {
        st.fwCode = doc["firmware"]["version_code"] | 0;
        st.fwName = (const char*)(doc["firmware"]["version_name"] | "");
        st.fwUrl = (const char*)(doc["firmware"]["url"] | "");
        st.fwMd5 = (const char*)(doc["firmware"]["md5"] | "");
        st.fwSize = doc["firmware"]["size"] | 0;
    }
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
            pick = st.images[frameRandom() % n];
        } while (pick == lastImageId);
        return pick;
    }
    for (size_t i = 0; i < n; i++) {
        if (st.images[i] == lastImageId) return st.images[(i + 1) % n];
    }
    return st.images[0];
}

// Ask the server for the photo (raw4, turned for the panel). False if it
// can't be had or is the wrong size.
static bool openPhoto(int32_t id, ServerRequest& req) {
    String path = "/api/frame/image/" + String(id) + "?format=raw4&rotate=" + String(cfg.rotation);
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
    return true;
}

// Read the whole photo, handing it on in pieces of an even number of bytes.
// False (and req ended) if it stopped early.
template <typename Sink>
static bool readPhoto(int32_t id, ServerRequest& req, Sink sink) {
    WiFiClient* stream = req.http.getStreamPtr();
    static uint8_t buf[STREAM_BUF];
    size_t have = 0;  // an odd byte left over from the last read
    uint32_t received = 0;
    uint32_t lastData = millis();
    while (received < EpdSpectra6::BYTES) {
        size_t want = min((uint32_t)(sizeof(buf) - have), EpdSpectra6::BYTES - received);
        int got = stream->readBytes(buf + have, want);
        if (got <= 0) {
            if (!req.http.connected() || millis() - lastData > 20000) break;
            delay(5);
            continue;
        }
        yield();  // the ESP8266's watchdog
        lastData = millis();
        received += got;
        size_t n = have + got;
        size_t even = n & ~(size_t)1;
        sink(buf, even);
        have = n - even;
        if (have) buf[0] = buf[even];
    }
    req.http.end();
    if (received != EpdSpectra6::BYTES) {
        Serial.printf("Photo %ld: only %lu of %lu bytes\n", (long)id, (unsigned long)received,
                      (unsigned long)EpdSpectra6::BYTES);
        return false;
    }
    return true;
}

// The second pass, as the panel takes it, kept while the first is sent (in
// a few blocks: one block of 100 KB is rarely free next to Wi-Fi).
struct PassBuffer {
    static const int BLOCKS = 4;
    static const uint32_t BLOCK = EpdSpectra6::PASS_BYTES / BLOCKS;
    uint8_t* block[BLOCKS] = {};

    bool allocate() {
        for (int i = 0; i < BLOCKS; i++) {
            block[i] = (uint8_t*)malloc(BLOCK);
            if (!block[i]) {
                release();
                return false;
            }
        }
        return true;
    }
    void release() {
        for (int i = 0; i < BLOCKS; i++) {
            free(block[i]);
            block[i] = nullptr;
        }
    }
    void put(uint32_t pos, const uint8_t* data, size_t len) {
        while (len > 0) {
            uint32_t off = pos % BLOCK;
            size_t n = min((uint32_t)len, BLOCK - off);
            memcpy(block[pos / BLOCK] + off, data, n);
            pos += n;
            data += n;
            len -= n;
        }
    }
    ~PassBuffer() { release(); }
};

// Get the photo from the server and show it. The panel draws in two passes,
// each needing the whole picture: the second pass is kept in RAM while the
// first is streamed; without the memory for it the photo is fetched twice.
static bool showImage(int32_t id) {
    ServerRequest req;
    if (!openPhoto(id, req)) return false;
    if (!epd.begin(cfg.fallbackTemp)) {
        Serial.println("Panel does not respond");
        req.http.end();
        return false;
    }
    PassBuffer second;
#ifdef ESP8266
    const bool keep = false;  // 100 KB: never there; fetch the photo twice
#else
    const bool keep = second.allocate();
    if (!keep) Serial.println("No memory for the second pass: the photo is fetched twice");
#endif
    epd.startPass(0);
#ifndef ESP8266
    uint32_t kept = 0;
#endif
    bool ok = readPhoto(id, req, [&](const uint8_t* data, size_t len) {
        epd.sendPixels(0, data, len);
#ifndef ESP8266
        if (keep) {
            static uint8_t out[STREAM_BUF / 2];
            epd.convert(1, data, len, out);
            second.put(kept, out, len / 2);
            kept += len / 2;
        }
#endif
    });
    if (!ok) {
        // Nothing refreshed yet: the old picture stays.
        epd.sleep();
        return false;
    }
    Serial.printf("Photo %ld: pass 1\n", (long)id);
    if (!epd.endPass()) {
        epd.sleep();
        return false;
    }
    epd.startPass(1);
    if (keep) {
        for (int i = 0; i < PassBuffer::BLOCKS; i++) epd.sendPanelBytes(second.block[i], PassBuffer::BLOCK);
    } else {
        ServerRequest again;
        ok = openPhoto(id, again) &&
             readPhoto(id, again, [&](const uint8_t* data, size_t len) { epd.sendPixels(1, data, len); });
        if (!ok) {
            epd.sleep();
            return false;
        }
    }
    Serial.printf("Photo %ld: pass 2\n", (long)id);
    ok = epd.endPass();
    epd.sleep();
    if (ok) lastRefreshAt = rtcSeconds();
    return ok;
}

// ---- the wake-up in one request (server 47 and newer) ------------------------
//
// /api/frame/wake: the frame says what it is and what it shows; the answer is
// a line of JSON and, if there is something to draw, the picture right after
// it as the panel takes it (pass 1, then pass 2, 2 bits per pixel, converted
// by the server with this driver's own maps). One TLS handshake instead of
// four or five, the picture downloaded once, nothing kept in RAM.

static String frameParams();  // (below, with the heartbeat)

// Read exactly n bytes from the stream, in pieces, into sink.
template <typename Sink>
static bool readExactly(WiFiClient* stream, uint32_t n, Sink sink) {
    static uint8_t buf[STREAM_BUF];
    uint32_t got = 0, lastData = millis();
    while (got < n) {
        size_t avail = stream->available();
        if (avail == 0) {
            if (!stream->connected() || millis() - lastData > 20000) break;
            delay(2);
            continue;
        }
        size_t want = n - got < sizeof(buf) ? n - got : sizeof(buf);
        if (avail < want) want = avail;
        int r = stream->read(buf, want);
        if (r <= 0) continue;
        sink(buf, (size_t)r);
        got += r;
        lastData = millis();
        yield();  // the ESP8266's watchdog
    }
    if (got != n) Serial.printf("Stream: %lu of %lu bytes\n", (unsigned long)got, (unsigned long)n);
    return got == n;
}

static FrameState wakeServer(ServerRequest& req, bool refresh, uint32_t maxSleep) {
    FrameState st;
    st.viaWake = true;
    IPAddress ip;
    String host = serverHost();
    if (!WiFi.hostByName(host.c_str(), ip)) {
        Serial.printf("DNS: can't find %s\n", host.c_str());
        st.failure.code = ERR_DNS;
        return st;
    }
    String path = "/api/frame/wake?" + frameParams();
    path += "&showing=" + String(lastImageId) + "&rotate=" + String(cfg.rotation);
    path += "&maps=" + urlEncode(epd.passMaps(sizeof(panelCodes)));
    path += "&refresh=" + String(refresh ? "true" : "false") + "&max_sleep=" + String(maxSleep);
    if (!req.begin(framePath(path))) {
        st.failure.code = ERR_CONNECT;
        return st;
    }
    int code = req.http.GET();
    if (code == 404) {  // a server from before 47
        req.http.end();
        st.oldServer = true;
        Serial.println("Wake: not on this server, asking the old way");
        return st;
    }
    if (code != 200) {
        Serial.printf("Wake: HTTP %d\n", code);
        req.http.end();
        st.failure = httpFailure(code);
        return st;
    }
    // The JSON line.
    WiFiClient* stream = req.http.getStreamPtr();
    String line;
    uint32_t start = millis();
    while (line.length() < 2048) {
        int c = stream->available() ? stream->read() : -1;
        if (c < 0) {
            if (!stream->connected() || millis() - start > 20000) break;
            delay(2);
            continue;
        }
        if (c == '\n') break;
        line += (char)c;
    }
    JsonDocument doc;
    DeserializationError err = deserializeJson(doc, line);
    if (err) {
        Serial.printf("Wake: %s\n", err.c_str());
        req.http.end();
        st.failure.code = line.length() ? ERR_BAD_REPLY : ERR_NO_REPLY;
        return st;
    }
    st.mode = (const char*)(doc["mode"] | "slideshow");
    st.interval = doc["interval_seconds"] | 600;
    st.sleep = doc["sleep_seconds"] | st.interval;
    if (!doc["firmware"].isNull()) {
        st.fwCode = doc["firmware"]["version_code"] | 0;
        st.fwName = (const char*)(doc["firmware"]["version_name"] | "");
        st.fwUrl = (const char*)(doc["firmware"]["url"] | "");
        st.fwMd5 = (const char*)(doc["firmware"]["md5"] | "");
        st.fwSize = doc["firmware"]["size"] | 0;
    }
    if (!doc["picture"].isNull()) {
        st.pictureId = doc["picture"]["id"] | -1;
        st.pictureBytes = doc["picture"]["bytes"] | 0;
    }
    if (st.pictureId < 0) req.http.end();
    Serial.printf("Wake: %s, sleep %lu s, picture %ld\n", st.mode.c_str(), (unsigned long)st.sleep,
                  (long)st.pictureId);
    return st;
}

// Everything is downloaded: radio off for the rest of the wake-up (the last
// refresh takes 10-20 s).
static void radioOff() {
    WiFi.disconnect(true);
    WiFi.mode(WIFI_OFF);
#ifdef ESP8266
    WiFi.forceSleepBegin();
    delay(1);
#endif
}

// While the panel refreshes, the CPU has nothing to do. The ESP32 sleeps
// (light sleep, about 1 mA instead of 40) until BUSY goes high, or the
// timeout. The ESP8266 just waits with its radio off.
static void restWhileBusy(uint32_t timeoutMs) {
#ifndef ESP8266
    const gpio_num_t busy = (gpio_num_t)epd.busyPin();
    if (digitalRead(epd.busyPin()) == HIGH) return;
    Serial.flush();
    gpio_wakeup_enable(busy, GPIO_INTR_HIGH_LEVEL);
    esp_sleep_enable_gpio_wakeup();
    esp_sleep_enable_timer_wakeup((uint64_t)timeoutMs * 1000ULL);
    esp_light_sleep_start();
    gpio_wakeup_disable(busy);
    esp_sleep_disable_wakeup_source(ESP_SLEEP_WAKEUP_ALL);
#else
    (void)timeoutMs;
#endif
}

// Draw the picture that follows the JSON line; ends the request.
static bool drawPasses(ServerRequest& req, int32_t id, uint32_t bytes) {
    if (bytes != 2 * EpdSpectra6::PASS_BYTES) {
        Serial.printf("Picture %ld: %lu bytes, expected %lu\n", (long)id, (unsigned long)bytes,
                      (unsigned long)(2 * EpdSpectra6::PASS_BYTES));
        req.http.end();
        return false;
    }
    if (!epd.begin(cfg.fallbackTemp)) {
        Serial.println("Panel does not respond");
        req.http.end();
        return false;
    }
    WiFiClient* stream = req.http.getStreamPtr();
    for (uint8_t pass = 0; pass < 2; pass++) {
        epd.startPass(pass);
        bool ok = readExactly(stream, EpdSpectra6::PASS_BYTES,
                              [](const uint8_t* data, size_t len) { epd.sendPanelBytes(data, len); });
        if (!ok) {
            // Pass 1 not yet shown: the old picture stays; pass 2 cut short:
            // what pass 1 drew stays until the next try.
            req.http.end();
            epd.sleep();
            return false;
        }
        if (pass == 0) {
            // The rest of the picture waits in the connection meanwhile.
            Serial.printf("Picture %ld: pass 1\n", (long)id);
            if (!epd.endPass()) {
                req.http.end();
                epd.sleep();
                return false;
            }
        }
    }
    req.http.end();
    radioOff();
    Serial.printf("Picture %ld: pass 2\n", (long)id);
    epd.startRefresh();
    restWhileBusy(60000);
    bool ok = epd.waitReady(60000);
    epd.sleep();
    if (ok) lastRefreshAt = rtcSeconds();
    return ok;
}

static void reportShown(int32_t id) {
    ServerRequest req;
    if (!req.begin(framePath("/api/frame/shown"))) return;
    req.http.addHeader("Content-Type", "application/json");
    int code = req.http.POST("{\"image_id\":" + String(id) + "}");
    Serial.printf("Shown %ld: HTTP %d\n", (long)id, code);
    req.http.end();
}

// Tell the server what this frame is, and when it will check in again (so
// the web app shows "Waiting for check-in at ..." instead of "offline").
// What this frame is (heartbeat values), as query parameters.
// Why this start happened, for the server ("poweron": new batteries or USB
// plugged in; "brownout": the supply dropped too low).
static const char* resetReason() {
#ifdef ESP8266
    switch (ESP.getResetInfoPtr()->reason) {
        case REASON_DEFAULT_RST: return "poweron";
        case REASON_DEEP_SLEEP_AWAKE: return "deepsleep";
        case REASON_EXT_SYS_RST: return "reset";
        case REASON_SOFT_RESTART: return "software";
        default: return "other";
    }
#else
    switch (esp_reset_reason()) {
        case ESP_RST_POWERON: return "poweron";
        case ESP_RST_BROWNOUT: return "brownout";
        case ESP_RST_DEEPSLEEP: return "deepsleep";
        case ESP_RST_EXT: return "reset";
        case ESP_RST_SW: return "software";
        case ESP_RST_USB: return "usb";
        default: return "other";
    }
#endif
}

// Brown-out resets so far (kept in NVS; -1: not counted, the ESP8266).
static int32_t brownoutCount = -1;

#ifndef ESP8266
static void countBrownout(bool happened) {
    Preferences p;
    if (!p.begin("mlstats", false)) return;
    uint32_t n = p.getUInt("bo", 0);
    if (happened) p.putUInt("bo", ++n);
    p.end();
    brownoutCount = (int32_t)n;
}
#endif

static String frameParams() {
    String path = "platform=" FW_PLATFORM "&display_type=eink";
    path += "&display_colors=" + urlEncode(cfg.panelColors);
    path += "&screen_width=" + String(screenWidth()) + "&screen_height=" + String(screenHeight());
    path += "&version_code=" + String(FIRMWARE_VERSION_CODE);
    path += "&version_name=" + urlEncode(FIRMWARE_VERSION_NAME);
    path += "&device_model=" + urlEncode(FW_CHIP " + TWE0368NW58 (Spectra 6, UC8279E)");
#ifdef ESP8266
    path += "&os_version=" + urlEncode(String("ESP8266 core ") + ESP.getCoreVersion() + ", SDK " + ESP.getSdkVersion());
#else
    path += "&os_version=" + urlEncode(String("ESP-IDF ") + ESP.getSdkVersion());
#endif
    path += String("&reset=") + resetReason();
    if (brownoutCount >= 0) path += "&brownouts=" + String(brownoutCount);
    path += "&settings=nvs";  // can run a generic firmware (its settings survive: NVS / LittleFS)
    return path;
}

static void heartbeat(uint32_t sleepSeconds) {
    String path = "/api/frame/heartbeat?" + frameParams();
    path += "&sleep_seconds=" + String(sleepSeconds);
    path += "&asleep=false";
    ServerRequest req;
    if (!req.begin(framePath(path))) return;
    int code = req.http.POST("");
    Serial.printf("Heartbeat: HTTP %d\n", code);
    req.http.end();
}

// ---- firmware over the air ------------------------------------------------
//
// The web app offers a firmware.bin (built with this frame's config.h); the
// frame downloads it into the other OTA slot, checks its MD5 and restarts
// into it. The server sees the new version in the next heartbeat. A
// failure is reported, and the old firmware keeps running.

static void reportFirmware(const char* status, const String& error) {
    Serial.printf("Firmware: %s %s\n", status, error.c_str());
    String path = "/api/frame/heartbeat?fw_status=" + String(status);
    if (error.length()) path += "&fw_error=" + urlEncode(error);
    ServerRequest req;
    if (!req.begin(framePath(path))) return;
    req.http.POST("");
    req.http.end();
}

// Returns only if the update failed.
static void installFirmware(const FrameState& st) {
    Serial.printf("Firmware %s (code %ld) offered, running %s (code %d)\n", st.fwName.c_str(),
                  (long)st.fwCode, FIRMWARE_VERSION_NAME, FIRMWARE_VERSION_CODE);
    reportFirmware("installing", "");
    ServerRequest req;
    if (!req.begin(framePath(st.fwUrl))) {
        reportFirmware("failed", "could not connect");
        return;
    }
    int code = req.http.GET();
    if (code != 200) {
        req.http.end();
        reportFirmware("failed", "download: HTTP " + String(code));
        return;
    }
    int size = req.http.getSize();
    if (size <= 0 || (st.fwSize && (uint32_t)size != st.fwSize)) {
        req.http.end();
        reportFirmware("failed", "unexpected size " + String(size));
        return;
    }
    if (!Update.begin(size)) {
        req.http.end();
        reportFirmware("failed", "no room for it: " + UPDATE_ERROR());
        return;
    }
    if (st.fwMd5.length() == 32) Update.setMD5(st.fwMd5.c_str());
    size_t written = Update.writeStream(*req.http.getStreamPtr());
    req.http.end();
    if (written != (size_t)size) {
#ifndef ESP8266
        Update.abort();  // (the ESP8266 only switches over in end(): nothing to undo)
#endif
        reportFirmware("failed", "download stopped after " + String((unsigned long)written) + " of " +
                                     String(size) + " bytes");
        return;
    }
    if (!Update.end()) {  // also checks the MD5
        reportFirmware("failed", "check failed: " + UPDATE_ERROR());
        return;
    }
    Serial.println("Firmware installed, restarting into it");
    Serial.flush();
    delay(200);
    ESP.restart();
}

// ---- splash ----------------------------------------------------------------

// Printable ASCII only (the font has nothing else).
static String ascii(const String& s) {
    String out;
    for (size_t i = 0; i < s.length(); i++) {
        uint8_t c = (uint8_t)s[i];
        if (c >= 32 && c <= 126) out += (char)c;
        else if (c >= 0xC0 || c < 0x80) out += '?';  // one '?' per non-ASCII character
    }
    return out;
}

static String errorTitle(const Failure& f) {
    switch (f.code) {
        case ERR_SETUP:
            return "Setting up the frame";
        case ERR_WIFI_NOT_FOUND:
        case ERR_WIFI_AUTH:
        case ERR_WIFI_NO_IP:
        case ERR_WIFI_OTHER:
            return "No Wi-Fi connection";
        default:
            return "Can't reach the photo server";
    }
}

static String errorText(const Failure& f) {
    String ssid = "\"" + ascii(cfg.wifiSsid) + "\"";
    String host = ascii(serverHost());
    switch (f.code) {
        case ERR_WIFI_NOT_FOUND:
            return "Wi-Fi network " + ssid + " not found.";
        case ERR_WIFI_AUTH:
            return "Wi-Fi network " + ssid + " refused the password.";
        case ERR_WIFI_NO_IP:
            return "Joined " + ssid + " but got no address (DHCP).";
        case ERR_WIFI_OTHER:
            return "Can't join " + ssid + " (reason " + String(f.detail) + ").";
        case ERR_DNS:
            return "Can't look up " + host + " (DNS failed).";
        case ERR_CONNECT:
            return "Can't connect to " + host + ".";
        case ERR_AUTH:
            return "The server refused the login (HTTP " + String(f.detail) + ").";
        case ERR_NO_REPLY:
            return "The server did not reply (error " + String(f.detail) + ").";
        case ERR_HTTP:
            return "The server answered with an error (HTTP " + String(f.detail) + ").";
        case ERR_BAD_REPLY:
            return "The server's answer was not understood.";
        case ERR_SETUP:
            return "Connect to Wi-Fi \"" + setupNetworkName(frameId) + "\" and open http://192.168.4.1";
        case ERR_TIME:
            return "Can't get the time (NTP), needed to check " + host + "'s certificate.";
        default:
            return "";
    }
}

static void showSplash(const Failure& f) {
    Serial.printf("Showing the splash (error %d)\n", f.code);
    // The error box across the bottom of the screen, as the frame is seen.
    const int sw = screenWidth(), sh = screenHeight();
    const int margin = 12;
    const int boxH = 16 + FontLarge.height + 8 + 2 * FontSmall.height + 6 + 2 * FontSmall.height + 16;
    TextBox box;
    bool haveBox = f.code != ERR_NONE && box.begin(margin, sh - margin - boxH, sw - 2 * margin, boxH);
    if (haveBox) {
        box.addLine(FontLarge, errorTitle(f), TextBox::RED, 1);
        box.addSpace(8);
        box.addLine(FontSmall, errorText(f), TextBox::BLACK, 2);
        box.addSpace(6);
        box.addLine(FontSmall,
                    f.code == ERR_SETUP ? String("Then fill in the Wi-Fi network and the server.")
                                        : "Trying again every " + String(RETRY_SECONDS / 60) + " minutes.",
                    TextBox::BLACK, 1);
        box.addLine(FontSmall, "Frame " + frameId, TextBox::BLACK, 1);
    }
    if (!epd.begin(cfg.fallbackTemp)) {
        Serial.println("Panel does not respond");
        return;
    }
    const bool portrait = cfg.rotation % 180;
    const uint8_t* src = portrait ? splash_portrait_start : splash_landscape_start;
    // The images are stored for 0 and 90 degrees; 180 and 270 are the same
    // read backwards (pixel order reversed: bytes and nibbles).
    const bool reversed = cfg.rotation >= 180;
    const int W = EpdSpectra6::WIDTH, H = EpdSpectra6::HEIGHT;
    static uint8_t buf[STREAM_BUF];
    for (uint8_t pass = 0; pass < 2; pass++) {
        epd.startPass(pass);
        for (uint32_t pos = 0; pos < EpdSpectra6::BYTES; pos += sizeof(buf)) {
            size_t n = min((uint32_t)sizeof(buf), EpdSpectra6::BYTES - pos);
            for (size_t i = 0; i < n; i++) {
                // In flash: pgm_read_byte (the ESP8266 can only read it 32 bits at a time).
                uint8_t b = pgm_read_byte(src + (reversed ? EpdSpectra6::BYTES - 1 - (pos + i) : pos + i));
                if (reversed) b = (b << 4) | (b >> 4);
                if (haveBox) {
                    // Two panel pixels; where they fall inside the box, take the
                    // box's colour. Panel (px, py) is screen (sx, sy) turned back.
                    uint32_t p = (pos + i) * 2;
                    uint8_t out[2] = {(uint8_t)(b >> 4), (uint8_t)(b & 0x0F)};
                    for (int k = 0; k < 2; k++) {
                        int px = (p + k) % W, py = (p + k) / W;
                        int sx, sy;
                        switch (cfg.rotation) {
                            case 90: sx = py; sy = sh - 1 - px; break;
                            case 180: sx = W - 1 - px; sy = H - 1 - py; break;
                            case 270: sx = sw - 1 - py; sy = px; break;
                            default: sx = px; sy = py; break;
                        }
                        uint8_t c = box.pixelAt(sx, sy);
                        if (c != 0xFF) out[k] = c;
                    }
                    b = (out[0] << 4) | out[1];
                }
                buf[i] = b;
            }
            epd.sendPixels(pass, buf, n);
            yield();  // the ESP8266's watchdog
        }
        if (!epd.endPass()) break;
    }
    epd.sleep();
    lastRefreshAt = rtcSeconds();
}

// ---- main ------------------------------------------------------------------

// ---- settings ----------------------------------------------------------------

#if !FW_GENERIC
// The settings this firmware was built with (config.h).
static Settings compiledSettings() {
    Settings s;
    s.wifiSsid = WIFI_SSID;
    s.wifiPassword = WIFI_PASSWORD;
    s.serverUrl = SERVER_URL;
    s.serverUser = SERVER_USER;
    s.serverPassword = SERVER_PASSWORD;
    const char* ca = SERVER_CA_CERT;
    s.caCert = ca ? ca : "";
    s.frameId = FRAME_ID;
    s.rotation = PANEL_ROTATION;
    s.scan = PANEL_SCAN;
    s.fallbackTemp = PANEL_FALLBACK_TEMP;
    s.ntpServer = NTP_SERVER;
    s.panelColors = PANEL_COLORS;
    // Pins not in config.h: the standard wiring for the chip (settings.h).
#ifdef PIN_SCK
    s.pinSck = PIN_SCK;
#endif
#ifdef PIN_MOSI
    s.pinMosi = PIN_MOSI;
#endif
#ifdef PIN_CS
    s.pinCs = PIN_CS;
#endif
#ifdef PIN_DC
    s.pinDc = PIN_DC;
#endif
#ifdef PIN_RST
    s.pinRst = PIN_RST;
#endif
#ifdef PIN_BUSY
    s.pinBusy = PIN_BUSY;
#endif
    return s;
}

// A fingerprint of config.h's settings (FNV-1a), stored with them: a new
// build with a changed config.h writes its settings again; the same build
// after the setup page changed them doesn't.
static String fingerprint(const Settings& s) {
    String all = s.wifiSsid + "\n" + s.wifiPassword + "\n" + s.serverUrl + "\n" + s.serverUser + "\n" +
                 s.serverPassword + "\n" + s.caCert + "\n" + s.frameId + "\n" + String(s.rotation) + "\n" +
                 String(s.scan) + "\n" + String(s.fallbackTemp) + "\n" + s.panelColors + "\n" +
                 String(s.pinSck) + "," + String(s.pinMosi) + "," + String(s.pinCs) + "," + String(s.pinDc) +
                 "," + String(s.pinRst) + "," + String(s.pinBusy);
    if (s.ntpServer.length()) all += "\n" + s.ntpServer;  // (only when set: older fingerprints stay)
    uint32_t h = 2166136261u;
    for (size_t i = 0; i < all.length(); i++) h = (h ^ (uint8_t)all[i]) * 16777619u;
    char hex[16];
    snprintf(hex, sizeof(hex), "cfg-%08lx", (unsigned long)h);
    return hex;
}
#endif

// After a power-on or reset (not a wake from deep sleep) without a
// connection: stay awake this long, trying again every so often, so the USB
// port is there for an upload. Then sleep as usual.
#ifndef STAY_AWAKE_SECONDS
#define STAY_AWAKE_SECONDS 600
#endif
#ifndef STAY_AWAKE_RETRY_SECONDS
#define STAY_AWAKE_RETRY_SECONDS 30
#endif

// The BOOT button held at power-on/reset: open the setup page.
#ifndef BOOT_PIN
#define BOOT_PIN 0  // ESP8266: the FLASH button
#endif

static bool setupButtonHeld() {
    pinMode(BOOT_PIN, INPUT_PULLUP);
    delay(20);
    if (digitalRead(BOOT_PIN) != LOW) return false;
    uint32_t start = millis();
    while (millis() - start < 1000) {
        if (digitalRead(BOOT_PIN) != LOW) return false;
        delay(20);
    }
    return true;
}

// Load the settings (from NVS, or config.h's on the first start of a
// build with a config.h). False: none, so the setup page must open.
static bool loadSettings() {
    bool have = settingsLoad(cfg);
#if !FW_GENERIC
    Settings built = compiledSettings();
    String fp = fingerprint(built);
    if (!have || settingsSource() != fp) {
        Serial.println("Settings: storing the ones from config.h");
        settingsSave(built, fp);
        cfg = built;
        have = cfg.complete();
    }
#endif
    Serial.printf("Settings: %s, Wi-Fi \"%s\", server %s\n", have ? "loaded" : "none",
                  cfg.wifiSsid.c_str(), cfg.serverUrl.c_str());
    return have;
}

// Log what the CA certificate setting holds, so a broken one (cut off, no
// "\n" between the lines, an intermediate) shows up at start-up.
static void logCaCert() {
    if (!cfg.serverUrl.startsWith("https://")) return;
    if (!cfg.caCert.length()) {
        Serial.println("CA certificate: none (server's certificate not checked)");
        return;
    }
    const String& c = cfg.caCert;
    int begins = 0, ends = 0, lines = 0;
    for (int at = 0; (at = c.indexOf("-----BEGIN CERTIFICATE-----", at)) >= 0; at++) begins++;
    for (int at = 0; (at = c.indexOf("-----END CERTIFICATE-----", at)) >= 0; at++) ends++;
    for (size_t k = 0; k < c.length(); k++) lines += c[k] == '\n';
    Serial.printf("CA certificate: %u bytes, %d lines, %d BEGIN / %d END\n", (unsigned)c.length(), lines,
                  begins, ends);
#ifndef ESP8266
    mbedtls_x509_crt crt;
    mbedtls_x509_crt_init(&crt);
    int r = mbedtls_x509_crt_parse(&crt, (const unsigned char*)c.c_str(), c.length() + 1);
    if (r < 0) {
        Serial.printf("CA certificate: unreadable (mbedtls -0x%04x)%s\n", -r,
                      lines < 3 ? " - are there \"\\n\" at the ends of its lines?" : "");
    } else {
        int n = 0;
        for (mbedtls_x509_crt* p = &crt; p && p->raw.len; p = p->next) {
            char name[96];
            mbedtls_x509_dn_gets(name, sizeof(name), &p->subject);
            Serial.printf("CA certificate %d: %s\n", ++n, name);
        }
        if (r > 0) Serial.printf("CA certificate: %d more could not be read\n", r);
    }
    mbedtls_x509_crt_free(&crt);
#endif
}

void setup() {
#ifdef ESP8266
    // A wake-up in the middle of a long sleep: straight back to sleep (the
    // radio is off; nothing else to do).
    const bool fromSleep = ESP.getResetInfoPtr()->reason == REASON_DEEP_SLEEP_AWAKE;
    const bool rtcOk = rtcLoad();
    if (fromSleep && rtcOk && rtc.sleepLeft > 0) hopSleep();
    const bool coldStart = !(fromSleep && rtcOk);
    const bool brownout = false;  // (the ESP8266 doesn't say)
    if (coldStart) rtcReset();
    rtc.sleepLeft = 0;
#else
    const bool coldStart = esp_reset_reason() != ESP_RST_DEEPSLEEP || rtc.magic != RTC_MAGIC;
    const bool brownout = esp_reset_reason() == ESP_RST_BROWNOUT;
    if (coldStart) rtcReset();
#endif
    Serial.begin(SERIAL_BAUD);
    if (brownout) Serial.println("Started after a brown-out (supply too low: batteries?)");
#ifndef ESP8266
    countBrownout(brownout);
    if (brownout) Serial.printf("Brown-outs so far: %ld\n", (long)brownoutCount);
#endif
    delay(50);
    wakeCount++;
    const uint32_t started = millis();
    if (coldStart) {
        lastImageId = -1;
        splashOnScreen = false;
        splashError = ERR_NONE;
        lastRefreshAt = rtcSeconds();
    }
    Serial.printf("\nMemoryLink e-ink frame %s, wake %lu%s\n", FIRMWARE_VERSION_NAME,
                  (unsigned long)wakeCount, coldStart ? " (power-on)" : "");
    Serial.println(FIRMWARE_MARKER);
    bool haveSettings = loadSettings();
#ifdef ESP8266
    // The ESP8266 has GPIO 0-16 (6-11 are its flash), SPI fixed on 14 and 13,
    // and 16 is the wake-up wire to RST. Pins from a config.h written for an
    // ESP32 (18, 23, 17...) don't exist here: use the NodeMCU wiring.
    {
        auto bad = [](int p) { return p < 0 || p > 15 || (p >= 6 && p <= 11); };
        if (cfg.pinSck != 14 || cfg.pinMosi != 13 || bad(cfg.pinCs) || bad(cfg.pinDc) || bad(cfg.pinRst) ||
            bad(cfg.pinBusy)) {
            Serial.printf("Pins SCK %d SDI %d CS %d D/C %d RES %d BUSY %d can't be right on an ESP8266 "
                          "(ESP32 pins in config.h?): using the NodeMCU wiring\n",
                          cfg.pinSck, cfg.pinMosi, cfg.pinCs, cfg.pinDc, cfg.pinRst, cfg.pinBusy);
            Settings nodemcu;
            cfg.pinSck = nodemcu.pinSck;
            cfg.pinMosi = nodemcu.pinMosi;
            cfg.pinCs = nodemcu.pinCs;
            cfg.pinDc = nodemcu.pinDc;
            cfg.pinRst = nodemcu.pinRst;
            cfg.pinBusy = nodemcu.pinBusy;
        }
    }
#endif
#if CONFIG_IDF_TARGET_ESP32C3
    // The standard C3 wiring ties GPIO4 to ground (the panel's GND): keep it
    // an input without pull-up, so it never drives or draws current.
    if (cfg.pinSck != 4 && cfg.pinMosi != 4 && cfg.pinCs != 4 && cfg.pinDc != 4 && cfg.pinRst != 4 &&
        cfg.pinBusy != 4)
        pinMode(4, INPUT);
#endif
    logCaCert();
    Serial.printf("Panel pins: SCK %d, SDI %d, CS %d, D/C %d, RES %d, BUSY %d\n", cfg.pinSck, cfg.pinMosi,
                  cfg.pinCs, cfg.pinDc, cfg.pinRst, cfg.pinBusy);
    epd = EpdSpectra6(cfg.pinSck, cfg.pinMosi, cfg.pinCs, cfg.pinDc, cfg.pinRst, cfg.pinBusy, SPI_HZ,
                      cfg.scan);
    epd.setColours(panelCodes, sizeof(panelCodes));
    frameId = cfg.frameId;
    if (frameId.length() == 0) {
        char id[32];
#ifdef ESP8266
        snprintf(id, sizeof(id), "esp8266-%06lx", (unsigned long)ESP.getChipId());
#else
        uint64_t mac = ESP.getEfuseMac();
        snprintf(id, sizeof(id), FW_PLATFORM "-%012llx", (unsigned long long)mac);
#endif
        frameId = id;
    }

    // No settings (a generic firmware on a new frame), or the BOOT button
    // held at power-on: the setup page. It restarts when it is done, or
    // gives up after a while (then the frame carries on, or sleeps).
    if (!haveSettings || (coldStart && setupButtonHeld())) {
        Failure setupNote;
        setupNote.code = ERR_SETUP;
        showSplash(setupNote);
        splashOnScreen = true;
        splashError = ERR_SETUP;
        runSetupPortal(frameId);
        if (!cfg.complete()) deepSleep(RETRY_SECONDS);
    }

    FrameState st;
    ServerRequest wakeReq;
    uint32_t untilRefresh = 0;
    for (;;) {
        st = FrameState{};
        st.failure = connectWifi();
#ifdef ESP8266
        // A CA certificate set: BearSSL checks the certificate's dates (NTP).
        if (st.failure.code == ERR_NONE && cfg.serverUrl.startsWith("https://") && cfg.caCert.length() &&
            !syncClock())
            st.failure.code = ERR_TIME;
#endif
        // The longest the frame may sleep: until the panel's daily refresh.
        uint32_t sinceNow = sinceRefresh();
        untilRefresh =
            sinceNow < DAILY_REFRESH_SECONDS - 60 ? DAILY_REFRESH_SECONDS - sinceNow : 60;
        if (st.failure.code == ERR_NONE) st = wakeServer(wakeReq, refreshDue(), untilRefresh);
        if (st.oldServer) st = fetchState();  // a server from before 47: the separate calls
        if (st.failure.code != ERR_NONE) {
            // No server: the splash with what went wrong, but only if no photo
            // is on the screen (power-on); otherwise the last photo stays.
            // Redrawn only when the problem changes. Try again later.
            // Also redrawn once a day (datasheet). A photo can't be fetched
            // now, so that waits for the server.
            if (lastImageId < 0 &&
                (!splashOnScreen || splashError != st.failure.code || splashDetail != st.failure.detail ||
                 refreshDue())) {
                showSplash(st.failure);
                splashOnScreen = true;
                splashError = st.failure.code;
                splashDetail = st.failure.detail;
            }
            // Just started (power-on, reset button, a new upload): stay awake
            // for a while and keep trying, so the USB port stays there for the
            // next upload. A wake from deep sleep goes back to sleep.
            // Not after a brown-out (weak batteries: every Wi-Fi attempt
            // would reset it again).
            if (!coldStart || brownout || millis() > STAY_AWAKE_SECONDS * 1000UL) deepSleep(RETRY_SECONDS);
            Serial.printf("No connection: staying awake (USB uploads work), trying again in %d s\n",
                          STAY_AWAKE_RETRY_SECONDS);
            WiFi.disconnect(true);
            WiFi.mode(WIFI_OFF);
            delay(STAY_AWAKE_RETRY_SECONDS * 1000UL);
            continue;
        }
        break;
    }

    // New firmware offered: install it first (restarts into it).
    if (st.fwCode > 0 && st.fwCode != FIRMWARE_VERSION_CODE && st.fwUrl.length()) {
        if (st.pictureId >= 0) wakeReq.http.end();
        installFirmware(st);
        st.pictureId = -1;
    }

    if (st.viaWake && !st.oldServer) {
        // The server picked the photo, recorded it and the next check-in.
        if (st.pictureId >= 0) {
            if (drawPasses(wakeReq, st.pictureId, st.pictureBytes)) {
                lastImageId = st.pictureId;
                splashOnScreen = false;
                splashError = ERR_NONE;
            }
        } else if (refreshDue() && lastImageId < 0 && splashOnScreen) {
            radioOff();
            showSplash(Failure{});  // the server answered: no error box
            splashError = ERR_NONE;
            splashDetail = 0;
        }
        uint32_t spent = (millis() - started) / 1000;
        uint32_t want = max((uint32_t)MIN_SLEEP_SECONDS, st.sleep);
        if (want > untilRefresh) want = untilRefresh;
        deepSleep(want > spent + 10 ? want - spent : 10);
    }

    uint32_t interval = max((uint32_t)MIN_SLEEP_SECONDS, st.interval);
    int32_t id = pickImage(st);
    if (id >= 0 && id != lastImageId) {
        if (showImage(id)) {
            lastImageId = id;
            splashOnScreen = false;
            splashError = ERR_NONE;
            reportShown(id);
        }
    } else if (id >= 0) {
        Serial.printf("Photo %ld is already on the screen\n", (long)id);
    } else {
        Serial.println("No photos to show");
    }
    // Nothing new drawn for almost a day: redraw what is there (datasheet:
    // update at least once a day).
    if (refreshDue()) {
        Serial.printf("Daily refresh (%lu s since the last)\n", (unsigned long)sinceRefresh());
        if (lastImageId >= 0) showImage(lastImageId);
        else if (splashOnScreen) {
            showSplash(Failure{});  // the server answered: no error box
            splashError = ERR_NONE;
            splashDetail = 0;
        }
    }

    uint32_t spent = (millis() - started) / 1000;
    uint32_t sleepFor = interval > spent + 10 ? interval - spent : 10;
    // Wake up in time for the daily refresh.
    if (sleepFor > untilRefresh) sleepFor = untilRefresh;
    heartbeat(sleepFor);
    deepSleep(sleepFor);
}

void loop() {
    // Not reached: setup() ends in deep sleep.
}

#include "settings.h"

Settings cfg;

#ifdef ESP8266
// ---- ESP8266: a JSON file on LittleFS (an update over the air leaves the
// file system alone, like NVS on the ESP32) ----

#include <ArduinoJson.h>
#include <LittleFS.h>

static const char* PATH = "/settings.json";

static bool mounted() {
    static bool ok = LittleFS.begin();  // formats a new (empty) file system
    return ok;
}

static bool readDoc(JsonDocument& doc) {
    if (!mounted() || !LittleFS.exists(PATH)) return false;
    File f = LittleFS.open(PATH, "r");
    if (!f) return false;
    DeserializationError err = deserializeJson(doc, f);
    f.close();
    return !err;
}

bool settingsLoad(Settings& s) {
    JsonDocument doc;
    if (!readDoc(doc) || !doc["ssid"].is<const char*>()) return false;
    s.wifiSsid = (const char*)(doc["ssid"] | "");
    s.wifiPassword = (const char*)(doc["wifipw"] | "");
    s.serverUrl = (const char*)(doc["url"] | "");
    s.serverUser = (const char*)(doc["user"] | "");
    s.serverPassword = (const char*)(doc["pw"] | "");
    s.caCert = (const char*)(doc["ca"] | "");
    s.frameId = (const char*)(doc["frame"] | "");
    s.rotation = doc["rot"] | s.rotation;
    s.scan = doc["scan"] | s.scan;
    s.fallbackTemp = doc["temp"] | s.fallbackTemp;
    s.ntpServer = (const char*)(doc["ntp"] | "");
    s.panelColors = (const char*)(doc["colors"] | s.panelColors.c_str());
    s.pinSck = doc["p_sck"] | s.pinSck;
    s.pinMosi = doc["p_mosi"] | s.pinMosi;
    s.pinCs = doc["p_cs"] | s.pinCs;
    s.pinDc = doc["p_dc"] | s.pinDc;
    s.pinRst = doc["p_rst"] | s.pinRst;
    s.pinBusy = doc["p_busy"] | s.pinBusy;
    return s.complete();
}

void settingsSave(const Settings& s, const String& source) {
    if (!mounted()) return;
    JsonDocument doc;
    doc["ssid"] = s.wifiSsid;
    doc["wifipw"] = s.wifiPassword;
    doc["url"] = s.serverUrl;
    doc["user"] = s.serverUser;
    doc["pw"] = s.serverPassword;
    doc["ca"] = s.caCert;
    doc["frame"] = s.frameId;
    doc["rot"] = s.rotation;
    doc["scan"] = s.scan;
    doc["temp"] = s.fallbackTemp;
    doc["ntp"] = s.ntpServer;
    doc["colors"] = s.panelColors;
    doc["p_sck"] = s.pinSck;
    doc["p_mosi"] = s.pinMosi;
    doc["p_cs"] = s.pinCs;
    doc["p_dc"] = s.pinDc;
    doc["p_rst"] = s.pinRst;
    doc["p_busy"] = s.pinBusy;
    doc["source"] = source;
    // Write a new file, then swap it in: a power cut halfway keeps the old one.
    File f = LittleFS.open("/settings.tmp", "w");
    if (!f) return;
    serializeJson(doc, f);
    f.close();
    LittleFS.remove(PATH);
    LittleFS.rename("/settings.tmp", PATH);
}

String settingsSource() {
    JsonDocument doc;
    if (!readDoc(doc)) return "";
    return (const char*)(doc["source"] | "");
}

void settingsErase() {
    if (mounted()) LittleFS.remove(PATH);
}

#else
// ---- ESP32: NVS (Preferences) ----

#include <Preferences.h>

static const char* NS = "memorylink";

bool settingsLoad(Settings& s) {
    Preferences p;
    if (!p.begin(NS, true)) return false;  // nothing stored yet
    if (!p.isKey("ssid")) {
        p.end();
        return false;
    }
    s.wifiSsid = p.getString("ssid", "");
    s.wifiPassword = p.getString("wifipw", "");
    s.serverUrl = p.getString("url", "");
    s.serverUser = p.getString("user", "");
    s.serverPassword = p.getString("pw", "");
    // A CA certificate can be longer than an NVS string may be: a blob.
    size_t n = p.getBytesLength("ca");
    if (n > 0) {
        char* buf = (char*)malloc(n + 1);
        if (buf) {
            p.getBytes("ca", buf, n);
            buf[n] = 0;
            s.caCert = buf;
            free(buf);
        }
    } else {
        s.caCert = "";
    }
    s.frameId = p.getString("frame", "");
    s.rotation = p.getInt("rot", s.rotation);
    s.scan = p.getInt("scan", s.scan);
    s.fallbackTemp = p.getInt("temp", s.fallbackTemp);
    s.ntpServer = p.getString("ntp", "");
    s.panelColors = p.getString("colors", s.panelColors);
    s.pinSck = p.getInt("p_sck", s.pinSck);
    s.pinMosi = p.getInt("p_mosi", s.pinMosi);
    s.pinCs = p.getInt("p_cs", s.pinCs);
    s.pinDc = p.getInt("p_dc", s.pinDc);
    s.pinRst = p.getInt("p_rst", s.pinRst);
    s.pinBusy = p.getInt("p_busy", s.pinBusy);
    p.end();
    return s.complete();
}

void settingsSave(const Settings& s, const String& source) {
    Preferences p;
    p.begin(NS, false);
    p.putString("ssid", s.wifiSsid);
    p.putString("wifipw", s.wifiPassword);
    p.putString("url", s.serverUrl);
    p.putString("user", s.serverUser);
    p.putString("pw", s.serverPassword);
    if (s.caCert.length() > 0) p.putBytes("ca", s.caCert.c_str(), s.caCert.length());
    else p.remove("ca");
    p.putString("frame", s.frameId);
    p.putInt("rot", s.rotation);
    p.putInt("scan", s.scan);
    p.putInt("temp", s.fallbackTemp);
    p.putString("ntp", s.ntpServer);
    p.putString("colors", s.panelColors);
    p.putInt("p_sck", s.pinSck);
    p.putInt("p_mosi", s.pinMosi);
    p.putInt("p_cs", s.pinCs);
    p.putInt("p_dc", s.pinDc);
    p.putInt("p_rst", s.pinRst);
    p.putInt("p_busy", s.pinBusy);
    p.putString("source", source);
    p.end();
}

String settingsSource() {
    Preferences p;
    if (!p.begin(NS, true)) return "";
    String src = p.getString("source", "");
    p.end();
    return src;
}

void settingsErase() {
    Preferences p;
    p.begin(NS, false);
    p.clear();
    p.end();
}

#endif  // ESP8266

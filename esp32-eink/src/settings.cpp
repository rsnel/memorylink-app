#include "settings.h"

#include <Preferences.h>

Settings cfg;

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

// The frame's settings (Wi-Fi, server, account, panel), kept in NVS: the
// part of the flash that a firmware update over the air leaves alone. So a
// generic firmware (built without a config.h, e.g. by GitHub Actions) keeps
// running with the frame's own settings.
//
// Where they come from:
//   - a firmware built with a config.h writes its settings to NVS when it
//     starts for the first time (and again whenever its config.h differs
//     from the one stored before: a deliberate new build);
//   - otherwise the setup page (setup_portal.cpp) fills them in.
#pragma once

#include <Arduino.h>

struct Settings {
    String wifiSsid, wifiPassword;
    String serverUrl, serverUser, serverPassword;
    String caCert;   // PEM, may hold several certificates; empty: no check
    String frameId;  // empty: esp32-<mac>
    int rotation = 270;
    int scan = 3;
    int fallbackTemp = 20;
    String ntpServer;  // ESP8266: time server for certificate dates ("": the defaults)
    String panelColors = "#190a30,#e8e8e8,#f6dc3a,#a70c05,#1c3fb5,#49544e";
    #if defined(CONFIG_IDF_TARGET_ESP32C3) && CONFIG_IDF_TARGET_ESP32C3
    // ESP32-C3 Super Mini plugged straight onto the DESPI header (3V3 on
    // 3.3V, GPIO4 on GND, bridged to G); RES and BUSY by cable. GPIO4 is
    // never used: it is tied to ground. See README.md.
    int pinSck = 2, pinMosi = 3, pinCs = 1, pinDc = 0, pinRst = 10, pinBusy = 20;
#elif defined(ESP8266)
    // NodeMCU: hardware SPI is GPIO14 (D5) / GPIO13 (D7); see README.md.
    int pinSck = 14, pinMosi = 13, pinCs = 15, pinDc = 4, pinRst = 5, pinBusy = 12;
#else
    int pinSck = 18, pinMosi = 23, pinCs = 5, pinDc = 17, pinRst = 16, pinBusy = 4;
#endif

    // Enough to try to reach the server.
    bool complete() const { return wifiSsid.length() > 0 && serverUrl.length() > 0; }
};

extern Settings cfg;

// Load from NVS; false if nothing (complete) is stored.
bool settingsLoad(Settings& s);
// Store in NVS, with the fingerprint of the config.h they came from ("" if
// they came from the setup page).
void settingsSave(const Settings& s, const String& source);
// The fingerprint stored with the settings.
String settingsSource();
// Forget the stored settings (the next start opens the setup page).
void settingsErase();

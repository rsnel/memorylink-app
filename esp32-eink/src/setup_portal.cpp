#include "setup_portal.h"

#include <DNSServer.h>
#ifdef ESP8266
#include <ESP8266WebServer.h>
#include <ESP8266WiFi.h>
using PortalServer = ESP8266WebServer;
#else
#include <WebServer.h>
#include <WiFi.h>
using PortalServer = WebServer;
#endif

#include "settings.h"

static const uint32_t SETUP_TIMEOUT_MS = 15UL * 60 * 1000;

String setupNetworkName(const String& frameId) {
    // The last four characters of the frame id (esp32-<mac>, esp8266-<chip id>), so two new
    // frames side by side have different networks.
    String tail = frameId.length() > 4 ? frameId.substring(frameId.length() - 4) : frameId;
    return "MemoryLink-" + tail;
}

static String html(const String& s) {
    String out;
    for (size_t i = 0; i < s.length(); i++) {
        char c = s[i];
        if (c == '&') out += "&amp;";
        else if (c == '<') out += "&lt;";
        else if (c == '>') out += "&gt;";
        else if (c == '"') out += "&quot;";
        else out += c;
    }
    return out;
}

static String field(const char* name, const char* label, const String& value, const char* type = "text",
                    const char* hint = "") {
    String out = "<label>" + String(label) + "<input name=\"" + name + "\" type=\"" + type + "\" value=\"" +
                 html(value) + "\"></label>";
    if (*hint) out += "<small>" + String(hint) + "</small>";
    return out;
}

static String select(const char* name, const char* label, int value, const int* values, const char* const* names,
                     int n) {
    String out = "<label>" + String(label) + "<select name=\"" + name + "\">";
    for (int i = 0; i < n; i++) {
        out += "<option value=\"" + String(values[i]) + "\"" + (values[i] == value ? " selected" : "") + ">" +
               names[i] + "</option>";
    }
    return out + "</select></label>";
}

static String page(const String& networks) {
    static const int rotations[] = {270, 90, 0, 180};
    static const char* const rotationNames[] = {"Portrait, FPC at the top (270)", "Portrait, upside down (90)",
                                                "Landscape (0)", "Landscape, upside down (180)"};
    static const int scans[] = {3, 2, 4, 1};
    static const char* const scanNames[] = {"3 (normal)", "2 (mirrored left-right)", "4 (mirrored top-bottom)",
                                            "1 (both)"};
    String p;
    p.reserve(6000);
    p += "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" "
         "content=\"width=device-width,initial-scale=1\"><title>MemoryLink frame setup</title><style>"
         "body{font-family:sans-serif;max-width:520px;margin:0 auto;padding:16px;background:#14161a;color:#e8e8e8}"
         "h1{font-size:20px}h2{font-size:16px;margin-top:22px}label{display:block;margin:10px 0 2px}"
         "input,select,textarea{display:block;width:100%;box-sizing:border-box;padding:8px;margin-top:4px;"
         "background:#20232a;color:#e8e8e8;border:1px solid #3a3f4a;border-radius:6px;font-size:15px}"
         "textarea{height:90px;font-family:monospace;font-size:12px}small{color:#9aa3b2}"
         "button{margin-top:18px;padding:10px 18px;font-size:16px;background:#4f8cff;color:#fff;border:0;"
         "border-radius:8px}details{margin-top:18px}</style></head><body>"
         "<h1>MemoryLink frame setup</h1><form method=\"post\" action=\"/save\">";
    p += "<h2>Wi-Fi</h2>";
    p += field("ssid", "Network", cfg.wifiSsid);
    if (networks.length()) p += "<small>Seen here: " + networks + "</small>";
    p += field("wifipw", "Password", "", "password", "Leave empty to keep the current password.");
    p += "<h2>Photo server</h2>";
    p += field("url", "Server address", cfg.serverUrl, "url", "e.g. https://photos.example.com");
    p += field("user", "Account (user name)", cfg.serverUser);
    p += field("pw", "Account password", "", "password", "Leave empty to keep the current password.");
    p += field("frame", "Frame id", cfg.frameId, "text", "Leave empty for esp32-&lt;its MAC address&gt;.");
    p += "<label>CA certificate (PEM)<textarea name=\"ca\">" + html(cfg.caCert) +
         "</textarea></label><small>For https: the server's root certificate(s), e.g. ISRG Root X1 and X2 for "
         "Let's Encrypt. Empty: the connection is encrypted but the certificate isn't checked.</small>";
    p += "<h2>Panel</h2>";
    p += select("rot", "Mounting", cfg.rotation, rotations, rotationNames, 4);
    p += select("scan", "Scan direction", cfg.scan, scans, scanNames, 4);
    p += "<details><summary>More</summary>";
    p += field("colors", "Panel colours", cfg.panelColors, "text", "Six #rrggbb values: black, white, yellow, "
               "red, blue, green as the panel shows them.");
    p += field("temp", "Temperature if the sensor doesn't answer (&deg;C)", String(cfg.fallbackTemp), "number");
    p += field("ntp", "Time server (NTP)", cfg.ntpServer, "text", "ESP8266 with a CA certificate: for the certificate's "
               "dates. Empty: pool.ntp.org, time.google.com, then your router.");
    p += field("p_sck", "Pin SCK", String(cfg.pinSck), "number");
    p += field("p_mosi", "Pin SDI (MOSI)", String(cfg.pinMosi), "number");
    p += field("p_cs", "Pin CS", String(cfg.pinCs), "number");
    p += field("p_dc", "Pin D/C", String(cfg.pinDc), "number");
    p += field("p_rst", "Pin RES", String(cfg.pinRst), "number");
    p += field("p_busy", "Pin BUSY", String(cfg.pinBusy), "number");
    p += "</details><button type=\"submit\">Save and restart</button></form></body></html>";
    return p;
}

void runSetupPortal(const String& frameId) {
    String name = setupNetworkName(frameId);
    Serial.printf("Setup: Wi-Fi \"%s\", http://192.168.4.1\n", name.c_str());

    // Networks around, as a hint for the form.
    WiFi.mode(WIFI_AP_STA);
    String networks;
    int n = WiFi.scanNetworks();
    for (int i = 0; i < n && i < 12; i++) {
        String ssid = WiFi.SSID(i);
        if (ssid.length() == 0 || networks.indexOf(html(ssid) + ",") >= 0) continue;
        networks += html(ssid) + ", ";
    }
    if (networks.endsWith(", ")) networks.remove(networks.length() - 2);
    WiFi.scanDelete();

    WiFi.softAP(name.c_str());
    delay(200);
    IPAddress ip = WiFi.softAPIP();
    DNSServer dns;
    dns.start(53, "*", ip);  // every name leads here (captive portal)
    PortalServer server(80);
    bool saved = false;

    server.on("/", HTTP_GET, [&]() { server.send(200, "text/html", page(networks)); });
    server.on("/save", HTTP_POST, [&]() {
        Settings s = cfg;
        s.wifiSsid = server.arg("ssid");
        s.wifiSsid.trim();
        if (server.arg("wifipw").length()) s.wifiPassword = server.arg("wifipw");
        s.serverUrl = server.arg("url");
        s.serverUrl.trim();
        while (s.serverUrl.endsWith("/")) s.serverUrl.remove(s.serverUrl.length() - 1);
        s.serverUser = server.arg("user");
        s.serverUser.trim();
        if (server.arg("pw").length()) s.serverPassword = server.arg("pw");
        s.frameId = server.arg("frame");
        s.frameId.trim();
        s.caCert = server.arg("ca");
        s.caCert.trim();
        if (s.caCert.length()) s.caCert += "\n";
        s.rotation = server.arg("rot").toInt();
        s.scan = server.arg("scan").toInt();
        if (server.arg("colors").length()) s.panelColors = server.arg("colors");
        if (server.arg("temp").length()) s.fallbackTemp = server.arg("temp").toInt();
        s.ntpServer = server.arg("ntp");
        s.ntpServer.trim();
        const char* pins[] = {"p_sck", "p_mosi", "p_cs", "p_dc", "p_rst", "p_busy"};
        int* targets[] = {&s.pinSck, &s.pinMosi, &s.pinCs, &s.pinDc, &s.pinRst, &s.pinBusy};
        for (int i = 0; i < 6; i++) {
            if (server.arg(pins[i]).length()) *targets[i] = server.arg(pins[i]).toInt();
        }
        if (!s.complete() || !(s.serverUrl.startsWith("http://") || s.serverUrl.startsWith("https://"))) {
            server.send(400, "text/html",
                        "<p>Fill in at least the Wi-Fi network and the server address (http:// or "
                        "https://).</p><p><a href=\"/\">Back</a></p>");
            return;
        }
        settingsSave(s, "");  // from the setup page: a config.h build won't overwrite it
        cfg = s;
        saved = true;
        server.send(200, "text/html",
                    "<!DOCTYPE html><meta name=\"viewport\" content=\"width=device-width\"><body style=\""
                    "font-family:sans-serif;background:#14161a;color:#e8e8e8;padding:16px\"><h1>Saved</h1>"
                    "<p>The frame restarts and connects to " +
                        html(s.wifiSsid) + ". This network disappears.</p></body>");
    });
    // Phones probe these to detect a captive portal: send them to the form.
    server.onNotFound([&]() {
        server.sendHeader("Location", "http://" + ip.toString() + "/", true);
        server.send(302, "text/plain", "");
    });
    server.begin();

    uint32_t start = millis();
    while (!saved && millis() - start < SETUP_TIMEOUT_MS) {
        dns.processNextRequest();
        server.handleClient();
        delay(2);
    }
    if (saved) {
        uint32_t t = millis();
        while (millis() - t < 1500) {  // let the "Saved" page go out
            server.handleClient();
            delay(2);
        }
        Serial.println("Setup: saved, restarting");
        Serial.flush();
        ESP.restart();
    }
    Serial.println("Setup: timed out");
    server.stop();
    dns.stop();
    WiFi.softAPdisconnect(true);
    WiFi.mode(WIFI_OFF);
}

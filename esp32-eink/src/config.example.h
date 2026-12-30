// MemoryLink e-ink frame: settings.
//
// Copy this file to config.h (next to it) and fill in your own values;
// config.h is not committed to git.
//
// The frame keeps its settings in its flash (NVS), which a firmware update
// over the air leaves alone. A build with config.h stores these values
// there at its first start (and again whenever config.h changes). A build
// without config.h is "generic" (the one GitHub builds): it uses only the
// stored settings, and a frame without any opens its setup page (Wi-Fi
// "MemoryLink-xxxx", http://192.168.4.1). Holding BOOT at power-on opens the
// setup page too. Only the panel colour codes below are always taken from
// this file.

#pragma once

// Which config layout this is (firmware checks it).
#define CONFIG_VERSION 5

// ---- network ---------------------------------------------------------------

#define WIFI_SSID "your-wifi"
#define WIFI_PASSWORD "your-wifi-password"

// The MemoryLink server, without a trailing slash.
#define SERVER_URL "https://memorylink.example.com"

// HTTP Basic auth (Apache): a frame account, or "" for none.
#define SERVER_USER ""
#define SERVER_PASSWORD ""

// For https: the root CA certificate(s) (PEM; several may follow each
// other), or nullptr to skip checking the certificate (the connection is
// still encrypted). Use a self-signed root, not an intermediate from the
// chain the server sends: for Let's Encrypt, ISRG Root X1 and ISRG Root X2
// (on Debian: /etc/ssl/certs/ISRG_Root_X1.pem and ISRG_Root_X2.pem). One
// string, line by line:
/*
    #define SERVER_CA_CERT \
        "-----BEGIN CERTIFICATE-----\n" \
        "MIIFazCCA1OgAwIBAgIRAIIQz7DSQONZRGPgu2OCiwAwDQYJKoZIhvcNAQELBQAw\n" \
        ...
        "-----END CERTIFICATE-----\n"
*/
#define SERVER_CA_CERT nullptr

// This frame's id on the server. "" = "esp32-" + the chip's MAC address.
#define FRAME_ID ""

// ---- panel -----------------------------------------------------------------

// How the photos are turned for the panel (clockwise): the panel scans
// landscape (792 x 528), so 90 or 270 = portrait, 0 or 180 = landscape.
// Portrait with the FPC tail at the top is 270 (scan 3). Upside down? Add
// (or take off) 180.
#define PANEL_ROTATION 270

// Scan direction, Topwin's "scan 1" to "scan 4" (gate and source
// direction). If the picture comes out mirrored, try another one:
//   4: 3 mirrored top-bottom (gate direction, UD)
//   2: 3 mirrored left-right (source direction, SHL)
//   1: both
#define PANEL_SCAN 3

// The panel picks its waveform by its own temperature sensor; if that
// doesn't answer, it assumes this (degrees C).
#define PANEL_FALLBACK_TEMP 20

// ESP8266 with a CA certificate: the time server for the certificate's dates
// (by name or address), e.g. your router. Empty: pool.ntp.org,
// time.google.com, then the router.
#define NTP_SERVER ""

// The panel's six colours as they really look, in the order of the panel's
// colour codes below. The server dithers to these. Measured with a flatbed
// scanner (Rik's panel, 2026-12-09; the previous values came from a phone
// photo), white-balanced on the panel's own white and scaled so it shows as
// a light grey (232), the way the eye takes it for paper white. To measure
// again: show a six-patch test image in these colours (PNG with an alpha
// channel), scan or photograph it, put the values here and in
// tools/make_splash.py, and run that script again.
#define PANEL_COLORS "#190a30,#e8e8e8,#f6dc3a,#a70c05,#1c3fb5,#49544e"
// The controller's code for each of those colours (black, white, yellow,
// red, blue, green for E Ink Spectra 6).
#define PANEL_CODES {0x0, 0x1, 0x2, 0x3, 0x5, 0x6}

// ---- wiring -------------------------------------------------------------------
// The pins depend on the chip the build is for: the toolchain defines
// CONFIG_IDF_TARGET_ESP32C3 (pio run -e esp32c3) or ESP8266 (pio run -e
// nodemcuv2), so the #if below picks the right block. Pins left out (or the whole block) get the standard
// wiring for the chip, as below (README.md).

#if defined(CONFIG_IDF_TARGET_ESP32C3) && CONFIG_IDF_TARGET_ESP32C3
// ---- wiring (DESPI-C02 to an ESP32-C3 Super Mini) ---------------------------
// The Super Mini's 5V/G/3.3/4/3/2/1/0 row slides onto the DESPI header, 3.3
// on 3.3V, 5V and G past its end. GPIO4 sits on the DESPI's GND and is
// bridged to G with a wire, so it must never be an output: don't use 4.
// RES and BUSY go by cable. Not 8, 9 (start-up pins; 9 is BOOT) and not
// BUSY on 21 (the ROM sends its start-up text out on it).

#define PIN_MOSI 3   // DESPI-C02 SDI  (direct)
#define PIN_SCK 2    // DESPI-C02 SCK  (direct; start-up pin: 10k to 3V3 helps)
#define PIN_CS 1     // DESPI-C02 CS   (direct)
#define PIN_DC 0     // DESPI-C02 D/C  (direct)
#define PIN_RST 10   // DESPI-C02 RES  (cable)
#define PIN_BUSY 20  // DESPI-C02 BUSY (cable)
#elif defined(ESP8266)
// ---- wiring (DESPI-C02 to an ESP8266 NodeMCU, hardware SPI) -----------------
// SCK and SDI must be GPIO14 and GPIO13 (the ESP8266's SPI). Also connect
// D0 (GPIO16) to RST, or the frame can't wake up from deep sleep.

#define PIN_SCK 14   // D5 - DESPI-C02 SCK
#define PIN_MOSI 13  // D7 - DESPI-C02 SDI
#define PIN_CS 15    // D8 - DESPI-C02 CS (pulled low at boot: fine for CS)
#define PIN_DC 4     // D2 - DESPI-C02 D/C
#define PIN_RST 5    // D1 - DESPI-C02 RES
#define PIN_BUSY 12  // D6 - DESPI-C02 BUSY
#else
// ---- wiring (DESPI-C02 to ESP32 DevKit, VSPI) --------------------------------

#define PIN_SCK 18   // DESPI-C02 SCK
#define PIN_MOSI 23  // DESPI-C02 SDI
#define PIN_CS 5     // DESPI-C02 CS
#define PIN_DC 17    // DESPI-C02 D/C
#define PIN_RST 16   // DESPI-C02 RES
#define PIN_BUSY 4   // DESPI-C02 BUSY
#endif

#define SPI_HZ 4000000

// ---- timing ----------------------------------------------------------------

// Sleep this long before trying again when Wi-Fi or the server can't be
// reached (seconds).
#define RETRY_SECONDS 300

// The server's slideshow interval is used normally (at least this long).
#define MIN_SLEEP_SECONDS 60

// Give up on Wi-Fi after this long (ms).
#define WIFI_TIMEOUT_MS 20000

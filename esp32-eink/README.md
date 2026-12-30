# MemoryLink e-ink frame (ESP32 or ESP8266)

A MemoryLink frame on an ESP32 (or an ESP8266 NodeMCU, see
[below](#esp8266-nodemcu-060-and-newer)) with a **TWE0368NW58-CNG-A0** panel
(Topwin, 3.68", E Ink Spectra 6, 528 × 792 pixels, active area
51.84 × 77.76 mm, UltraChip **UC8279E** controller; resellers also sell it
as TWE0368NW34-CNG-A0) connected through a **DESPI-C02** adapter. Topwin's
datasheet: TWE0368NW58-CNG-A0 SPEC V0.1 (preliminary, 2026-07-29). It needs
MemoryLink server version 31 or newer.

The server does the heavy work: it scales, turns and dithers every photo to
the panel's six colours. The ESP32 wakes up, fetches the next photo as raw
4-bit pixels, streams it to the panel, and goes back to deep sleep until
the next photo.

The panel driver follows Topwin's reference code (UC8279E), plus the
resolution (0x61), which their code leaves out: 792 sources (without it
only the bottom 528 of the 792 rows were drawn) and 600 gate lines, the
controller's memory in two banks of 300 (with 528 it put the second half of
the picture 36 lines on: a blank strip in the middle). Each pass is padded
with 72 white lines to fill the 600:
the panel draws a picture in **two passes**, each getting the whole picture
at 2 bits per pixel with its own colour map, and a waveform picked by the
panel's temperature sensor. The frame keeps the second pass in RAM (100 KB,
in four blocks) while it streams the first; if that memory isn't free (and
always on an ESP8266), it downloads the photo a second time.

## Wiring

| DESPI-C02 | ESP32 DevKit | |
|-----------|--------------|---|
| BUSY      | GPIO 4       | |
| RES       | GPIO 16      | |
| D/C       | GPIO 17      | |
| CS        | GPIO 5       | |
| SCK       | GPIO 18      | VSPI clock |
| SDI       | GPIO 23      | VSPI MOSI |
| GND       | GND          | |
| 3.3V      | 3V3          | |

The pins can be changed in `src/config.h`.

From the datasheet:
- The panel's 24-pin FPC has the usual pin-out (GDR, RESE, VDHR, TSCL/TSDA,
  BS, BUSYN, RSTN, D/C, CSB, SCL, SDA, VDDIO, VDD, VSS, VDDD, VPP, VSH, VGH,
  VSL, VGL, VCOM), the one the DESPI-C02 is made for.
- The panel makes its high voltages with an external booster: a MOSFET driven
  from GDR, with a current-sense resistor on RESE. That's the circuit on the
  DESPI-C02.
- **RESE switch:** Topwin's reference circuit uses 1.1 Ω; the DESPI-C02
  offers 0.47 Ω and 2.2 Ω. Use **0.47**. RESE sets the booster's current
  limit, and a lower resistor means a higher limit, which is safe. With 2.2 Ω
  the booster may not reach its voltages: faint colours or a failed refresh.
  0.47 is also the usual setting for UltraChip controllers.
- BS low selects 4-wire SPI (the DESPI-C02 ties it low). BUSY is low while
  the panel is busy, as the driver expects.
- Supply 2.8-3.6 V (3.0 V typical), 20 mA typical while refreshing; deep
  sleep 1 µA.

### ESP32-C3 (e.g. "C3 Super Mini", 0.7.0 and newer)

A small ESP32-C3 board works too (PlatformIO environment `esp32c3`; server
48 or newer knows the chip). It wakes from deep sleep by itself (no wire),
sleeps a whole day in one go, and logs over its built-in USB (no USB chip).
The standard wiring plugs the Super Mini straight onto the DESPI's header:
its row 5V, G, 3.3, 4, 3, 2, 1, 0 goes on the header with the USB end toward
the DESPI's 3.3V pin, shifted so 5V and G hang past the end of the header
(G stays free, e.g. for the battery). GPIO4 lands on the DESPI's GND and is
bridged to G with an insulated wire (the 3.3 hole is in between, don't let
it touch). RES and BUSY run past the board's antenna end: cut those two
header pins short and connect them with a two-wire cable. Don't cut off the
piece of board below GPIO0: that is the Wi-Fi antenna.

| DESPI-C02 | C3 Super Mini |                      |
|-----------|---------------|----------------------|
| 3.3V      | 3V3           | direct               |
| GND       | GPIO4         | direct, GPIO4 wired to G |
| SDI       | GPIO3         | direct               |
| SCK       | GPIO2         | direct               |
| CS        | GPIO1         | direct               |
| D/C       | GPIO0         | direct               |
| RES       | GPIO10        | cable                |
| BUSY      | GPIO20        | cable                |

The firmware never uses GPIO4 (it is tied to ground, so driving it would be
a short). GPIO2 must be high when the C3 powers on; the panel doesn't pull
it either way, but a 10 kΩ resistor from GPIO2 to 3V3 makes sure. Avoid 8
and 9 for other pins (they decide how the C3 starts; 9 is the BOOT button,
which opens the setup page when held at power-on), and don't put BUSY on 21
(the ROM sends its start-up text out on it). If you wire it differently,
set the pins in `config.h` or on the setup page.

To bring an existing `config.h` up to date with `config.example.h` (its
layout and the standard wiring), keeping your own values (Wi-Fi, server,
passwords, certificate, frame id, panel and timing settings, and any extra
defines of yours): `python3 tools/merge_config.py` (`--dry-run` first to see
the changes). The old file is kept as `config.h.bak-<random>`.

After a power-on or reset (0.7.1 and newer), a frame that can't reach its
server stays awake for 10 minutes, trying again every 30 s, instead of
going to sleep: the USB port stays there for an upload
(`STAY_AWAKE_SECONDS`, `STAY_AWAKE_RETRY_SECONDS` in `config.h` to change
that). A wake-up from deep sleep still goes back to sleep.

Build and upload: `pio run -e esp32c3 -t upload` (with a new board: hold
BOOT while plugging it in if the upload doesn't connect). On batteries:
most Super Minis have a red power LED that is always on (about 1 mA, more
than the rest together while it sleeps); remove it or cut its track.

### ESP8266 (NodeMCU, 0.6.0 and newer)

The same firmware also runs on an ESP8266 **NodeMCU v2** (ESP-12E, 4 MB
flash; the PlatformIO environment `nodemcuv2`). Boards sold as **NodeMCU
v3** (often marked LoLin) are the same for this: the same module, pins and
D-numbers, a CH340 USB chip instead of the CP2102 (Linux and macOS have its
driver; older Windows may need it), and a slightly wider board that covers
both rows of a standard breadboard. Their 3V3 regulator draws a few mA all
the time (see *On batteries* below). Two of the pins marked RSV on a v2
are VU (5 V from USB) and G (ground) on a v3: don't wire anything to VU. The ESP8266's hardware SPI
has fixed pins, and a few of its free pins must be in a given state at
boot, so the wiring is:

| DESPI-C02 | NodeMCU | GPIO | |
|-----------|---------|------|---|
| BUSY      | D6      | 12   | |
| RES       | D1      | 5    | |
| D/C       | D2      | 4    | |
| CS        | D8      | 15   | pulled low at boot by the board: fine for CS |
| SCK       | D5      | 14   | hardware SPI clock (fixed) |
| SDI       | D7      | 13   | hardware SPI data (fixed), also read back for the temperature |
| GND       | G       |      | |
| 3.3V      | 3V      |      | |
| *(wire)*  | D0 → RST | 16  | **needed to wake up from deep sleep** |

The D0-RST wire has to come off while uploading over USB on some boards
(if the upload fails, take it off, upload, put it back). The FLASH button
(GPIO 0) does what BOOT does on an ESP32: held at power-on it opens the
setup page.

What is different from the ESP32 (all inside the firmware; the server and
the web app treat it as an e-ink frame with chip ESP8266):

- **Memory:** about 40 KB is free next to Wi-Fi, so the photo is fetched
  twice (once per pass) instead of keeping the second pass in RAM, and the
  error box on the splash is worked out pixel by pixel instead of from a
  bitmap. HTTPS uses BearSSL; if the server supports small TLS records
  (max fragment length) it needs far less memory, otherwise it still fits.
- **Certificate check:** with a CA certificate set, BearSSL checks the
  certificate's dates, so the frame asks NTP (pool.ntp.org) for the time
  first. No answer: the splash says *Can't get the time (NTP)*.
- **Deep sleep** lasts at most about 3.5 hours on an ESP8266. A longer sleep
  (the daily refresh, a long slideshow interval) is made of hops of 3
  hours: in between it wakes for a moment with the radio off and goes
  straight back to sleep. It counts the time itself, since the ESP8266
  keeps no clock in deep sleep (a few percent off at most).
- **Settings** are a small file on LittleFS (`/settings.json`) instead of
  NVS; an update over the air leaves it alone just the same.
- **Flash layout** `eagle.flash.4m1m.ld`: about 1 MB for the firmware, room
  for a second copy for updates over the air, and 1 MB LittleFS.
- The server only offers ESP8266 builds to ESP8266 frames and ESP32 builds
  to ESP32 frames (the firmware's marker names its chip).

When it starts (also from deep sleep) the ESP8266's boot ROM first prints a
line at 74880 baud; the firmware logs at the same speed on an ESP8266, so
`pio device monitor` (which takes monitor_speed = 74880 from
platformio.ini) shows both. That line says why the chip started (`rst
cause:5` is a wake from deep sleep) and its boot mode. Add `--rts 0 --dtr 0`
so that opening the monitor doesn't reset the board. If the log stops after it, the
firmware didn't start: build with ESP8266 core 3.x (platform 4.x, as
platformio.ini asks; `pio pkg update -g -p espressif8266`), since older
cores hang after deep sleep on modules with an XMC flash chip.

Build and upload: `pio run -e nodemcuv2 -t upload`. With more than one
board plugged in, name the port: `pio run -e nodemcuv2 -t upload
--upload-port /dev/ttyUSB5` (and `pio device monitor -p /dev/ttyUSB5`), or
set `upload_port` / `monitor_port` in `platformio.ini` (see its top; the
stable names are under `/dev/serial/by-id/`).

### On batteries

The frame can run on batteries between wake-ups if the board lets it
sleep: the ESP8266 itself needs about 20 µA in deep sleep, the panel 1 µA.
Many NodeMCU boards (the LoLin V3 among them) don't: their AMS1117
regulator alone draws about 5 mA all the time, and it needs about 1 V more
in than it gives, so three AAA cells soon leave it short during Wi-Fi
bursts. For batteries, feed the 3V3 pin from a low-quiescent LDO (HT7333,
MCP1700-3302: a few µA, 0.2 V drop) with 470–1000 µF across 3V3 for the
300–400 mA Wi-Fi peaks, or from a small buck-boost module, and leave VIN
and USB unconnected.

Rough figures (estimates, not measured): a photo change costs about
0.3 mAh with 0.7.0 (one HTTPS request, the picture downloaded once), a
night of hops almost nothing. With 16 photos a day and 30–50 µA in sleep,
that is some 6 mAh a day: three alkaline AAA cells (about 900 mAh usable)
last roughly 3½–4 months; with the AMS1117 still in the circuit, about a
week.

## Build and upload

With [PlatformIO](https://platformio.org/) (the CLI is enough: `pip install platformio`):

```sh
cd esp32-eink
cp src/config.example.h src/config.h    # then fill in Wi-Fi, server, etc.
pio run -t upload                        # build and flash (ESP32 on USB)
pio device monitor                       # watch the log (115200 baud)
```

For an ESP32-S3 board use `pio run -e esp32-s3 -t upload` and check the
pins in `config.h`; for an ESP8266 NodeMCU `pio run -e nodemcuv2 -t upload`
(see above). Every push that changes `esp32-eink/` is also compiled by
GitHub Actions (with the example config) for the ESP32 and the ESP8266,
each as an artifact the server can fetch (generic firmware).

### Updates over the air (0.4.0 and newer)

After one upload over USB with 0.4.0 or newer (it brings a partition table
with two app slots, `min_spiffs.csv`), new firmware can go over Wi-Fi:

1. Get a firmware: either the latest one GitHub built (Settings → *Frame
   firmware* → **Fetch latest from GitHub** in the web app; a *generic*
   build, see below), or `pio run` with your own `config.h`.
2. In the web app, select the frame, Settings → *Frame firmware*; for your
   own build **Upload firmware.bin…** and pick
   `.pio/build/esp32dev/firmware.bin`. Confirm to install it on this frame
   (or tick *All ESP32 frames*).
3. When the frame next wakes up it downloads the firmware into the other
   slot, checks its MD5, restarts into it and reports its new version; the
   web app shows *Installed*. If something goes wrong it reports *failed*
   with the reason and keeps running the old firmware.

The server checks that the file is an ESP32 image with this firmware's
version marker (`MemoryLinkFW:<code>:<name>:esp32-eink:<generic|custom>`). Raise
`FIRMWARE_VERSION_CODE` in `main.cpp` for every release: the frame
installs whatever version is offered when it differs from its own (so an
older one works for going back). Note that a firmware that can't reach the
server (wrong Wi-Fi or server settings) can't be replaced over the air:
then it's the USB cable again.

### Settings in the frame, generic firmware and the setup page (0.5.0 and newer)

The frame keeps its settings (Wi-Fi, server, account, certificate, frame
id, mounting, colours, pins) in its flash (NVS). An update over the air
leaves them alone, so any firmware can replace any other:

- A build **with** `config.h` ("custom") writes its settings to NVS when it
  first starts, and again when you build it with a changed `config.h`. If
  the setup page changed them since, the same build leaves them alone.
- A build **without** `config.h` ("generic", what GitHub Actions builds)
  has no settings of its own and uses the stored ones. On a frame that has
  none, it opens the **setup page**: the splash says to connect to the
  Wi-Fi network `MemoryLink-xxxx` (no password; the last four characters of
  the frame id) and open http://192.168.4.1 (most phones open it by
  themselves). Fill in the Wi-Fi network, server and account, and save:
  the frame restarts and connects. After 15 minutes without saving it
  sleeps and tries again later.
- Holding the **BOOT** button while switching on (or pressing EN/reset)
  for a second opens the setup page too, prefilled with the current
  settings (passwords left empty keep the stored ones), e.g. after a new
  Wi-Fi router.

From 0.5.0 a frame tells the server its settings are in NVS. The server
only offers a generic firmware to such frames: a frame on 0.4.x would lose
its settings with it (0.4.x keeps them in the firmware itself). So: first
one custom 0.5.0 (by USB or over the air), from then on generic builds
from GitHub are fine.

## Settings (`src/config.h`)

For a custom build; a generic one takes them from the setup page (above).

- **Wi-Fi:** `WIFI_SSID`, `WIFI_PASSWORD`.
- **Server:** `SERVER_URL` (no trailing slash), plus `SERVER_USER` and
  `SERVER_PASSWORD` for Basic auth (best a frame account of its own).
- **Certificate:** `SERVER_CA_CERT` is the root certificate for https. With
  `nullptr` the certificate isn't checked; the connection is still encrypted.
- **Frame id:** `FRAME_ID`; empty means `esp32-<MAC address>`.
- **Mounting:** `PANEL_ROTATION`, how photos are turned clockwise for the
  panel (0 / 90 / 180 / 270). The panel scans landscape: 528 lines (its
  columns, seen portrait) of 792 pixels, so 90/270 are portrait (270 with
  the FPC tail at the top) and 0/180 landscape. Upside down? Add or take
  off 180. The frame reports its size as seen, so the server makes portrait
  photos for 90/270.
- **Mirrored?** `PANEL_SCAN` picks Topwin's scan direction 1–4: 4 mirrors
  3 top-bottom, 2 mirrors it left-right, 1 does both.
  The build stops until `config.h` has `CONFIG_VERSION 5`.
- **Temperature:** `PANEL_FALLBACK_TEMP` (°C) is used when the panel's own
  temperature sensor doesn't answer; the serial log shows which it used.
- **Colours:** `PANEL_COLORS` and `PANEL_CODES` are the six colours in the
  controller's code order: black, white, yellow, red, blue, green. The
  colours come from the datasheet's limits (see below) until you measure
  your panel.
- **Timing:** `RETRY_SECONDS` is how long the frame waits before trying again
  when Wi-Fi or the server is unreachable. `MIN_SLEEP_SECONDS` is the
  shortest sleep between photos.

## What it does

Each time the frame wakes up, it (0.7.0 and newer, with server 47 or newer):
1. connects to Wi-Fi: quickly, with the access point, channel and address
   it remembered from the last time (no scan, no DHCP; a fresh DHCP every
   6 hours, and a normal connection if the quick one fails);
2. asks the server once, at `/api/frame/wake`: it says what it is (the
   heartbeat's values), which photo it shows, its rotation and its panel's
   colour maps. The server picks the photo (the one chosen in the web app,
   or the next of the slideshow, in order or at random), notes it as shown
   and when the frame will check in again, and answers with a line of JSON
   followed by the picture as the panel takes it (pass 1, then pass 2;
   209,088 bytes). Nothing new (the photo is already on the screen): only
   the JSON line;
3. streams pass 1 straight to the panel and lets it refresh (the rest of
   the picture waits in the connection), then pass 2; switches the radio
   off and (ESP32) light-sleeps while the panel does its last refresh. The
   whole photo takes some 20–40 s;
4. deep sleeps for the slideshow interval. For e-ink frames that's at least
   10 minutes, set in the web app.

With an older server (no `/api/frame/wake`) it does what 0.6 did: fetch
the state, download the photo as raw 4-bit pixels from
`/api/frame/image/<id>?format=raw4&rotate=<rotation>` (on an ESP8266 twice,
once per pass), report it as shown and send a heartbeat.

**Daily refresh:** the datasheet suggests updating the panel at least once
a day. When nothing new was drawn for 23 hours (one photo chosen, a
slideshow of one, or the splash), the frame redraws what is on the screen,
and it never sleeps past 24 hours after the last refresh. A photo is
fetched from the server again for that; while the server is unreachable
only the splash can be redrawn, so a photo then waits for the server.

In the web app the frame shows as "ESP32 · e-ink, 6 colours", and as
"Waiting for check-in at …" while it sleeps (offline if it misses it). Updates, sleep schedule,
restart and the other Android settings aren't offered for it. A photo chosen
in the web app appears at the next wake-up.

**Splash screen:** only when the server can't be reached right after
power-on, or nothing has been shown yet. A normal start goes straight to
the photo. During a later outage the last photo stays on the screen and the
frame tries again every `RETRY_SECONDS`.

On the splash, a box at the bottom says what went wrong, with the frame's
id (handy for setting it up on the server):

| Message | Meaning |
|---------|---------|
| Wi-Fi network "…" not found | the SSID isn't in range (or is misspelt) |
| Wi-Fi network "…" refused the password | wrong password (authentication or handshake failed) |
| Joined "…" but got no address (DHCP) | connected to the network, but no IP address |
| Can't join "…" (reason N) | another Wi-Fi failure; N is the ESP-IDF reason code |
| Can't look up <host> (DNS failed) | the server's name can't be resolved |
| Can't connect to <host> | no TCP or TLS connection (wrong URL/port, firewall, certificate) |
| The server refused the login (HTTP 401/403) | wrong `SERVER_USER`/`SERVER_PASSWORD`, or an account for another frame |
| The server did not reply (error N) | connected, but no complete answer (N is the HTTPClient error) |
| The server answered with an error (HTTP N) | e.g. 404 for a wrong `SERVER_URL` path, 500 for a server problem |
| The server's answer was not understood | not MemoryLink's JSON (e.g. a login page in between) |

The splash is only redrawn when the problem changes, since a refresh takes
15-30 s.

**Check-in:** before sleeping, the frame tells the server how long it will
sleep. The web app then shows "Waiting for check-in at 14:05" instead of
"offline", and offline only when it misses that time.

The splash is the MemoryLink splash with itself in its frame, dithered to
the panel's colours. It's stored in flash as `data/splash_portrait.bin`
and `data/splash_landscape.bin`; preview PNGs are in `data/`. Make them
again with `python3 tools/make_splash.py` (needs Pillow and numpy) after
changing the colours.

## Colours

`PANEL_COLORS` is measured with a flatbed scanner (300 dpi, the panel face
down on the glass) from a test image of six large patches in the palette
colours: `#190a30`, `#e8e8e8`, `#f6dc3a`, `#a70c05`, `#1c3fb5`,
`#49544e`. Each is the median of the middle of its patch, white-balanced
on the panel's own white and scaled so that white shows as a light grey
(232), the way the eye takes it for paper.

As scanned (before balancing) white came out at L\* 64 and yellow at
L\* 60 / b\* 56, close to the datasheet; the dark colours came out darker
than the datasheet allows (black L\* 2, green L\* 21), so the scanner's
tone curve probably crushed the shadows a little (the white paper next to
the panel was clipped at 255 too). If shadows in photos look washed out,
that is why; a scan with the scanner's automatic exposure/contrast off
would settle it. The first palette came from a daylight phone photo
(`#312a46`, `#e8e8e8`, `#ffec41`, `#c32420`, `#145bc4`, `#486d59`).

To measure again: upload a six-patch PNG in these colours *with an alpha
channel* (the server keeps those as PNG; others become JPEG, whose small
colour shifts the dithering turns into stray dots), scan or photograph it,
and run `tools/make_splash.py` after updating.

The datasheet only gives limits (CIE L\*a\*b\*): black L\* ≤ 16; white
L\* ≥ 62; yellow L\* ≥ 56, b\* ≥ 55; red L\* ≥ 22, a\* ≥ 34; blue
L\* ≥ 22, b\* ≤ −29; green L\* ≥ 30, a\* ≤ −15. The first palette was
built from those.

## Still to check on the hardware

- **Orientation:** whether 0 really is upright and unmirrored depends on
  the scan direction; fix a mirror with `PANEL_SCAN`, upside down with
  `PANEL_ROTATION`.
- **Window with scan 1 and 4:** Topwin's code shifts the gate window
  (72–599 instead of 0–527) for those, i.e. their controller counts gates
  from the other end. Here the window is always 0–791; if scan 1 or 4 draws
  shifted or cut off, that's why.
- **Temperature read:** works on this panel (the log said 19 °C in a room
  at about that temperature), although the datasheet says the serial
  interface is write-only: the controller answers on the data line (SDA,
  our MOSI) as Topwin's `EPD_read()` expects. If a log ever says "no
  answer", the waveform for `PANEL_FALLBACK_TEMP` is used.
- **Colours:** measured once from a photo (see Colours); a colorimeter
  would do better. The server picks new values up at the next heartbeat
  and dithers to them; old dithered copies are kept per palette, so
  nothing goes stale.

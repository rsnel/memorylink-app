#include "epd_spectra6.h"

#include <SPI.h>

// Controller colour code -> 2 bits, per pass (color_map and color_map1 in
// Topwin's reference code).
static const uint8_t PASS_MAP[2][16] = {
    {1, 1, 2, 3, 0, 1, 0, 1, 1, 1, 1, 1, 1, 1, 1, 1},
    {0, 1, 1, 3, 1, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1},
};

EpdSpectra6::EpdSpectra6(int sck, int mosi, int cs, int dc, int rst, int busy, uint32_t hz, int scan)
    : sck_(sck), mosi_(mosi), cs_(cs), dc_(dc), rst_(rst), busy_(busy), hz_(hz), scan_(scan) {
    static const uint8_t standard[] = {0x0, 0x1, 0x2, 0x3, 0x5, 0x6};
    setColours(standard, sizeof(standard));
}

void EpdSpectra6::setColours(const uint8_t* codes, size_t n) {
    for (int pass = 0; pass < 2; pass++) {
        for (int b = 0; b < 256; b++) {
            uint8_t hi = b >> 4, lo = b & 0x0F;
            uint8_t ch = hi < n ? codes[hi] & 0x0F : 1;  // unknown: white
            uint8_t cl = lo < n ? codes[lo] & 0x0F : 1;
            nibble_[pass][b] = (PASS_MAP[pass][ch] << 2) | PASS_MAP[pass][cl];
        }
    }
}

// Hand the pins to the SPI peripheral. The ESP8266's hardware SPI has fixed
// pins (SCK GPIO14, SDI GPIO13); the ESP32 takes any.
void EpdSpectra6::spiBegin() {
#ifdef ESP8266
    SPI.begin();
    // SPI.begin() also takes GPIO12 (the SPI's MISO, which this panel
    // doesn't use) and GPIO 13-15: give BUSY back to us if it is one of them.
    pinMode(busy_, INPUT);
#else
    SPI.begin(sck_, -1, mosi_, cs_);
#endif
}

void EpdSpectra6::reset() {
    digitalWrite(rst_, HIGH);
    delay(20);
    digitalWrite(rst_, LOW);
    delay(100);
    digitalWrite(rst_, HIGH);
    delay(100);
}

void EpdSpectra6::command(uint8_t cmd) {
    SPI.beginTransaction(SPISettings(hz_, MSBFIRST, SPI_MODE0));
    digitalWrite(dc_, LOW);
    digitalWrite(cs_, LOW);
    SPI.transfer(cmd);
    digitalWrite(cs_, HIGH);
    digitalWrite(dc_, HIGH);
    SPI.endTransaction();
}

void EpdSpectra6::data(uint8_t value) {
    SPI.beginTransaction(SPISettings(hz_, MSBFIRST, SPI_MODE0));
    digitalWrite(dc_, HIGH);
    digitalWrite(cs_, LOW);
    SPI.transfer(value);
    digitalWrite(cs_, HIGH);
    SPI.endTransaction();
}

void EpdSpectra6::commandWith(uint8_t cmd, std::initializer_list<uint8_t> values) {
    command(cmd);
    for (uint8_t v : values) data(v);
}

bool EpdSpectra6::waitIdle(uint32_t timeoutMs) {
    uint32_t start = millis();
    while (digitalRead(busy_) == LOW) {  // LOW: busy, HIGH: idle
        if (millis() - start > timeoutMs) return false;
        delay(10);
    }
    return true;
}

// The controller answers on the data line (SDA, our MOSI): take the pins
// from the SPI peripheral and clock one byte in by hand, as Topwin's
// EPD_read() does (bit read while the clock is low, then a clock pulse).
int EpdSpectra6::readTemperature() {
    command(0x40);  // temperature sensor calibration: measure
    if (!waitIdle(2000)) return -128;
    SPI.end();
    pinMode(sck_, OUTPUT);
    pinMode(mosi_, INPUT_PULLUP);
    digitalWrite(sck_, LOW);
    digitalWrite(dc_, HIGH);
    digitalWrite(cs_, LOW);
    uint8_t value = 0;
    for (int i = 0; i < 8; i++) {
        delayMicroseconds(2);
        value = (value << 1) | (digitalRead(mosi_) ? 1 : 0);
        digitalWrite(sck_, HIGH);
        delayMicroseconds(2);
        digitalWrite(sck_, LOW);
    }
    digitalWrite(cs_, HIGH);
    pinMode(mosi_, OUTPUT);
    spiBegin();
    if (value == 0xFF) return -128;  // nobody drove the line (pull-up)
    return (int8_t)value;            // whole degrees C, two's complement
}

bool EpdSpectra6::begin(int fallbackC) {
    pinMode(cs_, OUTPUT);
    pinMode(dc_, OUTPUT);
    pinMode(rst_, OUTPUT);
    pinMode(busy_, INPUT);
    digitalWrite(cs_, HIGH);
    digitalWrite(dc_, HIGH);
    spiBegin();

    reset();
    if (!waitIdle(2000)) return false;

    // Topwin's EPD_init(), with the window for this panel's geometry.
    // Panel setting: Topwin's scan 1-4 (UD: gate direction, SHL: source
    // direction).
    static const uint8_t PSR[4] = {0x27, 0x2F, 0x2B, 0x23};
    const int scan = scan_ >= 1 && scan_ <= 4 ? scan_ : 3;
    commandWith(0x00, {PSR[scan - 1], 0x2A});
    // Resolution: all sources, all 600 memory lines. Window: the 528 lines
    // the panel has (at the far end of the memory for scan 1/4).
    padFirst_ = scan == 1 || scan == 4;
    const uint16_t g0 = padFirst_ ? RAM_LINES - HEIGHT : 0, g1 = g0 + HEIGHT - 1;
    commandWith(0x61, {(uint8_t)(WIDTH >> 8), (uint8_t)(WIDTH & 0xFF),
                       (uint8_t)(RAM_LINES >> 8), (uint8_t)(RAM_LINES & 0xFF)});
    commandWith(0x83, {0x00, 0x00, (uint8_t)((WIDTH - 1) >> 8), (uint8_t)((WIDTH - 1) & 0xFF),
                       (uint8_t)(g0 >> 8), (uint8_t)(g0 & 0xFF), (uint8_t)(g1 >> 8), (uint8_t)(g1 & 0xFF),
                       0x01});
    commandWith(0x01, {0x07, 0x00});                                            // power setting
    commandWith(0x03, {0x10, 0x54, 0x44});                                      // power off sequence
    commandWith(0x06, {0x25, 0x25, 0x3C, 0x17});                                // booster soft start
    commandWith(0x30, {0x08});                                                  // PLL
    commandWith(0x41, {0x00});                                                  // internal temperature sensor
    commandWith(0x50, {0x37});                                                  // VCOM and data interval
    commandWith(0x62, {0x02, 0x02});
    commandWith(0xE7, {0x1C});
    commandWith(0xE3, {0x22});                                                  // power saving
    commandWith(0xE9, {0x01});
    commandWith(0xE1, {0x02});

    int t = readTemperature();
    tempC_ = t == -128 ? fallbackC : t;
    // Waveform per pass by temperature (Topwin's table; theirs leaves
    // exactly 5 degrees out, here it goes with the coldest step).
    if (tempC_ <= 5) { waveform_[0] = 2; waveform_[1] = 7; }
    else if (tempC_ <= 10) { waveform_[0] = 12; waveform_[1] = 17; }
    else if (tempC_ <= 20) { waveform_[0] = 22; waveform_[1] = 27; }
    else if (tempC_ <= 30) { waveform_[0] = 32; waveform_[1] = 37; }
    else { waveform_[0] = 42; waveform_[1] = 47; }
    Serial.printf("Panel temperature %d C%s\n", tempC_, t == -128 ? " (no answer, assumed)" : "");
    return true;
}

void EpdSpectra6::startPass(uint8_t pass) {
    commandWith(0xE0, {0x02});
    commandWith(0xE6, {waveform_[pass & 1]});
    waitIdle(2000);
    command(0x10);  // data start transmission
    if (padFirst_) pad();
}

void EpdSpectra6::pad() {
    // White is 01 in both passes: 0x55 is four white pixels.
    uint8_t white[WIDTH / 4];
    memset(white, 0x55, sizeof(white));
    for (int i = 0; i < RAM_LINES - HEIGHT; i++) sendPanelBytes(white, sizeof(white));
}

String EpdSpectra6::passMaps(size_t n) const {
    String out;
    for (int pass = 0; pass < 2; pass++) {
        if (pass) out += ',';
        for (size_t i = 0; i < n && i < 16; i++) out += (char)('0' + ((nibble_[pass][(i << 4) | i] >> 2) & 3));
    }
    return out;
}

void EpdSpectra6::convert(uint8_t pass, const uint8_t* raw4, size_t len, uint8_t* out) const {
    const uint8_t* map = nibble_[pass & 1];
    for (size_t i = 0; i + 1 < len; i += 2) *out++ = (map[raw4[i]] << 4) | map[raw4[i + 1]];
}

void EpdSpectra6::sendPanelBytes(const uint8_t* buf, size_t len) {
    SPI.beginTransaction(SPISettings(hz_, MSBFIRST, SPI_MODE0));
    digitalWrite(dc_, HIGH);
    digitalWrite(cs_, LOW);
    SPI.writeBytes(buf, len);
    digitalWrite(cs_, HIGH);
    SPI.endTransaction();
}

void EpdSpectra6::sendPixels(uint8_t pass, const uint8_t* raw4, size_t len) {
    uint8_t out[256];
    while (len >= 2) {
        size_t n = min(len, sizeof(out) * 2);
        convert(pass, raw4, n, out);
        sendPanelBytes(out, n / 2);
        raw4 += n;
        len -= n;
    }
}

void EpdSpectra6::startRefresh() {
    if (!padFirst_) pad();
    commandWith(0x17, {0xA5});  // refresh
}

bool EpdSpectra6::endPass() {
    startRefresh();
    return waitIdle(60000);
}

void EpdSpectra6::sleep() {
    command(0x02);  // power off
    delay(100);
    waitIdle(5000);
    commandWith(0x07, {0xA5});  // deep sleep
    delay(100);
}

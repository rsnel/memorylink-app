#include "epd_spectra6.h"

#include <SPI.h>

EpdSpectra6::EpdSpectra6(int sck, int mosi, int cs, int dc, int rst, int busy, uint32_t hz)
    : sck_(sck), mosi_(mosi), cs_(cs), dc_(dc), rst_(rst), busy_(busy), hz_(hz) {}

void EpdSpectra6::reset() {
    digitalWrite(rst_, HIGH);
    delay(20);
    digitalWrite(rst_, LOW);
    delay(2);
    digitalWrite(rst_, HIGH);
    delay(20);
}

void EpdSpectra6::command(uint8_t cmd) {
    SPI.beginTransaction(SPISettings(hz_, MSBFIRST, SPI_MODE0));
    digitalWrite(dc_, LOW);
    digitalWrite(cs_, LOW);
    SPI.transfer(cmd);
    digitalWrite(cs_, HIGH);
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

bool EpdSpectra6::begin() {
    pinMode(cs_, OUTPUT);
    pinMode(dc_, OUTPUT);
    pinMode(rst_, OUTPUT);
    pinMode(busy_, INPUT);
    digitalWrite(cs_, HIGH);
    SPI.begin(sck_, -1, mosi_, cs_);

    reset();
    if (!waitIdle(2000)) return false;
    delay(30);

    // Panel settings, as in Waveshare's Spectra 6 driver.
    commandWith(0xAA, {0x49, 0x55, 0x20, 0x08, 0x09, 0x18});  // CMDH
    commandWith(0x01, {0x3F});                                // power setting
    commandWith(0x00, {0x5F, 0x69});                          // panel setting
    commandWith(0x03, {0x00, 0x54, 0x00, 0x44});              // power off sequence
    commandWith(0x05, {0x40, 0x1F, 0x1F, 0x2C});              // booster 1
    commandWith(0x06, {0x6F, 0x1F, 0x17, 0x49});              // booster soft start
    commandWith(0x08, {0x6F, 0x1F, 0x1F, 0x22});              // booster 2
    commandWith(0x30, {0x03});                                // PLL
    commandWith(0x50, {0x3F});                                // VCOM and data interval
    commandWith(0x60, {0x02, 0x00});                          // TCON
    // Resolution: 528 (0x0210) x 792 (0x0318).
    commandWith(0x61, {(uint8_t)(WIDTH >> 8), (uint8_t)(WIDTH & 0xFF),
                       (uint8_t)(HEIGHT >> 8), (uint8_t)(HEIGHT & 0xFF)});
    commandWith(0x84, {0x01});
    commandWith(0xE3, {0x2F});                                // power saving

    command(0x04);  // power on
    return waitIdle(5000);
}

void EpdSpectra6::startImage() {
    command(0x10);  // data start transmission
}

void EpdSpectra6::send(const uint8_t* buf, size_t len) {
    SPI.beginTransaction(SPISettings(hz_, MSBFIRST, SPI_MODE0));
    digitalWrite(dc_, HIGH);
    digitalWrite(cs_, LOW);
    SPI.writeBytes(buf, len);
    digitalWrite(cs_, HIGH);
    SPI.endTransaction();
}

bool EpdSpectra6::refresh() {
    command(0x04);  // power on
    if (!waitIdle(5000)) return false;
    commandWith(0x12, {0x00});  // display refresh
    bool ok = waitIdle(60000);
    commandWith(0x02, {0x00});  // power off
    waitIdle(5000);
    return ok;
}

void EpdSpectra6::sleep() {
    commandWith(0x07, {0xA5});  // deep sleep
    delay(100);
}

// Driver for Topwin's TWE0368NW58-CNG-A0 (sold as TWE0368NW34-CNG-A0; 3.68",
// 528 x 792, E Ink Spectra 6, UltraChip UC8279E controller) through a
// DESPI-C02 adapter: 4-wire SPI (BS low), BUSY low while busy (datasheet).
//
// The command sequence is Topwin's reference code for this panel
// (TWE0368NW58-CNG-UC8279E 参考代码): reset, init, read the panel's
// temperature sensor, then two passes. Each pass sends the whole picture at
// 2 bits per pixel (its own colour map) and refreshes with a waveform chosen
// by the temperature. A picture is therefore sent twice.
//
// Geometry: 528 gate lines (the panel's columns, seen portrait with the FPC
// at the top) of 792 sources each, as in Topwin's reference code; so the
// scan order is landscape: 528 lines of 792 pixels. The resolution (0x61)
// is set explicitly: without it only 528 sources were driven (the bottom
// 528 rows of the portrait panel), whatever the window (0x83) said.
//
// The controller's memory has 600 gate lines in two banks of 300. With a
// resolution of 528 lines it put lines 264.. in the second bank, 36 lines
// on (a blank strip in the middle, the rest shifted). So the resolution is
// 600 lines and each pass is padded with 72 white lines: after the picture
// for scan 2/3 (window 0..527), before it for scan 1/4 (window 72..599, as
// in Topwin's code).
#pragma once

#include <Arduino.h>

class EpdSpectra6 {
public:
    static const uint16_t WIDTH = 792;   // in the panel's scan order (sources)
    static const uint16_t HEIGHT = 528;  // (gates)
    static const uint32_t PIXELS = (uint32_t)WIDTH * HEIGHT;
    static const uint32_t BYTES = PIXELS / 2;       // a picture in raw4 (2 pixels per byte)
    static const uint32_t PASS_BYTES = PIXELS / 4;  // one pass as the panel takes it
    static const uint16_t RAM_LINES = 600;          // gate lines in the controller's memory

    // scan: 1-4, Topwin's four scan directions (gate and source direction:
    // mirrors the picture vertically and/or horizontally).
    EpdSpectra6(int sck, int mosi, int cs, int dc, int rst, int busy, uint32_t hz, int scan = 3);

    // Palette index -> the controller's colour code (black 0, white 1,
    // yellow 2, red 3, blue 5, green 6). Unknown indices show white.
    void setColours(const uint8_t* codes, size_t n);

    // Wake the controller (hardware reset), set it up and read its
    // temperature (fallbackC if it doesn't answer). False if it doesn't
    // respond (BUSY stays low).
    bool begin(int fallbackC);
    int temperature() const { return tempC_; }

    // One pass (0, then 1): startPass(), exactly BYTES bytes of raw4 with
    // sendPixels() (or PASS_BYTES with sendPanelBytes(), already converted
    // with convert()), then endPass() shows it (some 10-20 s). False if the
    // controller stayed busy too long.
    void startPass(uint8_t pass);
    void sendPixels(uint8_t pass, const uint8_t* raw4, size_t len);  // len even
    void sendPanelBytes(const uint8_t* data, size_t len);
    bool endPass();
    // endPass() in two halves: start the refresh, and wait until it is done
    // (meanwhile the CPU may sleep until BUSY goes high: busyPin()).
    void startRefresh();
    bool waitReady(uint32_t timeoutMs) { return waitIdle(timeoutMs); }
    int busyPin() const { return busy_; }

    // The 2-bit value of each of the first n palette indices in pass 0 and
    // pass 1, as "012301,101231": the server converts pictures with it
    // (/api/frame/wake), so it always matches this driver.
    String passMaps(size_t n) const;

    // raw4 (len even) -> len / 2 bytes as the panel takes them in a pass.
    void convert(uint8_t pass, const uint8_t* raw4, size_t len, uint8_t* out) const;

    // Power off and deep sleep; only a hardware reset (begin()) wakes it.
    void sleep();

private:
    void reset();
    void spiBegin();
    void pad();  // the 72 unused lines of a pass, white
    void command(uint8_t cmd);
    void data(uint8_t value);
    void commandWith(uint8_t cmd, std::initializer_list<uint8_t> values);
    bool waitIdle(uint32_t timeoutMs);
    int readTemperature();  // -128: no answer

    int sck_, mosi_, cs_, dc_, rst_, busy_;
    uint32_t hz_;
    int scan_;
    int tempC_ = 20;
    bool padFirst_ = false;           // scan 1/4: unused lines come first
    uint8_t waveform_[2] = {22, 27};  // 0xE6 value per pass
    uint8_t nibble_[2][256];          // raw4 byte (2 pixels) -> 4 bits (2 pixels) per pass
};

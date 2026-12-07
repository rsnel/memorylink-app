// Driver for Topwin's TWE0368NW58-CNG-A0 (sold as TWE0368NW34-CNG-A0; 3.68",
// 528 x 792, E Ink Spectra 6, UltraChip UC8279E controller) through a
// DESPI-C02 adapter: 4-wire SPI (BS low), BUSY low while busy (datasheet).
//
// The datasheet has no command list. The command sequence follows
// Waveshare's driver for their Spectra 6 panels (epd7in3e); the
// panel-specific values in begin() come from there too and are to be
// checked against UC8279E example code.
#pragma once

#include <Arduino.h>

class EpdSpectra6 {
public:
    static const uint16_t WIDTH = 528;   // in the panel's scan order
    static const uint16_t HEIGHT = 792;
    static const uint32_t BYTES = (uint32_t)WIDTH * HEIGHT / 2;  // 2 pixels per byte

    EpdSpectra6(int sck, int mosi, int cs, int dc, int rst, int busy, uint32_t hz);

    // Wake the controller (hardware reset) and set it up. False if it
    // doesn't respond (BUSY stays low).
    bool begin();

    // Start sending a full picture: then exactly BYTES bytes with send(),
    // each 4 bits per pixel in the controller's colour codes, row by row.
    void startImage();
    void send(const uint8_t* data, size_t len);

    // Show the picture sent (takes 15-30 s) and switch the panel's power
    // off. False if the controller stayed busy too long.
    bool refresh();

    // Deep sleep; only a hardware reset (begin()) wakes it.
    void sleep();

private:
    void reset();
    void command(uint8_t cmd);
    void data(uint8_t value);
    void commandWith(uint8_t cmd, std::initializer_list<uint8_t> values);
    bool waitIdle(uint32_t timeoutMs);

    int sck_, mosi_, cs_, dc_, rst_, busy_;
    uint32_t hz_;
};

// A box with lines of text, drawn over the splash (in the frame's own
// orientation) to say why the frame can't show photos.
//
// It keeps the lines, not a bitmap: each pixel is worked out when the
// splash is sent to the panel (a bitmap of the box would be about 44 KB,
// more than an ESP8266 has free next to Wi-Fi).
#pragma once

#include <Arduino.h>

#include "font_data.h"

class TextBox {
public:
    // Palette indices (the order of PANEL_COLORS).
    static const uint8_t BLACK = 0, WHITE = 1, RED = 3;

    // A box of w x h pixels at (x, y) on the screen as the frame is seen.
    bool begin(int x, int y, int w, int h);

    // Add a line (wrapped to the box width; at most maxLines lines).
    void addLine(const BitmapFont& font, const String& text, uint8_t color, int maxLines = 2);
    // Space between lines.
    void addSpace(int pixels);

    // The palette index at screen position (sx, sy) as the frame is seen,
    // or 0xFF outside the box.
    uint8_t pixelAt(int sx, int sy) const;

private:
    struct Line {
        const BitmapFont* font = nullptr;
        String text;
        uint8_t color = BLACK;
        int y = 0;  // top, inside the box
    };
    static const int MAX_LINES = 8;

    int textWidth(const BitmapFont& font, const String& text) const;

    int x_ = 0, y_ = 0, w_ = 0, h_ = 0;
    int cursorY_ = 0;
    bool open_ = false;
    Line lines_[MAX_LINES];
    int count_ = 0;
    // The character found last (neighbouring pixels mostly fall in it).
    mutable int cacheLine_ = -1, cacheX0_ = 0, cacheW_ = 0;
    mutable uint16_t cacheOffset_ = 0;
};

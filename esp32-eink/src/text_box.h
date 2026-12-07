// A box with lines of text, drawn over the splash (in the frame's own
// orientation) to say why the frame can't show photos.
#pragma once

#include <Arduino.h>

#include "font_data.h"

class TextBox {
public:
    // Palette indices (the order of PANEL_COLORS).
    static const uint8_t BLACK = 0, WHITE = 1, RED = 3;

    // A box of w x h pixels at (x, y) on the screen as the frame is seen.
    // False if there isn't enough memory.
    bool begin(int x, int y, int w, int h);
    ~TextBox();

    // Add a line (wrapped to the box width; at most maxLines lines).
    void addLine(const BitmapFont& font, const String& text, uint8_t color, int maxLines = 2);
    // Space between lines.
    void addSpace(int pixels);

    // The palette index at screen position (sx, sy) as the frame is seen,
    // or 0xFF outside the box.
    uint8_t pixelAt(int sx, int sy) const;

private:
    void set(int x, int y, uint8_t color);
    int textWidth(const BitmapFont& font, const String& text) const;
    void drawText(const BitmapFont& font, int x, int y, const String& text, uint8_t color);

    int x_ = 0, y_ = 0, w_ = 0, h_ = 0;
    int cursorY_ = 0;
    uint8_t* pixels_ = nullptr;  // 4 bits per pixel
};

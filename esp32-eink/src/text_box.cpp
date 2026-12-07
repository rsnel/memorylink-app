#include "text_box.h"

static const int PADDING = 16;
static const int BORDER = 4;

bool TextBox::begin(int x, int y, int w, int h) {
    x_ = x;
    y_ = y;
    w_ = w;
    h_ = h;
    size_t bytes = ((size_t)w * h + 1) / 2;
    pixels_ = (uint8_t*)malloc(bytes);
    if (!pixels_) return false;
    // White inside, a red border, square corners.
    memset(pixels_, (WHITE << 4) | WHITE, bytes);
    for (int yy = 0; yy < h; yy++) {
        for (int xx = 0; xx < w; xx++) {
            if (xx < BORDER || yy < BORDER || xx >= w - BORDER || yy >= h - BORDER) set(xx, yy, RED);
        }
    }
    cursorY_ = PADDING;
    return true;
}

TextBox::~TextBox() {
    free(pixels_);
}

void TextBox::set(int x, int y, uint8_t color) {
    if (x < 0 || y < 0 || x >= w_ || y >= h_) return;
    size_t i = (size_t)y * w_ + x;
    uint8_t& b = pixels_[i / 2];
    if (i % 2 == 0) b = (b & 0x0F) | (color << 4);
    else b = (b & 0xF0) | (color & 0x0F);
}

uint8_t TextBox::pixelAt(int sx, int sy) const {
    int x = sx - x_, y = sy - y_;
    if (!pixels_ || x < 0 || y < 0 || x >= w_ || y >= h_) return 0xFF;
    size_t i = (size_t)y * w_ + x;
    uint8_t b = pixels_[i / 2];
    return i % 2 == 0 ? b >> 4 : b & 0x0F;
}

static uint8_t glyphIndex(char c) {
    uint8_t u = (uint8_t)c;
    return (u >= 32 && u <= 126) ? u - 32 : '?' - 32;
}

int TextBox::textWidth(const BitmapFont& font, const String& text) const {
    int w = 0;
    for (size_t i = 0; i < text.length(); i++) w += font.glyphs[glyphIndex(text[i])].width;
    return w;
}

void TextBox::drawText(const BitmapFont& font, int x, int y, const String& text, uint8_t color) {
    for (size_t i = 0; i < text.length(); i++) {
        const Glyph& g = font.glyphs[glyphIndex(text[i])];
        int rowBytes = (g.width + 7) / 8;
        const uint8_t* bits = font.bits + g.offset;
        for (int gy = 0; gy < font.height; gy++) {
            for (int gx = 0; gx < g.width; gx++) {
                if (bits[gy * rowBytes + gx / 8] & (0x80 >> (gx % 8))) set(x + gx, y + gy, color);
            }
        }
        x += g.width;
    }
}

void TextBox::addLine(const BitmapFont& font, const String& text, uint8_t color, int maxLines) {
    int maxWidth = w_ - 2 * PADDING;
    String rest = text;
    for (int line = 0; line < maxLines && rest.length() > 0; line++) {
        // Take as many words as fit; cut a word that is too long by itself.
        String part = rest;
        while (textWidth(font, part) > maxWidth) {
            int cut = part.lastIndexOf(' ');
            if (cut <= 0) {
                part.remove(part.length() - 1);
            } else {
                part.remove(cut);
            }
        }
        rest = rest.substring(part.length());
        rest.trim();
        if (line == maxLines - 1 && rest.length() > 0) {
            // Last line and still text left: end with "...".
            while (part.length() > 0 && textWidth(font, part + "...") > maxWidth) part.remove(part.length() - 1);
            part += "...";
        }
        drawText(font, PADDING, cursorY_, part, color);
        cursorY_ += font.height;
    }
}

void TextBox::addSpace(int pixels) {
    cursorY_ += pixels;
}

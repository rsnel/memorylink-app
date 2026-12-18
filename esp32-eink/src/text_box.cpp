#include "text_box.h"

static const int PADDING = 16;
static const int BORDER = 4;

// The font tables are in flash (PROGMEM): read them with the _P functions.
static Glyph glyphAt(const BitmapFont& font, char c) {
    uint8_t u = (uint8_t)c;
    uint8_t i = (u >= 32 && u <= 126) ? u - 32 : '?' - 32;
    Glyph g;
    memcpy_P(&g, &font.glyphs[i], sizeof(g));
    return g;
}

bool TextBox::begin(int x, int y, int w, int h) {
    x_ = x;
    y_ = y;
    w_ = w;
    h_ = h;
    cursorY_ = PADDING;
    count_ = 0;
    cacheLine_ = -1;
    open_ = w > 2 * PADDING && h > 2 * PADDING;
    return open_;
}

int TextBox::textWidth(const BitmapFont& font, const String& text) const {
    int w = 0;
    for (size_t i = 0; i < text.length(); i++) w += glyphAt(font, text[i]).width;
    return w;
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
        if (count_ < MAX_LINES) {
            Line& l = lines_[count_++];
            l.font = &font;
            l.text = part;
            l.color = color;
            l.y = cursorY_;
        }
        cursorY_ += font.height;
    }
}

void TextBox::addSpace(int pixels) {
    cursorY_ += pixels;
}

uint8_t TextBox::pixelAt(int sx, int sy) const {
    if (!open_) return 0xFF;
    int x = sx - x_, y = sy - y_;
    if (x < 0 || y < 0 || x >= w_ || y >= h_) return 0xFF;
    // White inside, a red border, square corners.
    if (x < BORDER || y < BORDER || x >= w_ - BORDER || y >= h_ - BORDER) return RED;
    for (int li = 0; li < count_; li++) {
        const Line& l = lines_[li];
        const BitmapFont& font = *l.font;
        if (y < l.y || y >= l.y + font.height) continue;
        // Which character is under x (the one found last, or look along the line)?
        if (cacheLine_ != li || x < cacheX0_ || x >= cacheX0_ + cacheW_) {
            int cx = PADDING;
            cacheLine_ = -1;
            for (size_t i = 0; i < l.text.length(); i++) {
                Glyph g = glyphAt(font, l.text[i]);
                if (x < cx) break;
                if (x < cx + g.width) {
                    cacheLine_ = li;
                    cacheX0_ = cx;
                    cacheW_ = g.width;
                    cacheOffset_ = g.offset;
                    break;
                }
                cx += g.width;
            }
            if (cacheLine_ != li) return WHITE;
        }
        int gx = x - cacheX0_, gy = y - l.y;
        int rowBytes = (cacheW_ + 7) / 8;
        uint8_t bits = pgm_read_byte(font.bits + cacheOffset_ + gy * rowBytes + gx / 8);
        return (bits & (0x80 >> (gx % 8))) ? l.color : WHITE;
    }
    return WHITE;
}

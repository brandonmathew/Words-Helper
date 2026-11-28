// Live-mode helpers (Stage 3): coordinate mapping between captured
// frames, the target window's client area, and the screen, plus the
// board change/settle tracking that decides when the live loop solves.
// Pure computation — no OS calls — so the unit tests cover exactly the
// math the capture/overlay code uses.
#include "live.h"

namespace wordshelper {

RectD boardRectImage(const Detection& det) {
    return RectD{static_cast<double>(det.left), static_cast<double>(det.top),
                 static_cast<double>(det.right), static_cast<double>(det.bottom)};
}

RectD cellRectImage(const Detection& det, int row, int col) {
    double x0 = det.left + col * det.pitchX;
    double y0 = det.top + row * det.pitchY;
    return RectD{x0, y0, x0 + det.pitchX, y0 + det.pitchY};
}

namespace {

RectD scaleRect(const RectD& r, double sx, double sy, double ox, double oy) {
    return RectD{r.x0 * sx + ox, r.y0 * sy + oy, r.x1 * sx + ox, r.y1 * sy + oy};
}

} // namespace

RectD imageToClient(const RectD& r, int imgW, int imgH, int clientW, int clientH) {
    if (imgW <= 0 || imgH <= 0) return r;
    return scaleRect(r, static_cast<double>(clientW) / imgW,
                     static_cast<double>(clientH) / imgH, 0, 0);
}

RectD imageToScreen(const RectD& r, int imgW, int imgH, const RectD& clientScreen) {
    if (imgW <= 0 || imgH <= 0) return r;
    return scaleRect(r, clientScreen.width() / imgW, clientScreen.height() / imgH,
                     clientScreen.x0, clientScreen.y0);
}

RectD boardRectClient(const Detection& det, int imgW, int imgH, int clientW, int clientH) {
    return imageToClient(boardRectImage(det), imgW, imgH, clientW, clientH);
}

RectD cellRectClient(const Detection& det, int row, int col, int imgW, int imgH,
                     int clientW, int clientH) {
    return imageToClient(cellRectImage(det, row, col), imgW, imgH, clientW, clientH);
}

RectD cellRectScreen(const Detection& det, int row, int col, int imgW, int imgH,
                     const RectD& clientScreen) {
    return imageToScreen(cellRectImage(det, row, col), imgW, imgH, clientScreen);
}

Image imageFromBgraRegion(const uint32_t* px, int srcW, int srcH, int x0, int y0,
                          int w, int h) {
    Image out;
    if (!px || srcW <= 0 || srcH <= 0 || w <= 0 || h <= 0 || x0 < 0 || y0 < 0)
        return out;
    if (x0 + w > srcW || y0 + h > srcH) return out;
    out.width = w;
    out.height = h;
    out.rgb.resize(static_cast<size_t>(w) * h * 3);
    for (int y = 0; y < h; ++y) {
        const uint32_t* src = px + static_cast<size_t>(y0 + y) * srcW + x0;
        for (int x = 0; x < w; ++x) {
            uint32_t v = src[x]; // bytes [B, G, R, A] in memory order
            size_t i = static_cast<size_t>(y) * w + x;
            out.rgb[3 * i] = static_cast<uint8_t>((v >> 16) & 0xFF);     // R
            out.rgb[3 * i + 1] = static_cast<uint8_t>((v >> 8) & 0xFF);  // G
            out.rgb[3 * i + 2] = static_cast<uint8_t>(v & 0xFF);         // B
        }
    }
    return out;
}

Image imageFromBgra(const uint32_t* px, int w, int h) {
    return imageFromBgraRegion(px, w, h, 0, 0, w, h);
}

IntPoint clientOffsetInWindow(int winLeft, int winTop, int clientScreenX,
                              int clientScreenY) {
    return IntPoint{clientScreenX - winLeft, clientScreenY - winTop};
}

std::string boardSignature(const Detection& det) {
    if (!det.ok || det.size <= 0) return "";
    std::string sig;
    sig.reserve(static_cast<size_t>(det.size) * det.size + det.rack.size() + 8);
    sig += std::to_string(det.size);
    sig += '|';
    for (const std::string& row : det.board) sig += row;
    sig += '|';
    sig += det.rack;
    return sig;
}

bool SettleTracker::observe(const std::string& signature) {
    if (signature.empty()) {
        seen_.clear();
        stableCount_ = 0;
        pending_.clear();
        return false;
    }
    if (signature == seen_) {
        ++stableCount_;
    } else {
        seen_ = signature;
        stableCount_ = 1;
    }
    if (stableCount_ >= kSettleFrames && seen_ != handled_ && seen_ != pending_) {
        pending_ = seen_;
        return true;
    }
    return false;
}

void SettleTracker::markHandled() {
    if (!pending_.empty()) handled_ = pending_;
    pending_.clear();
}

void SettleTracker::reset() {
    seen_.clear();
    handled_.clear();
    pending_.clear();
    stableCount_ = 0;
}

} // namespace wordshelper

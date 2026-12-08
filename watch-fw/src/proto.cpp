#include "proto.h"

#include <cstdio>
#include <cstring>

namespace vw {

void FrameDecoder::reset() {
  len_ = 0;
  expected_ = 0;
  inProgress_ = false;
  buf_[0] = '\0';
}

FrameResult FrameDecoder::feed(const uint8_t* frame, size_t len) {
  if (len == 0) {
    reset();
    return FrameResult::Rejected;
  }
  const uint8_t header = frame[0];
  const uint8_t seq = header & kSeqMask;
  if (header & kFirst) {
    if (seq != 0) {
      reset();
      return FrameResult::Rejected;
    }
    reset();
    inProgress_ = true;
  } else if (!inProgress_ || seq != expected_) {
    reset();
    return FrameResult::Rejected;
  }
  const size_t payload = len - 1;
  if (len_ + payload > kMaxMessage) {
    reset();
    return FrameResult::Rejected;
  }
  memcpy(buf_ + len_, frame + 1, payload);
  len_ += payload;
  expected_ = (expected_ + 1) & kSeqMask;
  if (!(header & kLast)) return FrameResult::Partial;

  inProgress_ = false;
  buf_[len_] = '\0';
  if (len_ == 0) {  // messages are never empty
    reset();
    return FrameResult::Rejected;
  }
  return FrameResult::Complete;
}

void IdMemory::remember(uint16_t id, bool ok, const char* err) {
  Entry& e = entries_[next_];
  e.used = true;
  e.id = id;
  e.ok = ok;
  e.err = ok ? nullptr : err;
  next_ = (next_ + 1) % kSize;
}

bool IdMemory::find(uint16_t id, bool* ok, const char** err) const {
  for (const Entry& e : entries_) {
    if (e.used && e.id == id) {
      *ok = e.ok;
      *err = e.err;
      return true;
    }
  }
  return false;
}

void IdMemory::clear() {
  for (Entry& e : entries_) e = Entry{};
  next_ = 0;
}

namespace {

// U+00C0..U+00FF. German umlauts use the usual two-letter spelling.
const char* const kLatin1[64] = {
    "A", "A", "A", "A", "Ae", "A", "AE", "C", "E", "E", "E", "E", "I", "I", "I", "I",
    "D", "N", "O", "O", "O", "O", "Oe", "x", "O", "U", "U", "U", "Ue", "Y", "Th", "ss",
    "a", "a", "a", "a", "ae", "a", "ae", "c", "e", "e", "e", "e", "i", "i", "i", "i",
    "d", "n", "o", "o", "o", "o", "oe", "/", "o", "u", "u", "u", "ue", "y", "th", "y",
};

const char* replacement(uint32_t cp) {
  if (cp >= 0xC0 && cp <= 0xFF) return kLatin1[cp - 0xC0];
  switch (cp) {
    case 0x00A0: return " ";
    case 0x00B0: return " deg ";
    case 0x2013: case 0x2014: case 0x2212: return "-";
    case 0x2018: case 0x2019: case 0x201A: return "'";
    case 0x201C: case 0x201D: case 0x201E: return "\"";
    case 0x2026: return "...";
    default: return "?";
  }
}

}  // namespace

void toAscii(const char* in, char* out, size_t outSize) {
  if (outSize == 0) return;
  size_t o = 0;
  const auto* p = reinterpret_cast<const uint8_t*>(in ? in : "");
  while (*p && o + 1 < outSize) {
    if (*p < 0x80) {
      out[o++] = (*p >= 0x20 && *p != 0x7F) ? static_cast<char>(*p) : ' ';
      p++;
      continue;
    }
    // Decode one UTF-8 sequence; a malformed one counts as one unknown character.
    uint32_t cp = 0;
    int extra = 0;
    if ((*p & 0xE0) == 0xC0) { cp = *p & 0x1F; extra = 1; }
    else if ((*p & 0xF0) == 0xE0) { cp = *p & 0x0F; extra = 2; }
    else if ((*p & 0xF8) == 0xF0) { cp = *p & 0x07; extra = 3; }
    p++;
    for (int i = 0; i < extra && (*p & 0xC0) == 0x80; i++, p++) cp = (cp << 6) | (*p & 0x3F);
    while ((*p & 0xC0) == 0x80) p++;
    for (const char* r = replacement(extra ? cp : 0xFFFD); *r && o + 1 < outSize; r++) out[o++] = *r;
  }
  out[o] = '\0';
}

Kind kindFromString(const char* s) {
  if (!s) return Kind::Unknown;
  if (strcmp(s, "light") == 0) return Kind::Light;
  if (strcmp(s, "switch") == 0) return Kind::Switch;
  if (strcmp(s, "lock") == 0) return Kind::Lock;
  return Kind::Unknown;
}

const char* stateLabel(Kind kind, bool known, bool on, int bri, const char* st, char* buf, size_t n) {
  if (!known) {
    snprintf(buf, n, "Unknown");
  } else if (kind == Kind::Lock) {
    const char* s = st ? st : (on ? "locked" : "unlocked");
    if (strcmp(s, "locked") == 0) snprintf(buf, n, "Locked");
    else if (strcmp(s, "unlocked") == 0) snprintf(buf, n, "Unlocked");
    else if (strcmp(s, "locking") == 0) snprintf(buf, n, "Locking");
    else if (strcmp(s, "unlocking") == 0) snprintf(buf, n, "Unlocking");
    else if (strcmp(s, "jammed") == 0) snprintf(buf, n, "Jammed");
    else if (strcmp(s, "open") == 0) snprintf(buf, n, "Open");
    else snprintf(buf, n, "Unavailable");
  } else if (on && bri >= 0 && kind == Kind::Light) {
    snprintf(buf, n, "On %d%%", bri);
  } else {
    snprintf(buf, n, on ? "On" : "Off");
  }
  return buf;
}

Gesture classifyGesture(int dx, int dy, uint32_t durationMs) {
  const int ax = dx < 0 ? -dx : dx;
  const int ay = dy < 0 ? -dy : dy;
  if (ax <= kTapMaxMovePx && ay <= kTapMaxMovePx) {
    return durationMs <= kTapMaxMs ? Gesture::Tap : Gesture::None;
  }
  if (durationMs > kSwipeMaxMs) return Gesture::None;
  // Mostly along one axis: the main axis at least twice the other.
  if (ay >= kSwipeMinPx && ay >= 2 * ax) return dy < 0 ? Gesture::SwipeUp : Gesture::SwipeDown;
  if (ax >= kSwipeMinPx && ax >= 2 * ay) return dx < 0 ? Gesture::SwipeLeft : Gesture::SwipeRight;
  return Gesture::None;
}

const char* gestureName(Gesture g) {
  switch (g) {
    case Gesture::Tap: return "tap";
    case Gesture::SwipeUp: return "swipe up";
    case Gesture::SwipeDown: return "swipe down";
    case Gesture::SwipeLeft: return "swipe left";
    case Gesture::SwipeRight: return "swipe right";
    default: return "none";
  }
}

DetailHit detailHitTest(int x, int y, bool dim, size_t swatchCount, size_t* swatch) {
  if (y < kDetailHeaderH) return DetailHit::Back;
  if (y >= kDetailBriTop && y < kDetailBriBottom) {
    if (!dim) return DetailHit::None;
    if (x < kDetailBriBoxW) return DetailHit::Dimmer;
    if (x >= 240 - kDetailBriBoxW) return DetailHit::Brighter;
    return DetailHit::None;
  }
  const int powerBottom = swatchCount > 0 ? kDetailSwatchTop - 4 : 240;
  if (y >= kDetailPowerTop && y < powerBottom) return DetailHit::Power;
  if (swatchCount > 0 && y >= kDetailSwatchTop) {
    size_t i = static_cast<size_t>(x < 0 ? 0 : x) * swatchCount / 240;
    if (i >= swatchCount) i = swatchCount - 1;
    if (swatch) *swatch = i;
    return DetailHit::Swatch;
  }
  return DetailHit::None;
}

int stepBrightness(int current, bool up) {
  if (current < 0) current = 0;
  if (up) return current >= 100 ? 100 : (current / 10 + 1) * 10;
  if (current <= 10) return 0;
  return ((current - 1) / 10) * 10;
}

size_t colorSwatches(bool ct, bool rgb, const char** out, size_t max) {
  static const char* const kAll[] = {"warm", "cool", "red", "green", "blue"};
  size_t n = 0;
  for (size_t i = 0; i < 5 && n < max; i++) {
    const bool white = i < 2;
    if (white ? (ct || rgb) : rgb) out[n++] = kAll[i];
  }
  return n;
}

}  // namespace vw

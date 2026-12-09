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

int drawerHit(int x, int y, size_t appCount) {
  if (x < 0 || y < 0 || x >= kDrawerCols * kDrawerCell || y >= kDrawerCols * kDrawerCell) return kDrawerClose;
  const int i = (y / kDrawerCell) * kDrawerCols + x / kDrawerCell;
  return i < static_cast<int>(appCount) ? i : -1;
}

int rowAt(int y, int top, int rowH, size_t first, size_t visible, size_t count) {
  if (y < top || rowH <= 0) return -1;
  const size_t row = static_cast<size_t>((y - top) / rowH);
  if (row >= visible || first + row >= count) return -1;
  return static_cast<int>(first + row);
}

size_t scrollList(size_t first, size_t count, size_t visible, int pages, size_t overlap) {
  if (count <= visible || visible == 0) return 0;
  const size_t maxFirst = count - visible;
  const size_t step = visible > overlap ? visible - overlap : 1;
  long next = static_cast<long>(first) + static_cast<long>(pages) * static_cast<long>(step);
  if (next < 0) next = 0;
  if (next > static_cast<long>(maxFirst)) next = static_cast<long>(maxFirst);
  return static_cast<size_t>(next);
}

size_t wrapText(const char* text, int maxW, TextWidthFn width, void* ctx, TextLine* lines, size_t maxLines,
                bool* cut) {
  char buf[128];
  size_t n = 0;
  size_t pos = 0;
  if (cut) *cut = false;
  for (;;) {
    while (text[pos] == ' ') pos++;
    if (text[pos] == '\0') break;
    if (n == maxLines) {
      if (cut) *cut = true;
      break;
    }
    // The longest prefix that fits, and the last word end within it.
    size_t fit = 0, lastBreak = 0;
    for (size_t i = 1; text[pos + i - 1] && i < sizeof(buf); i++) {
      memcpy(buf, text + pos, i);
      buf[i] = '\0';
      if (width(buf, ctx) > maxW) break;
      fit = i;
      if (text[pos + i] == ' ' || text[pos + i] == '\0') lastBreak = i;
    }
    if (fit == 0) fit = 1;  // even one character is too wide: take it anyway
    const size_t take = (text[pos + fit] == '\0' || lastBreak == 0) ? fit : lastBreak;
    lines[n].start = static_cast<uint16_t>(pos);
    lines[n].len = static_cast<uint16_t>(take);
    n++;
    pos += take;
  }
  return n;
}

namespace {
int b64Value(char c) {
  if (c >= 'A' && c <= 'Z') return c - 'A';
  if (c >= 'a' && c <= 'z') return c - 'a' + 26;
  if (c >= '0' && c <= '9') return c - '0' + 52;
  if (c == '+') return 62;
  if (c == '/') return 63;
  return -1;
}
}  // namespace

long base64Decode(const char* in, size_t inLen, uint8_t* out, size_t outMax) {
  uint32_t acc = 0;
  int bits = 0;
  size_t n = 0;
  for (size_t i = 0; i < inLen; i++) {
    if (in[i] == '=') break;
    const int v = b64Value(in[i]);
    if (v < 0) return -1;
    acc = (acc << 6) | static_cast<uint32_t>(v);
    bits += 6;
    if (bits >= 8) {
      bits -= 8;
      if (n == outMax) return -1;
      out[n++] = static_cast<uint8_t>((acc >> bits) & 0xFF);
    }
  }
  return static_cast<long>(n);
}

CamHit cameraRowHit(int x, int yInRow) {
  if (yInRow < 0 || yInRow >= kCamRowH) return CamHit::None;
  if (x >= kCamBtnX && yInRow >= kCamPicTop) return CamHit::Refresh;
  return CamHit::Open;
}

CamViewHit cameraViewHit(int x, int y) {
  if (x < kCamBackW && y < kCamBackH) return CamViewHit::Back;
  if (x >= kCamRefreshX && y >= kCamRefreshY) return CamViewHit::Refresh;
  return CamViewHit::None;
}

int musicButtonAt(int x, int y) {
  if (y < kMusicBtnTop || y >= 240 || x < kMusicBtnX0) return -1;
  const int i = (x - kMusicBtnX0) / (kMusicBtnW + kMusicBtnGap);
  return i < 4 ? i : -1;  // a tap in a gap counts for the button on its left
}

int backlightDuty(int pct) {
  if (pct < 1) pct = 1;
  if (pct > 100) pct = 100;
  const int duty = (255 * pct * pct + 5000) / 10000;
  return duty < 2 ? 2 : duty;
}

int stepScreenBrightness(int pct, bool up) {
  int next = up ? (pct / 10 + 1) * 10 : ((pct - 1) / 10) * 10;
  if (next < kMinBrightness) next = kMinBrightness;
  if (next > 100) next = 100;
  return next;
}

BriHit brightnessHit(int x, int y) {
  if (y >= 0 && y < kHeaderH) return x >= 0 && x < kMenuHitW ? BriHit::Back : BriHit::None;
  if (y >= kBriBtnTop && y < kBriBtnBottom) return x < 120 ? BriHit::Down : BriHit::Up;
  if (y >= kBriAutoTop && y < 240) return BriHit::Auto;
  return BriHit::None;
}

TvHeaderHit tvHeaderHit(int x, int y) {
  if (y < 0 || y >= kHeaderH) return TvHeaderHit::None;
  if (x >= 0 && x < kMenuHitW) return TvHeaderHit::Back;
  if (x >= kTvPowerX && x < 240) return TvHeaderHit::Power;
  return TvHeaderHit::None;
}

const char* playerStateLabel(const char* st) {
  static const struct {
    const char* st;
    const char* label;
  } kLabels[] = {{"playing", "Playing"}, {"paused", "Paused"},   {"idle", "Idle"},
                 {"on", "On"},           {"off", "Off"},         {"standby", "Standby"},
                 {"buffering", "Loading"}, {"unavailable", "Unavailable"}};
  for (const auto& l : kLabels) {
    if (strcmp(st, l.st) == 0) return l.label;
  }
  return "Unknown";
}

bool playerIsOff(const char* st) {
  return strcmp(st, "off") == 0 || strcmp(st, "standby") == 0 || strcmp(st, "unavailable") == 0 ||
         strcmp(st, "unknown") == 0 || !*st;
}

void formatTrackTime(int64_t ms, char* out, size_t n) {
  if (ms < 0) {
    snprintf(out, n, "-:--");
    return;
  }
  const long s = static_cast<long>(ms / 1000);
  if (s >= 3600) {
    snprintf(out, n, "%ld:%02ld:%02ld", s / 3600, (s / 60) % 60, s % 60);
  } else {
    snprintf(out, n, "%ld:%02ld", s / 60, s % 60);
  }
}

int64_t trackPosition(int64_t pos, uint32_t at, uint32_t now, bool playing, int64_t dur) {
  if (pos < 0) return -1;
  int64_t p = pos + (playing ? static_cast<int64_t>(static_cast<uint32_t>(now - at)) : 0);
  if (dur > 0 && p > dur) p = dur;
  return p;
}

int32_t localDay(int64_t epoch, int tzOffsetMin) {
  const int64_t local = epoch + static_cast<int64_t>(tzOffsetMin) * 60;
  int64_t d = local / 86400;
  if (local % 86400 < 0) d--;  // before 1970: round down
  return static_cast<int32_t>(d);
}

int localHour(int64_t epoch, int tzOffsetMin) {
  const int64_t local = epoch + static_cast<int64_t>(tzOffsetMin) * 60;
  int64_t s = local % 86400;
  if (s < 0) s += 86400;
  return static_cast<int>(s / 3600);
}

// Howard Hinnant's civil_from_days.
void formatDay(int32_t day, char* out, size_t n) {
  int64_t z = static_cast<int64_t>(day) + 719468;
  const int64_t era = (z >= 0 ? z : z - 146096) / 146097;
  const int64_t doe = z - era * 146097;
  const int64_t yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
  int64_t y = yoe + era * 400;
  const int64_t doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
  const int64_t mp = (5 * doy + 2) / 153;
  const int64_t d = doy - (153 * mp + 2) / 5 + 1;
  const int64_t m = mp < 10 ? mp + 3 : mp - 9;
  if (m <= 2) y++;
  snprintf(out, n, "%04d-%02d-%02d", static_cast<int>(y), static_cast<int>(m), static_cast<int>(d));
}

void addSteps(StepDay* days, size_t& count, int32_t day, int hour, uint32_t n) {
  if (hour < 0 || hour > 23 || n == 0) return;
  StepDay* target = nullptr;
  for (size_t i = 0; i < count; i++) {
    if (days[i].day == day) target = &days[i];
  }
  if (!target) {
    if (count > 0 && day < days[count - 1].day) return;  // older than what is kept
    if (count == kStepDays) {
      for (size_t i = 1; i < count; i++) days[i - 1] = days[i];
      count--;
    }
    target = &days[count++];
    target->day = day;
    for (uint16_t& h : target->hours) h = 0;
  }
  const uint32_t sum = target->hours[hour] + n;
  target->hours[hour] = static_cast<uint16_t>(sum > 65535 ? 65535 : sum);
}

uint32_t dayTotal(const StepDay& d) {
  uint32_t t = 0;
  for (uint16_t h : d.hours) t += h;
  return t;
}

uint32_t stepDelta(uint32_t last, uint32_t now) { return now >= last ? now - last : now; }

void formatThousands(uint32_t v, char* out, size_t n) {
  char raw[16];
  snprintf(raw, sizeof(raw), "%lu", static_cast<unsigned long>(v));
  const size_t len = strlen(raw);
  size_t o = 0;
  for (size_t i = 0; i < len && o + 1 < n; i++) {
    if (i > 0 && (len - i) % 3 == 0 && o + 2 < n) out[o++] = ',';
    out[o++] = raw[i];
  }
  out[o] = '\0';
}

}  // namespace vw

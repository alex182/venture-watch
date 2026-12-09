// Venture Watch protocol v1: framing and duplicate-id memory (docs/protocol.md §3, §5).
// Plain C++ with no Arduino dependencies, so it is unit tested on the host
// (pio test -e native) against the same cases as android/core-protocol.
#pragma once

#include <stddef.h>
#include <stdint.h>
#include <string.h>

namespace vw {

constexpr size_t kMaxMessage = 4096;
constexpr uint8_t kFirst = 0x80;
constexpr uint8_t kLast = 0x40;
constexpr uint8_t kSeqMask = 0x3F;
constexpr size_t kMinMtu = 23;

enum class FrameResult { Partial, Complete, Rejected };

// Reassembles frames into one message, following the table in §3. After
// Complete, message() is a NUL-terminated copy valid until the next feed().
class FrameDecoder {
 public:
  FrameResult feed(const uint8_t* frame, size_t len);
  void reset();
  const char* message() const { return buf_; }
  size_t length() const { return len_; }

 private:
  char buf_[kMaxMessage + 1] = {};
  size_t len_ = 0;
  uint8_t expected_ = 0;
  bool inProgress_ = false;
};

// Payload bytes per frame at a given ATT MTU: MTU − 3 for ATT, − 1 for the header.
inline size_t payloadPerFrame(size_t mtu) { return (mtu < kMinMtu ? kMinMtu : mtu) - 4; }

// Splits msg into frames for the MTU and calls sink(frame, frameLen) for each.
// Returns the number of frames, or 0 if msg is empty or longer than kMaxMessage.
template <typename Sink>
size_t encodeFrames(const char* msg, size_t len, size_t mtu, Sink sink) {
  if (len == 0 || len > kMaxMessage) return 0;
  const size_t per = payloadPerFrame(mtu);
  uint8_t frame[1 + 514];
  size_t offset = 0;
  size_t count = 0;
  while (offset < len) {
    const size_t n = (len - offset < per) ? len - offset : per;
    uint8_t header = static_cast<uint8_t>(count & kSeqMask);
    if (offset == 0) header |= kFirst;
    if (offset + n == len) header |= kLast;
    frame[0] = header;
    memcpy(frame + 1, msg + offset, n);
    sink(frame, n + 1);
    offset += n;
    count++;
  }
  return count;
}

// Remembers the last 16 received ids and how each was acked (§5), so a retry
// is acked the same way without being applied twice.
class IdMemory {
 public:
  static constexpr size_t kSize = 16;
  void remember(uint16_t id, bool ok, const char* err);
  // Returns true if id was seen; then *ok and *err (nullptr when ok) say how it was acked.
  bool find(uint16_t id, bool* ok, const char** err) const;
  void clear();

 private:
  struct Entry {
    bool used = false;
    uint16_t id = 0;
    bool ok = false;
    const char* err = nullptr;  // always a string literal (error constants)
  };
  Entry entries_[kSize];
  size_t next_ = 0;
};

// Copies UTF-8 text into an ASCII buffer for the watch's ASCII-only fonts,
// transliterating what it can: "…" → "...", ä → "ae", é → "e", ß → "ss",
// curly quotes and dashes → ASCII, "°" → " deg ". Other code points become
// '?', control characters a space. Always NUL-terminates; cuts at outSize − 1.
void toAscii(const char* in, char* out, size_t outSize);

// Entity kinds from `entities` (docs/protocol.md). Unknown kinds are skipped.
enum class Kind : uint8_t { Unknown, Light, Switch, Lock };
Kind kindFromString(const char* s);

// The words shown for an item's state, e.g. "On 40%", "Off", "Locked", "Jammed".
// `st` is the lock state from `state` (may be null). Writes into buf and returns it.
const char* stateLabel(Kind kind, bool known, bool on, int bri, const char* st, char* buf, size_t n);

// A press on a locked lock only arms a confirmation; the second press unlocks.
inline bool pressNeedsConfirm(Kind kind, bool known, bool on) { return kind == Kind::Lock && known && on; }

// Touchscreen gestures, from where a finger went down to where it lifted.
// A tap barely moves and is short; a swipe moves at least kSwipeMinPx, mostly
// along one axis. Anything in between (a slow drag, a diagonal) is ignored so a
// sleeve brushing the screen does nothing.
enum class Gesture { None, Tap, SwipeUp, SwipeDown, SwipeLeft, SwipeRight };
constexpr int kTapMaxMovePx = 24;
constexpr uint32_t kTapMaxMs = 700;
constexpr int kSwipeMinPx = 40;  // real swipes down from mid-screen measured 48-53 px
constexpr uint32_t kSwipeMaxMs = 1000;
Gesture classifyGesture(int dx, int dy, uint32_t durationMs);
// A finger held still for kLongPressMs is a long press; it fires while still down.
constexpr uint32_t kLongPressMs = 600;
inline bool isLongPress(int dx, int dy, uint32_t heldMs) {
  return (dx < 0 ? -dx : dx) <= kTapMaxMovePx && (dy < 0 ? -dy : dy) <= kTapMaxMovePx && heldMs >= kLongPressMs;
}

// Light detail screen (240x240): header (back), brightness -/+, power, color swatches.
constexpr int kDetailHeaderH = 44;
constexpr int kDetailBriTop = 48, kDetailBriBottom = 120, kDetailBriBoxW = 72;
constexpr int kDetailPowerTop = 124;
constexpr int kDetailSwatchTop = 184;
enum class DetailHit { None, Back, Dimmer, Brighter, Power, Swatch };
// Which control is at (x, y); *swatch gets the swatch index for DetailHit::Swatch.
DetailHit detailHitTest(int x, int y, bool dim, size_t swatchCount, size_t* swatch);

// 10% steps; down from 10% or less is 0 (off).
int stepBrightness(int current, bool up);

// The colors a light offers, in docs/protocol.md "cmd" names: warm and cool with
// color temperature or RGB, red, green and blue with RGB. Returns how many.
size_t colorSwatches(bool ct, bool rgb, const char** out, size_t max);

const char* gestureName(Gesture g);

// ---- Navigation: menu button, app drawer, scrolling lists (240x240) ----------

// Screens with a header have a menu (hamburger) or back button in the top-left corner.
constexpr int kHeaderH = 44;
constexpr int kMenuHitW = 64;
inline bool inMenuButton(int x, int y, int headerH = kHeaderH) { return x >= 0 && x < kMenuHitW && y >= 0 && y < headerH; }

// The app drawer: the whole screen, a grid of kDrawerCols x kDrawerCols tiles of
// kDrawerCell px, one per app, in rows from the top left. A swipe (or a double press)
// closes it.
constexpr int kDrawerCols = 3;
constexpr int kDrawerCell = 80;
constexpr int kDrawerClose = -2;  // off the screen
// Which app (0..appCount-1) is at (x, y); -1 on a tile without an app; kDrawerClose
// off the screen.
int drawerHit(int x, int y, size_t appCount);

// A list of `count` rows of rowH px from y = top, showing `visible` rows from `first`.
// Returns the row index under y, or -1.
int rowAt(int y, int top, int rowH, size_t first, size_t visible, size_t count);
// Scrolls a list by `pages` screens (a page is visible rows, overlap rows kept),
// clamped so the last page is full. Returns the new first row.
size_t scrollList(size_t first, size_t count, size_t visible, int pages, size_t overlap = 0);

// Word wrap: splits text into lines no wider than maxW according to width(), which
// measures a NUL-terminated string. Breaks after spaces when it can, mid-word when
// a word alone is too wide. Returns the number of lines (at most maxLines; *cut is
// set when text was left over).
struct TextLine {
  uint16_t start;
  uint16_t len;
};
using TextWidthFn = int (*)(const char* s, void* ctx);
size_t wrapText(const char* text, int maxW, TextWidthFn width, void* ctx, TextLine* lines, size_t maxLines,
                bool* cut = nullptr);

// Find phone: one big button (Ring phone / Stop) between these lines.
constexpr int kFindBtnTop = 56, kFindBtnBottom = 176;
inline bool inFindButton(int y) { return y >= kFindBtnTop && y < kFindBtnBottom; }

// ---- Music -------------------------------------------------------------------

// The album art (asked for as a 96x96 picture of "media"), the progress bar, and a row
// of 4 buttons at the bottom: prev / play-pause / next / volume, or in volume mode
// down / mute / up / back.
constexpr int kArtSide = 96;
constexpr int kArtX = 6, kArtY = 50;
constexpr int kMusicBarY = 154, kMusicBarH = 6;
constexpr int kMusicBtnTop = 188;
constexpr int kMusicBtnX0 = 2, kMusicBtnW = 57, kMusicBtnGap = 2;
// Which button (0..3) is at x, y; -1 elsewhere.
int musicButtonAt(int x, int y);
// "m:ss", or "h:mm:ss" from an hour; ms < 0: "-:--".
void formatTrackTime(int64_t ms, char* out, size_t n);
// The position now: pos was at watch time `at` (ms) and moves on while playing,
// never past dur (dur <= 0: unknown). pos < 0: unknown, stays so.
int64_t trackPosition(int64_t pos, uint32_t at, uint32_t now, bool playing, int64_t dur);

// ---- TV ---------------------------------------------------------------------------

// The TV app (docs/protocol.md "players"): a list of up to 4 players, two a screen, and
// one player with the Music app's layout (art, text, bar, 4 buttons). Its header has
// back on the left and power on the right.
constexpr int kTvRowH = 97;
constexpr size_t kTvVisible = 2;
constexpr int kTvPowerX = 188;  // the power button: x 188-240 of the header
enum class TvHeaderHit { None, Back, Power };
TvHeaderHit tvHeaderHit(int x, int y);
// What Home Assistant's state says in words: "Playing", "Paused", "Off", ...
const char* playerStateLabel(const char* st);
// Off, on standby or unavailable: nothing to show or control but power.
bool playerIsOff(const char* st);

// ---- Brightness ----------------------------------------------------------------------

// The backlight's PWM duty (0-255) for a brightness in percent: by eye, so the low end gets
// the fine steps (duty grows with the square), never fully off (1% is still lit).
int backlightDuty(int pct);
// The Brightness screen's - and + : 10% steps, from 5% to 100%.
constexpr int kMinBrightness = 5;
int stepScreenBrightness(int pct, bool up);
// The Brightness screen (swipe down on the clock): back in the header, then the level,
// - and + side by side, and Auto across the bottom.
constexpr int kBriBtnTop = 140, kBriBtnBottom = 198, kBriAutoTop = 202;
enum class BriHit { None, Back, Down, Up, Auto };
BriHit brightnessHit(int x, int y);

// ---- Steps ----------------------------------------------------------------------

// Steps per hour of a local day; the watch keeps the last kStepDays days, oldest first.
constexpr size_t kStepDays = 7;
struct StepDay {
  int32_t day;  // local days since 1970-01-01
  uint16_t hours[24];
};
// The local day number and hour of a Unix time, at tzOffsetMin minutes from UTC.
int32_t localDay(int64_t epoch, int tzOffsetMin);
int localHour(int64_t epoch, int tzOffsetMin);
// "2026-12-09" for a day number.
void formatDay(int32_t day, char* out, size_t n);
// Adds n steps to (day, hour): a new day goes after the others (the oldest is dropped
// when kStepDays are kept); an older day that is still kept gets them too; older ones
// are dropped. Hours saturate at 65535.
void addSteps(StepDay* days, size_t& count, int32_t day, int hour, uint32_t n);
uint32_t dayTotal(const StepDay& d);
// The steps since the last reading: the counter only grows, except when the sensor was
// reset (then everything it says is new).
uint32_t stepDelta(uint32_t last, uint32_t now);
// 12345 -> "12,345".
void formatThousands(uint32_t v, char* out, size_t n);

// ---- Cameras ------------------------------------------------------------------

// Decodes base64 (RFC 4648, with or without '=' padding) into out. Returns the number
// of bytes, or -1 on a character that isn't base64 or if out is too small.
long base64Decode(const char* in, size_t inLen, uint8_t* out, size_t outMax);

// Cameras list: rows of kCamRowH px from the top of the list, kCamVisible at once.
// Each row: the name, then the picture on the left and a Refresh button on the right.
constexpr int kCamRowH = 97;
constexpr size_t kCamVisible = 2;
constexpr int kThumbW = 112, kThumbH = 63;  // 16:9
constexpr int kCamPicX = 4, kCamPicTop = 30;  // the picture, from the row's top
constexpr int kCamBtnX = 124;                 // the Refresh button: x 124-232, beside the picture
enum class CamHit { None, Open, Refresh };
// What a tap at x, yInRow (from the row's top) does.
CamHit cameraRowHit(int x, int yInRow);

// One camera full screen (240x240): a back button top left, Refresh bottom right.
constexpr int kFullSide = 240;
constexpr int kCamBackW = 64, kCamBackH = 56;
constexpr int kCamRefreshX = 128, kCamRefreshY = 188;  // the Refresh button: bottom right
enum class CamViewHit { None, Back, Refresh };
CamViewHit cameraViewHit(int x, int y);

}  // namespace vw

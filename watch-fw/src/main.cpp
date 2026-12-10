// Venture Watch minimal firmware stub (T15): a NimBLE GATT server that speaks
// protocol v1 (docs/protocol.md) on the LilyGO T-Watch 2020 V3. A test stub,
// not the Phase 2 firmware: a few screens and an app drawer, the side button, touch
// and a serial console.
//
// Serial (115200 baud): every reassembled message is logged as "RX <json>" and
// every sent one as "TX <json>". Commands, each followed by Enter:
//   t  send "cmd toggle" for the first light (same as a side-button press)
//   s  dump the screen as base64 RGB332 (scripts/watch-screenshot.py)
//   i  print status        h  help
//   c  battery drain per state (AXP202 charge counter)   C  reset it
//   u/v  swipe up/down      p  tap the selected item   w  swipe sideways
#include <Arduino.h>
#include <AccelerometerDrv.hpp>
#include <ArduinoJson.h>
#include <NimBLEDevice.h>
#include <Preferences.h>
#include <TFT_eSPI.h>
#include <TJpg_Decoder.h>
#include <Wire.h>
#include <axp20x.h>
#include <esp_system.h>

#include "demo_jpeg.h"
#include "proto.h"

namespace {

constexpr const char* kFwVersion = "0.1.0";
constexpr const char* kServiceUuid = "a21117bd-efce-4b9b-a732-12914049b42f";
constexpr const char* kRxUuid = "a21117be-efce-4b9b-a732-12914049b42f";
constexpr const char* kTxUuid = "a21117bf-efce-4b9b-a732-12914049b42f";
constexpr const char* kInfoUuid = "a21117c0-efce-4b9b-a732-12914049b42f";
constexpr uint16_t kPreferredMtu = 247;

constexpr int kPinMotor = 4;     // twatch2020_v3.h MOTOR_PIN
constexpr int kPinAxpIrq = 35;   // twatch2020_v3.h AXP202_INT (active low)
constexpr int kPinI2cSda = 21;   // SEN_SDA
constexpr int kPinI2cScl = 22;   // SEN_SCL
// Touch panel (FT6336, I2C 0x38) on its own bus: twatch2020_v3.h TOUCH_*.
constexpr int kPinTouchSda = 23;
constexpr int kPinTouchScl = 32;
constexpr int kPinTouchRst = 14;
constexpr uint8_t kTouchAddr = 0x38;

constexpr uint32_t kAckTimeoutMs = 2000;
constexpr uint8_t kMaxAttempts = 4;  // first send + 3 retries
constexpr uint32_t kCmdMinGapMs = 300;
constexpr size_t kMaxEntities = 8;
constexpr size_t kMaxNotifs = 5;

// Error codes (§5).
constexpr const char* kErrUnknownType = "unknown_type";
constexpr const char* kErrBadField = "bad_field";

// Screen colors: white and yellow on black (tickets: watch UI rules).
constexpr uint16_t kBlack = TFT_BLACK;
constexpr uint16_t kWhite = TFT_WHITE;
constexpr uint16_t kYellow = TFT_YELLOW;
constexpr uint16_t kGrey = 0xBDF7;  // light grey for dividers only

TFT_eSPI tft;
TFT_eSprite screen(&tft);
AXP20X_Class axp;
bool axpOk = false;

NimBLEServer* server = nullptr;
NimBLECharacteristic* txChr = nullptr;
NimBLECharacteristic* infoChr = nullptr;

// ---- Events from the NimBLE task to loop() ---------------------------------

enum class EvType : uint8_t { Frame, Connect, Disconnect, Mtu, Reason, ConnUpdate };
struct Event {
  EvType type;
  uint16_t conn;
  uint16_t len;  // frame length, the MTU (Mtu), the disconnect reason (Reason) or the status (ConnUpdate)
  uint8_t data[256];
};
QueueHandle_t events;

void postEvent(EvType type, uint16_t conn, const uint8_t* data = nullptr, size_t len = 0) {
  Event e;
  e.type = type;
  e.conn = conn;
  e.len = static_cast<uint16_t>(len > sizeof(e.data) && data ? sizeof(e.data) : len);
  if (data && e.len) memcpy(e.data, data, e.len);
  xQueueSend(events, &e, pdMS_TO_TICKS(50));
}

class ServerCallbacks : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer*, ble_gap_conn_desc* desc) override {
    postEvent(EvType::Connect, desc->conn_handle);
  }
  void onDisconnect(NimBLEServer*, ble_gap_conn_desc* desc) override {
    postEvent(EvType::Disconnect, desc->conn_handle);
  }
  void onMTUChange(uint16_t mtu, ble_gap_conn_desc* desc) override {
    postEvent(EvType::Mtu, desc->conn_handle, nullptr, mtu);
  }
};

// Extra GAP listener: NimBLE-Arduino 1.4 doesn't pass the disconnect reason
// to NimBLEServerCallbacks, and it tells a radio problem from a hang-up
// (0x208 supervision timeout, 0x213 the phone disconnected). It also reports
// link settings updates, so loop() can log what the phone granted.
int gapListener(ble_gap_event* event, void*) {
  if (event->type == BLE_GAP_EVENT_DISCONNECT) {
    postEvent(EvType::Reason, event->disconnect.conn.conn_handle, nullptr,
              static_cast<size_t>(event->disconnect.reason));
  } else if (event->type == BLE_GAP_EVENT_CONN_UPDATE) {
    postEvent(EvType::ConnUpdate, event->conn_update.conn_handle, nullptr,
              static_cast<size_t>(event->conn_update.status));
  }
  return 0;
}

class RxCallbacks : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* chr, ble_gap_conn_desc* desc) override {
    NimBLEAttValue v = chr->getValue();
    postEvent(EvType::Frame, desc->conn_handle, v.data(), v.length());
  }
};

// ---- State (only touched from loop()) ---------------------------------------

char deviceName[24];
bool connected = false;
uint16_t connHandle = 0;
uint16_t mtu = vw::kMinMtu;
bool phoneHello = false;
uint16_t nextId = 0;
vw::FrameDecoder decoder;
vw::IdMemory seen;

// BLE link settings follow the lock state. Unlocked: 15-30 ms, no latency (fast
// commands). Locked: the watch may skip up to 9 connection events, so the phone's
// messages wait at most (9 + 1) x 50 ms = 0.5 s, while the radio wakes far less.
// The watch sends nothing while locked, and unlocking switches back at once.
// Units: interval 1.25 ms, timeout 10 ms; timeout > (1 + latency) x max interval x 2.
struct LinkParams {
  uint16_t itvlMin, itvlMax, latency, timeout;
};
constexpr LinkParams kLinkFast{12, 24, 0, 400};  // 15-30 ms, no latency, 4 s
constexpr LinkParams kLinkSlow{24, 40, 9, 600};  // 30-50 ms, may skip 9 events, 6 s
constexpr uint32_t kLinkSettleMs = 10000;        // stay fast after connecting (first sync)
constexpr uint8_t kLinkMaxTries = 3;
bool linkWantSlow = false;
uint8_t linkTries = 0;
uint32_t linkSettleAt = 0;  // 0: not settling
uint32_t linkRetryAt = 0;   // 0: no retry pending

// Advertising: NimBLE's default 30-60 ms for 30 s after boot or a disconnect, then
// 0.5-1 s. The phone's reconnect backoff grows to 60 s anyway, so slow advertising
// adds at most ~1 s to a reconnect. Units: 0.625 ms.
constexpr uint16_t kAdvFastMin = 48, kAdvFastMax = 96;     // 30-60 ms
constexpr uint16_t kAdvSlowMin = 800, kAdvSlowMax = 1600;  // 0.5-1 s
constexpr uint32_t kAdvFastForMs = 30000;
uint32_t advSlowAt = 0;  // 0: nothing scheduled

void setAdvRate(bool slow) {
  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  adv->setMinInterval(slow ? kAdvSlowMin : kAdvFastMin);
  adv->setMaxInterval(slow ? kAdvSlowMax : kAdvFastMax);
}

void scheduleSlowAdv() {
  advSlowAt = millis() + kAdvFastForMs;
  if (advSlowAt == 0) advSlowAt = 1;
}

struct Pending {
  bool used = false;
  uint16_t id = 0;
  uint8_t attempts = 0;
  uint32_t sentAt = 0;
  bool isCmd = false;
  String json;
};
Pending pending[4];

// Venture screen: a two-line header (time, newest notification), then a list
// of kListRows controls, kRowH px each. A tap on a row toggles that control.
constexpr int kListTop = 60;
constexpr int kVentureHeaderH = 30;  // the time row; the menu button is at its left
constexpr int kVentureTimeX = 42;
constexpr int kRowH = 60;
constexpr size_t kListRows = 3;

struct Entity {
  char eid[64];
  char name[20];
  vw::Kind kind;
  char st[12];  // locks: locked, unlocked, jammed, ... ("" when not sent)
  bool dim;
  bool ct, rgb;  // lights: warm/cool white, full color (docs/protocol.md "entities")
  bool known;  // a state has arrived
  bool on;
  int bri;     // -1 when not sent
};
Entity entities[kMaxEntities];
size_t entityCount = 0;
size_t sel = 0;      // the item the button acts on; a long press moves to the next one
size_t listTop = 0;  // the first item shown in the list

// Scrolls the list just enough to show the selected item.
void keepSelVisible() {
  if (entityCount == 0) {
    sel = listTop = 0;
    return;
  }
  if (sel >= entityCount) sel = 0;
  if (sel < listTop) listTop = sel;
  if (sel >= listTop + kListRows) listTop = sel + 1 - kListRows;
  if (listTop + kListRows > entityCount) listTop = entityCount > kListRows ? entityCount - kListRows : 0;
}

// Unlocking needs a second press within kConfirmMs (docs/protocol.md "cmd").
constexpr uint32_t kConfirmMs = 5000;
int confirmIdx = -1;
uint32_t confirmUntil = 0;

enum class CmdUi { None, Sending, NotSent };
CmdUi cmdUi = CmdUi::None;
char cmdErr[24] = "";
uint32_t lastCmdAt = 0;

struct Notif {
  uint32_t seq;  // arrival number on this watch, so a screen can follow one notification
  char title[130];
  char body[650];
  char tag[40];
  uint8_t prio;
  int64_t ts;
};
Notif notifs[kMaxNotifs];  // [0] is the newest
size_t notifCount = 0;
uint32_t nextNotifSeq = 1;

// Weather for the clock screen (docs/protocol.md "weather"); cleared by an empty cond.
constexpr int kNoTemp = -999;
constexpr size_t kMaxWeatherDays = 7;
constexpr size_t kMaxHours = 24;
struct WeatherDay {
  char d[8];
  char cond[16];
  int hi, lo;
  int pop;  // chance of rain or snow, %; -1 when not sent
};
bool weatherKnown = false;
char weatherCond[16] = "";
int weatherTemp = kNoTemp;
WeatherDay weatherDays[kMaxWeatherDays];
size_t weatherDayCount = 0;
// Hourly forecast per day of weatherDays (docs/protocol.md "hourly").
struct WeatherHour {
  int8_t h;
  int8_t pop;  // -1 when not sent
  int16_t temp;
  char cond[16];
};
WeatherHour weatherHours[kMaxWeatherDays][kMaxHours];
uint8_t weatherHourCount[kMaxWeatherDays] = {};

bool timeKnown = false;
int64_t epochAtSet = 0;
int32_t tzOffsetMin = 0;
uint32_t millisAtSet = 0;
int64_t lastSyncEpoch = -1;  // when the phone was last connected (for "possibly out of date")

bool dirty = true;
int lastDrawnMinute = -1;
int lastDrawnBattery = -2;  // the battery percent on screen (-1: none shown)

// Apps in the drawer: the clock (the default), the Venture screen (newest notification
// and the controls), the 7-day weather and the notification list. Each app's screens
// have a menu button top left; the screens they open (a light, a day's hours, one
// notification) have a back arrow instead.
enum class Screen { Clock, Venture, Light, Weather, Hours, Notifs, Notif, Cameras, Camera, Find, Music, Queue, Steps, Tv, Player, Bright };
bool drawerOpen = false;
struct App {
  const char* name;
  Screen screen;
};
const App kApps[] = {
    {"Clock", Screen::Clock},     {"Controls", Screen::Venture}, {"Weather", Screen::Weather},
    {"Steps", Screen::Steps},     {"Music", Screen::Music},      {"TV", Screen::Tv},
    {"Cameras", Screen::Cameras}, {"Alerts", Screen::Notifs},    {"Find phone", Screen::Find},
};
constexpr size_t kAppCount = sizeof(kApps) / sizeof(kApps[0]);

// Lists below a header: rows of kListRowH px from kListAreaTop, kListVisible at once.
constexpr int kListAreaTop = vw::kHeaderH + 2;
constexpr int kListRowH = 48;
constexpr size_t kListVisible = 4;
size_t weatherFirst = 0;  // first day shown on the Weather screen
size_t hoursDay = 0;      // the day on the Hours screen
size_t hoursFirst = 0;
size_t notifsFirst = 0;
// Notification screen: which one (by seq), the first text line shown, and where back goes.
constexpr int kNotifLineH = 26;
constexpr size_t kNotifVisible = 7;
uint32_t notifOpenSeq = 0;

// Find phone (docs/protocol.md "find"): what the phone said last, and a request in flight.
enum class FindUi : uint8_t { Idle, Asking, Stopping, Ringing, Failed };
FindUi findUi = FindUi::Idle;
uint16_t findId = 0;
bool findAsked = false;  // findId is waiting for its ack
char findErr[24] = "";

// Cameras (docs/protocol.md "cameras", "snap", "img"). Pictures are RGB565 in PSRAM:
// a small one per camera for the list, and one full-screen picture. The watch asks
// for one picture at a time (snap) and the phone sends it as base64 JPEG parts.
constexpr size_t kMaxCameras = 12;
constexpr size_t kJpgMax = 24 * 2250;          // 24 parts of 3000 base64 characters
constexpr uint32_t kSnapTimeoutMs = 20000;     // no picture by then: "Failed"
constexpr int64_t kThumbStaleS = 5 * 60;        // the list fetches older pictures again
enum class PicState : uint8_t { Idle, Wanted, Loading, Failed, NoPhone };
struct Picture {
  uint16_t* px = nullptr;  // w x h RGB565, allocated with the first picture
  bool has = false;
  int64_t ts = 0;          // when the phone fetched it
  PicState state = PicState::Idle;
};
struct Camera {
  char eid[64];
  char name[24];
  Picture thumb;
};
bool camerasOk = false;  // PSRAM for the pictures was found
Camera cams[kMaxCameras];
size_t camCount = 0;
size_t camFirst = 0;  // first row on the Cameras screen
size_t camOpen = 0;   // the camera on the full screen
Picture full;
char fullEid[64] = "";
// The request in flight: its id (for a refusing ack), camera and size.
bool snapBusy = false;
uint16_t snapId = 0;
uint32_t snapAt = 0;
char snapEid[64] = "";
int snapW = 0, snapH = 0;  // the size asked for: list, full screen or album art
// The picture being received.
uint8_t* jpg = nullptr;
size_t jpgLen = 0;
char rxEid[64] = "";
int rxW = 0, rxH = 0, rxParts = 0, rxNext = 0;
int64_t rxTs = 0;
uint16_t* decodeTo = nullptr;  // TJpgDec writes blocks here (decodeW x decodeH)
int decodeW = 0, decodeH = 0;
// Music (docs/protocol.md "media"): what plays on the phone, as it said last. The
// position moves on by itself while playing (pos at posAt, watch millis).
struct MediaNow {
  bool known = false;  // a "media" since the link came up
  bool active = false;
  bool access = true;
  bool playing = false;
  bool muted = false;
  int vol = 0;
  int64_t pos = -1, dur = -1;
  uint32_t posAt = 0;
  char title[64] = "";
  char artist[44] = "";
  char app[24] = "";
  char art[20] = "";  // the phone's key of the album art; "" without art
};
MediaNow media;
const char* const kArtEid = "media";
Picture art;           // 96x96, asked for as a picture of kArtEid
char artKey[20] = "";  // the key of the art in `art` (or being fetched)
bool musicVolume = false;  // the bottom row shows volume buttons
int musicPressed = -1;     // a button drawn pressed until musicPressedUntil
uint32_t musicPressedUntil = 0;
uint16_t mediaCmdId = 0;
bool mediaAsked = false;
char mediaOp[12] = "";  // the button waiting for its ack
char mediaErr[24] = "";  // shown for a moment after a button that was not done
uint32_t mediaErrUntil = 0;
uint32_t musicDrawnSecond = 0;
// The queue (docs/protocol.md "queue"): asked for each time the Queue screen opens.
constexpr size_t kMaxQueue = 20;
struct QueueItem {
  int64_t qid;
  char title[44];
  char artist[32];
};
QueueItem queueItems[kMaxQueue];
size_t queueCount = 0;
int64_t queueCur = -1;  // the song playing now; -1: not in the list
size_t queueFirst = 0;
enum class QueueUi : uint8_t { Idle, Loading, Ready, Failed };
QueueUi queueUi = QueueUi::Idle;
char queueErr[24] = "";

// TV (docs/protocol.md "players"): media players in Home Assistant, as the phone said last.
// Positions move on by themselves while playing, as in Music.
constexpr size_t kMaxPlayers = 4;
struct Player {
  char eid[64];
  char name[24];
  char st[14];  // Home Assistant's state: playing, paused, idle, on, off, standby, ...
  char app[24];
  char title[64];
  char sub[44];   // artist, or series and episode
  int64_t pos, dur;
  uint32_t posAt;
  int vol;  // -1: unknown
  bool muted;
  char art[20];  // the phone's key of the picture; "" without one
};
Player players[kMaxPlayers];
size_t playerCount = 0;
bool playersKnown = false;  // a "players" since the link came up
size_t tvFirst = 0;         // first row of the TV list
size_t playerOpen = 0;      // the player on the Player screen
char playerOpenEid[64] = "";
Picture tvArt;              // 96x96 picture of what playerArtEid plays
char tvArtEid[64] = "";
char tvArtKey[20] = "";
bool tvVolume = false;      // the bottom row shows volume buttons
int tvPressed = -1;
uint32_t tvPressedUntil = 0;
bool tvAsked = false;       // tvCmdId waits for its ack
uint16_t tvCmdId = 0;
char tvOp[12] = "";         // the button waiting for its ack
char tvOpEid[64] = "";
char tvPrevSt[14] = "";     // the state before an optimistic play/pause
char tvErr[24] = "";
uint32_t tvErrUntil = 0;

// Brightness (docs/protocol.md "brightness"): the backlight's level, set by the phone (its
// light sensor, or by hand in the app) or by hand on the watch (swipe down on the clock).
// Kept in flash, so the watch starts as it was. A change on the watch goes to the phone
// kBriSendDelayMs after the last tap, so a run of taps is one message.
constexpr uint8_t kBlChannel = 7;
Preferences screenPrefs;
int briPct = 60;
bool briAuto = true;
uint32_t briSendDue = 0;  // a change on the watch waits to be sent (0: none)
bool briUnsent = false;   // changed while the phone was away: sent after its hello
bool briAsked = false;
uint16_t briId = 0;
char briErr[24] = "";
uint32_t tvDrawnSecond = 0;

// Steps (docs/protocol.md "steps"): the BMA423's step counter, read every second, added
// up per local hour for the last 7 days and kept in flash. Each day goes to the phone
// when it changes (today at most once a minute) and all of them after each connect.
SensorBMA423 bma;
Preferences stepPrefs;
bool stepsOk = false;
uint32_t stepCounterLast = 0;
uint32_t stepsUnplaced = 0;  // counted before the phone said what time it is
vw::StepDay stepDays[vw::kStepDays];
size_t stepDayCount = 0;
uint32_t stepGoal = 10000;
bool stepsChanged = false;    // not saved to flash yet
uint32_t stepsSavedAt = 0;
int stepsSavedHour = -1;
struct StepSent {
  int32_t day;
  int32_t total;  // -1: not sent since the link came up
};
StepSent stepSent[vw::kStepDays];
bool stepsAsked = false;
uint16_t stepsAskId = 0;
int32_t stepsAskDay = 0;
int32_t stepsAskTotal = 0;
uint32_t stepsSentAt = 0;
uint32_t stepsRetryAt = 0;
bool stepsUnsupported = false;  // the phone's app doesn't know "steps"
vw::StepDay demoSteps;          // serial D: what the Steps screen shows instead (until restart)
bool demoStepsOn = false;
size_t notifLineFirst = 0;
Screen notifReturn = Screen::Notifs;

// Light detail screen (a long press on a light): the light and what is waiting to be
// sent. Brightness taps only change the target; it is sent kBriSendDelayMs after
// the last tap, so a run of taps becomes one command.
constexpr uint32_t kBriSendDelayMs = 400;
char detailEid[64] = "";
int detailBri = -1;  // the target while waiting to send, else -1
uint32_t detailBriDue = 0;
const char* detailColor = nullptr;  // a color waiting for the 300 ms command gap
bool touchLongFired = false;
Screen currentScreen = Screen::Clock;
bool unseenNotification = false;  // arrived since the Venture screen was last shown
int clockNewTop = 240;            // where the clock's "New: ..." line starts (240: not shown)
constexpr int kClockWeatherTop = 120;  // the clock's weather area starts here

// Side button: a press waits kDoublePressMs for a second one. Two presses switch
// screens; a single press toggles the selected item (a locked lock asks first);
// a long press (AXP202 PEK, about 1.5 s) selects the next item.
constexpr uint32_t kDoublePressMs = 500;
bool pressPending = false;
uint32_t firstPressAt = 0;
void onButtonPress(const char* source);
void onLongPress(const char* source);
void onDetailTap(int x, int y);
void displayOn();
void setLocked(bool lock, const char* source);
void displayOff();
void endPeek();
void onTouchLongPress(int x, int y, const char* source);
void renderVenture();
void onGesture(vw::Gesture g, int x, int y, const char* source);
int touchReg(uint8_t reg);
void drawMenuIcon();
void setDrawer(bool open, const char* why);
void onSnapFailed(const char* why);
void showMediaError(const char* err);
void openQueue(const char* why);
void playQueueItem(size_t i);
void renderQueue();
void onStepsAck(bool ok, const char* err);
uint32_t stepsToday();
void runSteps();
void setupSteps();
void renderSteps();
void showScreen(Screen to, const char* why);
void onMusicButton(int b);
void showTvError(const char* err);
void applyBacklight();
void openPlayer(size_t i, const char* why);
void wantStaleThumbs();

// Touch: polled every kTouchPollMs; a gesture is classified when the finger lifts.
constexpr uint32_t kTouchPollMs = 15;
bool touchOk = false;
bool screenLocked = false;  // long press: screen off, input ignored
// Locked: a double press shows the clock for wakeSeconds (the phone's "settings"
// message sets it), input still locked. peekUntil is 0 when the screen is off.
uint16_t wakeSeconds = 10;
// Unlocked and untouched for autoLockSeconds: lock (0 = never). Phone "settings" lock_s.
uint16_t autoLockSeconds = 10;
uint32_t lastActivity = 0;
inline void markActivity() { lastActivity = millis(); }
uint32_t peekUntil = 0;
Screen screenBeforePeek = Screen::Clock;
bool touchDown = false;
int touchStartX = 0, touchStartY = 0, touchLastX = 0, touchLastY = 0;
uint32_t touchStartAt = 0, lastTouchPoll = 0;

// Vibration: alternating on/off durations in ms, ended by 0.
const uint16_t kVibNormal[] = {250, 0};
const uint16_t kVibUrgent[] = {400, 200, 400, 200, 400, 0};
const uint16_t* vibPattern = nullptr;
size_t vibStep = 0;
uint32_t vibStepAt = 0;

String serialLine;

// ---- Drain measurement: AXP202 charge counter, per state -------------------
// The counter adds up all battery discharge, short radio bursts included, so it
// gives the true average (docs/power.md). Buckets: [screen on][phone connected].
// Intervals with USB plugged in are dropped: the AXP202 then runs the watch from USB.
struct DrainBucket {
  double mAh = 0;
  uint32_t ms = 0;
};
DrainBucket drain[2][2];
uint32_t drainMarkMs = 0;     // 0: no mark yet
uint32_t drainMarkCount = 0;  // discharge count at the mark
bool drainUsbSeen = false;    // USB was plugged in during this interval

bool screenIsOn() { return !screenLocked || peekUntil != 0; }

// Call BEFORE any change to screenLocked, peekUntil or connected, so the
// interval that just ended goes to the state it was spent in.
void drainCheckpoint() {
  if (!axpOk) return;
  uint32_t now = millis();
  if (now == 0) now = 1;
  const uint32_t count = axp.getBattDischargeCoulomb();
  const uint8_t rate = axp.getAdcSamplingRate();  // Hz: 25, 50, 100 or 200
  if (drainMarkMs != 0 && !drainUsbSeen && rate > 0) {
    DrainBucket& b = drain[screenIsOn() ? 1 : 0][connected ? 1 : 0];
    b.mAh += 65536.0 * 0.5 * static_cast<double>(count - drainMarkCount) / 3600.0 / rate;
    b.ms += now - drainMarkMs;
  }
  drainMarkMs = now;
  drainMarkCount = count;
  drainUsbSeen = axp.isVBUSPlug();
}

void drainReset() {
  for (auto& row : drain)
    for (DrainBucket& b : row) b = DrainBucket();
  drainMarkMs = 0;
  drainCheckpoint();  // a fresh mark from now
  Serial.println("EV drain: counters reset");
}

void drainReport() {
  drainCheckpoint();
  Serial.printf("EV drain: cpu %u MHz, adc %u Hz, usb %s\n", static_cast<unsigned>(getCpuFrequencyMhz()),
                axpOk ? static_cast<unsigned>(axp.getAdcSamplingRate()) : 0u,
                axpOk && axp.isVBUSPlug() ? "plugged in" : "out");
  bool any = false;
  for (int on = 0; on < 2; on++) {
    for (int conn = 0; conn < 2; conn++) {
      const DrainBucket& b = drain[on][conn];
      if (b.ms == 0) continue;
      any = true;
      const double h = b.ms / 3600000.0;
      Serial.printf("EV drain screen %s, phone %s: %.2f mAh in %.2f h = %.1f mA\n", on ? "on" : "off",
                    conn ? "connected" : "away", b.mAh, h, b.mAh / h);
    }
  }
  if (!any) Serial.println("EV drain: nothing measured yet (on battery since the last C?)");
  ble_gap_conn_desc d;
  if (connected && ble_gap_conn_find(connHandle, &d) == 0) {
    Serial.printf("EV drain: link interval %.2f ms, latency %u, timeout %u ms\n", d.conn_itvl * 1.25f,
                  d.conn_latency, d.supervision_timeout * 10u);
  }
}

// ---- Helpers ----------------------------------------------------------------

int64_t nowEpoch() {
  if (!timeKnown) return -1;
  return epochAtSet + static_cast<int64_t>((millis() - millisAtSet) / 1000);
}

using vw::toAscii;

int batteryPercent() {
  if (!axpOk || !axp.isBatteryConnect()) return -1;
  int pct = axp.getBattPercentage();
  return (pct < 0 || pct > 100) ? -1 : pct;
}

// Draws the battery as "87%" in the top-right corner (bold 12 pt, yellow at 20% or
// less; the number says it, color is only a hint) and returns its width in pixels,
// 0 if there is no battery reading.
int drawBattery() {
  const int pct = batteryPercent();
  lastDrawnBattery = pct;
  if (pct < 0) return 0;
  char buf[8];
  snprintf(buf, sizeof(buf), "%d%%", pct);
  screen.setFreeFont(&FreeSansBold12pt7b);
  screen.setTextSize(1);
  screen.setTextColor(pct <= 20 ? kYellow : kWhite, kBlack);
  screen.setTextDatum(TR_DATUM);
  screen.drawString(buf, 236, 4);
  screen.setTextDatum(TL_DATUM);
  return screen.textWidth(buf);
}

void updateInfo() {
  char json[64];
  snprintf(json, sizeof(json), "{\"v\":1,\"fw\":\"%s\",\"bat\":%d}", kFwVersion, batteryPercent());
  infoChr->setValue(reinterpret_cast<const uint8_t*>(json), strlen(json));
}

void startVibration(uint8_t prio) {
  if (prio == 0) return;
  vibPattern = prio >= 2 ? kVibUrgent : kVibNormal;
  vibStep = 0;
  vibStepAt = millis();
  digitalWrite(kPinMotor, HIGH);
}

void runVibration() {
  if (!vibPattern) return;
  if (millis() - vibStepAt < vibPattern[vibStep]) return;
  vibStep++;
  vibStepAt = millis();
  if (vibPattern[vibStep] == 0) {
    vibPattern = nullptr;
    digitalWrite(kPinMotor, LOW);
    return;
  }
  digitalWrite(kPinMotor, (vibStep % 2 == 0) ? HIGH : LOW);
}

// ---- Sending ----------------------------------------------------------------

void sendJson(const String& json) {
  if (!connected) return;
  const uint16_t peerMtu = server->getPeerMTU(connHandle);
  if (peerMtu >= vw::kMinMtu) mtu = peerMtu;
  Serial.printf("TX %s\n", json.c_str());
  vw::encodeFrames(json.c_str(), json.length(), mtu, [](const uint8_t* frame, size_t len) {
    txChr->setValue(frame, len);
    txChr->notify();
    delay(4);  // let NimBLE drain its buffers between frames
  });
}

// Sends a message that needs an ack, with the §5 retry policy.
uint16_t sendTracked(JsonDocument& doc, bool isCmd) {
  const uint16_t id = nextId++;
  doc["id"] = id;
  String json;
  serializeJson(doc, json);
  Pending* slot = nullptr;
  for (Pending& p : pending) {
    if (!p.used) {
      slot = &p;
      break;
    }
  }
  if (!slot) slot = &pending[0];  // drop the oldest if all are busy
  slot->used = true;
  slot->id = id;
  slot->attempts = 1;
  slot->sentAt = millis();
  slot->isCmd = isCmd;
  slot->json = json;
  sendJson(json);
  return id;
}

void sendAck(uint16_t ackId, bool ok, const char* err) {
  JsonDocument doc;
  doc["t"] = "ack";
  doc["id"] = nextId++;
  doc["ack"] = ackId;
  doc["ok"] = ok;
  if (!ok && err) doc["err"] = err;
  String json;
  serializeJson(doc, json);
  sendJson(json);
}

void sendHello() {
  JsonDocument doc;
  doc["t"] = "hello";
  doc["v"] = 1;
  doc["name"] = deviceName;
  JsonArray caps = doc["caps"].to<JsonArray>();
  caps.add("notify");
  caps.add("lights");
  caps.add("switches");
  caps.add("locks");
  caps.add("vibrate");
  caps.add("weather");
  caps.add("hourly");
  caps.add("settings");
  if (camerasOk) caps.add("cameras");
  caps.add("find");
  caps.add("media");
  caps.add("players");
  caps.add("brightness");
  if (stepsOk) caps.add("steps");
  sendTracked(doc, false);
}

void requestToggle(const char* source) {
  Serial.printf("EV toggle requested (%s)\n", source);
  if (!connected || !phoneHello) {
    Serial.println("EV cmd not sent: no phone");
    cmdUi = CmdUi::NotSent;
    strlcpy(cmdErr, "no phone", sizeof(cmdErr));
    dirty = true;
    return;
  }
  if (entityCount == 0) {
    Serial.println("EV cmd not sent: no lights yet");
    return;
  }
  if (sel >= entityCount) sel = 0;
  const Entity& e = entities[sel];
  if (vw::pressNeedsConfirm(e.kind, e.known, e.on) && (confirmIdx != static_cast<int>(sel) || millis() > confirmUntil)) {
    confirmIdx = static_cast<int>(sel);
    confirmUntil = millis() + kConfirmMs;
    cmdUi = CmdUi::None;
    Serial.printf("EV %s is locked: press again to unlock\n", e.eid);
    dirty = true;
    return;
  }
  confirmIdx = -1;
  if (millis() - lastCmdAt < kCmdMinGapMs) {  // §4: at most one cmd per 300 ms
    Serial.println("EV cmd not sent: less than 300 ms after the last one");
    return;
  }
  lastCmdAt = millis();
  JsonDocument doc;
  doc["t"] = "cmd";
  doc["eid"] = e.eid;
  if (e.kind == vw::Kind::Lock) {
    // Say what the screen showed instead of "toggle", so a stale state can never
    // turn a press into an unlock: unlock only a lock shown as locked (and only
    // after the second press above); anything else, unknown included, locks.
    doc["op"] = "set";
    doc["on"] = !(e.known && e.on);
  } else {
    doc["op"] = "toggle";
  }
  sendTracked(doc, true);
  cmdUi = CmdUi::Sending;
  dirty = true;
}

void runRetries() {
  for (Pending& p : pending) {
    if (!p.used || millis() - p.sentAt < kAckTimeoutMs) continue;
    if (p.attempts < kMaxAttempts) {
      p.attempts++;
      p.sentAt = millis();
      Serial.printf("EV retry %u of id %u\n", p.attempts - 1, p.id);
      sendJson(p.json);
    } else {
      Serial.printf("EV id %u failed: no ack\n", p.id);
      if (findAsked && p.id == findId) {
        findAsked = false;
        findUi = FindUi::Failed;
        strlcpy(findErr, "no answer", sizeof(findErr));
        dirty = true;
      }
      if (mediaAsked && p.id == mediaCmdId) {
        mediaAsked = false;
        showMediaError("no answer");
      }
      if (tvAsked && p.id == tvCmdId) {
        tvAsked = false;
        showTvError("no answer");
      }
      if (briAsked && p.id == briId) {
        briAsked = false;
        briUnsent = true;  // try again after the next hello
      }
      if (stepsAsked && p.id == stepsAskId) onStepsAck(false, "no answer");
      if (p.isCmd) {
        cmdUi = CmdUi::NotSent;
        strlcpy(cmdErr, "no answer", sizeof(cmdErr));
        dirty = true;
      }
      p.used = false;
    }
  }
}

// ---- Receiving --------------------------------------------------------------

Entity* findEntity(const char* eid) {
  for (size_t i = 0; i < entityCount; i++) {
    if (strcmp(entities[i].eid, eid) == 0) return &entities[i];
  }
  return nullptr;
}

void removeNotifsWithTag(const char* tag) {
  size_t w = 0;
  for (size_t r = 0; r < notifCount; r++) {
    if (strcmp(notifs[r].tag, tag) != 0) {
      if (w != r) notifs[w] = notifs[r];
      w++;
    }
  }
  notifCount = w;
}

// ---- Cameras ------------------------------------------------------------------

Camera* findCamera(const char* eid) {
  for (size_t i = 0; i < camCount; i++) {
    if (strcmp(cams[i].eid, eid) == 0) return &cams[i];
  }
  return nullptr;
}

// Where a picture of eid at w x h goes: a camera's list picture, the full screen, the
// album art, or nowhere.
Picture* pictureFor(const char* eid, int w, int h) {
  if (strcmp(eid, kArtEid) == 0) return w == vw::kArtSide && h == vw::kArtSide ? &art : nullptr;
  if (strncmp(eid, "media_player.", 13) == 0) {
    return w == vw::kArtSide && h == vw::kArtSide && strcmp(eid, tvArtEid) == 0 ? &tvArt : nullptr;
  }
  if (w == vw::kThumbW && h == vw::kThumbH) {
    Camera* c = findCamera(eid);
    return c ? &c->thumb : nullptr;
  }
  if (w == vw::kFullSide && h == vw::kFullSide && strcmp(eid, fullEid) == 0) return &full;
  return nullptr;
}

void endSnap(const char* eid, int w, int h) {
  if (!snapBusy || strcmp(eid, snapEid) != 0 || w != snapW || h != snapH) return;
  snapBusy = false;
}

void onSnapFailed(const char* why) {
  Picture* p = pictureFor(snapEid, snapW, snapH);
  if (p) p->state = PicState::Failed;
  Serial.printf("EV picture of %s failed: %s\n", snapEid, why);
  snapBusy = false;
  dirty = true;
}

// TJpgDec hands over the decoded picture in blocks of RGB565.
bool jpgBlock(int16_t x, int16_t y, uint16_t w, uint16_t h, uint16_t* data) {
  if (!decodeTo) return false;
  for (int r = 0; r < h; r++) {
    const int ty = y + r;
    if (ty < 0 || ty >= decodeH) continue;
    for (int c = 0; c < w; c++) {
      const int tx = x + c;
      if (tx >= 0 && tx < decodeW) decodeTo[ty * decodeW + tx] = data[r * w + c];
    }
  }
  return true;
}

void finishPicture() {
  const uint32_t started = millis();
  endSnap(rxEid, rxW, rxH);
  Picture* p = pictureFor(rxEid, rxW, rxH);
  if (!p) {
    Serial.printf("EV picture of %s %dx%d: not wanted any more\n", rxEid, rxW, rxH);
    return;
  }
  if (!p->px) p->px = static_cast<uint16_t*>(ps_malloc(static_cast<size_t>(rxW) * rxH * 2));
  if (!p->px) {
    p->state = PicState::Failed;
    return;
  }
  decodeTo = p->px;
  decodeW = rxW;
  decodeH = rxH;
  const JRESULT r = TJpgDec.drawJpg(0, 0, jpg, jpgLen);
  decodeTo = nullptr;
  if (r != JDR_OK) {
    Serial.printf("EV picture of %s: JPEG error %d\n", rxEid, static_cast<int>(r));
    p->state = PicState::Failed;
  } else {
    p->has = true;
    p->ts = rxTs;
    p->state = PicState::Idle;
    Serial.printf("EV picture of %s %dx%d: %u bytes, decoded in %u ms\n", rxEid, rxW, rxH,
                  static_cast<unsigned>(jpgLen), static_cast<unsigned>(millis() - started));
  }
  dirty = true;
}

const char* applyImage(JsonDocument& doc) {
  if (!doc["eid"].is<const char*>() || !doc["w"].is<int>() || !doc["h"].is<int>() || !doc["parts"].is<int>()) {
    return kErrBadField;
  }
  const char* eid = doc["eid"];
  const int w = doc["w"], h = doc["h"], parts = doc["parts"];
  const int part = doc["part"] | 0;
  if (w < 16 || w > 240 || h < 16 || h > 240 || parts < 0 || parts > 24) return kErrBadField;
  if (parts == 0) {  // the phone has no picture
    Picture* p = pictureFor(eid, w, h);
    if (p) p->state = PicState::Failed;
    Serial.printf("EV no picture of %s: %s\n", eid, doc["err"] | "failed");
    endSnap(eid, w, h);
    dirty = true;
    return nullptr;
  }
  if (!doc["data"].is<const char*>() || part < 0 || part >= parts || !jpg) return kErrBadField;
  if (part == 0) {
    strlcpy(rxEid, eid, sizeof(rxEid));
    rxW = w;
    rxH = h;
    rxParts = parts;
    rxNext = 0;
    rxTs = doc["ts"] | 0;
    jpgLen = 0;
  } else if (strcmp(rxEid, eid) != 0 || rxW != w || rxH != h || rxParts != parts || part != rxNext) {
    rxParts = 0;  // out of order: drop this picture
    return kErrBadField;
  }
  const char* data = doc["data"];
  const long n = vw::base64Decode(data, strlen(data), jpg + jpgLen, kJpgMax - jpgLen);
  if (n < 0) {
    rxParts = 0;
    return kErrBadField;
  }
  jpgLen += static_cast<size_t>(n);
  rxNext++;
  if (rxNext == rxParts) finishPicture();
  return nullptr;
}

// The full list from the phone; pictures stay with cameras that are still in it.
const char* applyCameras(JsonDocument& doc) {
  JsonArray items = doc["items"];
  if (items.isNull() || items.size() > kMaxCameras) return kErrBadField;
  for (JsonObject item : items) {
    if (!item["eid"].is<const char*>() || !item["name"].is<const char*>()) return kErrBadField;
  }
  static Camera next[kMaxCameras];
  bool kept[kMaxCameras] = {};
  size_t n = 0;
  for (JsonObject item : items) {
    Camera& c = next[n++];
    strlcpy(c.eid, item["eid"], sizeof(c.eid));
    toAscii(item["name"], c.name, sizeof(c.name));
    c.thumb = Picture();
    for (size_t j = 0; j < camCount; j++) {
      if (!kept[j] && strcmp(cams[j].eid, c.eid) == 0) {
        c.thumb = cams[j].thumb;
        kept[j] = true;
        break;
      }
    }
  }
  for (size_t j = 0; j < camCount; j++) {
    if (!kept[j] && cams[j].thumb.px) free(cams[j].thumb.px);
  }
  for (size_t i = 0; i < n; i++) cams[i] = next[i];
  camCount = n;
  Serial.printf("EV cameras: %u\n", static_cast<unsigned>(camCount));
  if (currentScreen == Screen::Camera) {
    Camera* still = findCamera(fullEid);
    if (still) {
      camOpen = static_cast<size_t>(still - cams);
    } else {
      currentScreen = Screen::Cameras;
    }
  }
  if (currentScreen == Screen::Cameras) wantStaleThumbs();
  dirty = true;
  return nullptr;
}

// The full list from the phone. The open player stays open while it is in the list.
const char* applyPlayers(JsonDocument& doc) {
  JsonArray items = doc["items"];
  if (items.isNull() || items.size() > kMaxPlayers) return kErrBadField;
  for (JsonObject it : items) {
    if (!it["eid"].is<const char*>() || !it["name"].is<const char*>() || !it["st"].is<const char*>()) {
      return kErrBadField;
    }
    if (!it["vol"].isNull() && (!it["vol"].is<int>() || it["vol"] < 0 || it["vol"] > 100)) return kErrBadField;
  }
  playerCount = 0;
  const uint32_t now = millis();
  for (JsonObject it : items) {
    Player& p = players[playerCount++];
    strlcpy(p.eid, it["eid"], sizeof(p.eid));
    toAscii(it["name"], p.name, sizeof(p.name));
    strlcpy(p.st, it["st"], sizeof(p.st));
    toAscii(it["app"] | "", p.app, sizeof(p.app));
    toAscii(it["title"] | "", p.title, sizeof(p.title));
    toAscii(it["sub"] | "", p.sub, sizeof(p.sub));
    p.pos = it["pos"].is<int64_t>() ? it["pos"].as<int64_t>() : -1;
    p.dur = it["dur"].is<int64_t>() && it["dur"].as<int64_t>() > 0 ? it["dur"].as<int64_t>() : -1;
    p.posAt = now;
    p.vol = it["vol"] | -1;
    p.muted = it["muted"] | false;
    strlcpy(p.art, it["art"] | "", sizeof(p.art));
  }
  playersKnown = true;
  Serial.printf("EV players: %u\n", static_cast<unsigned>(playerCount));
  if (currentScreen == Screen::Player) {
    bool found = false;
    for (size_t i = 0; i < playerCount; i++) {
      if (strcmp(players[i].eid, playerOpenEid) == 0) {
        playerOpen = i;
        found = true;
      }
    }
    if (!found) currentScreen = Screen::Tv;  // removed on the phone
  }
  dirty = true;
  return nullptr;
}

// Applies one message. Returns nullptr on success or an error code for the ack.
const char* apply(const char* t, JsonDocument& doc) {
  if (strcmp(t, "hello") == 0) {
    if (!doc["v"].is<int>() || !doc["name"].is<const char*>()) return kErrBadField;
    phoneHello = true;
    for (StepSent& e : stepSent) e = {INT32_MIN, -1};  // send every day again
    stepsUnsupported = false;
    dirty = true;
    Serial.printf("EV phone hello: v%d %s\n", doc["v"].as<int>(), doc["name"].as<const char*>());
    return nullptr;
  }
  if (strcmp(t, "notify") == 0) {
    if (!doc["title"].is<const char*>() || !doc["body"].is<const char*>() || !doc["prio"].is<int>() ||
        !doc["ts"].is<int64_t>()) {
      return kErrBadField;
    }
    const int prio = doc["prio"];
    if (prio < 0 || prio > 2) return kErrBadField;
    const char* tag = doc["tag"] | "";
    if (*tag) removeNotifsWithTag(tag);  // same tag replaces
    if (notifCount == kMaxNotifs) notifCount--;
    memmove(&notifs[1], &notifs[0], notifCount * sizeof(Notif));
    Notif& n = notifs[0];
    n.seq = nextNotifSeq++;
    toAscii(doc["title"], n.title, sizeof(n.title));
    toAscii(doc["body"], n.body, sizeof(n.body));
    strlcpy(n.tag, tag, sizeof(n.tag));
    n.prio = static_cast<uint8_t>(prio);
    n.ts = doc["ts"];
    notifCount++;
    if (currentScreen != Screen::Venture && currentScreen != Screen::Notifs) unseenNotification = true;
    startVibration(n.prio);
    dirty = true;
    return nullptr;
  }
  if (strcmp(t, "notify_clear") == 0) {
    if (!doc["tag"].is<const char*>()) return kErrBadField;
    removeNotifsWithTag(doc["tag"]);
    dirty = true;
    return nullptr;
  }
  if (strcmp(t, "entities") == 0) {
    JsonArray items = doc["items"];
    if (items.isNull() || items.size() > kMaxEntities) return kErrBadField;
    for (JsonObject item : items) {
      if (!item["eid"].is<const char*>() || !item["name"].is<const char*>() || !item["kind"].is<const char*>() ||
          !item["dim"].is<bool>()) {
        return kErrBadField;
      }
    }
    entityCount = 0;
    for (JsonObject item : items) {
      const vw::Kind kind = vw::kindFromString(item["kind"]);
      if (kind == vw::Kind::Unknown) continue;  // skip kinds we don't know
      Entity& e = entities[entityCount++];
      e.kind = kind;
      e.st[0] = '\0';
      strlcpy(e.eid, item["eid"], sizeof(e.eid));
      toAscii(item["name"], e.name, sizeof(e.name));
      e.dim = item["dim"];
      e.ct = item["ct"] | false;
      e.rgb = item["rgb"] | false;
      e.known = false;
      e.on = false;
      e.bri = -1;
    }
    if (sel >= entityCount) sel = 0;
    confirmIdx = -1;
    if (currentScreen == Screen::Light) {
      Entity* still = findEntity(detailEid);
      if (still) {
        sel = static_cast<size_t>(still - entities);
      } else {
        currentScreen = Screen::Venture;  // the light was removed on the phone
      }
    }
    dirty = true;
    return nullptr;
  }
  if (strcmp(t, "state") == 0) {
    if (!doc["eid"].is<const char*>() || !doc["on"].is<bool>()) return kErrBadField;
    if (!doc["bri"].isNull() && (!doc["bri"].is<int>() || doc["bri"] < 0 || doc["bri"] > 100)) return kErrBadField;
    if (!doc["st"].isNull() && !doc["st"].is<const char*>()) return kErrBadField;
    Entity* e = findEntity(doc["eid"]);
    if (!e) return nullptr;  // §4: unknown eid in state is acked ok and ignored
    e->known = true;
    e->on = doc["on"];
    e->bri = doc["bri"] | -1;
    strlcpy(e->st, doc["st"] | "", sizeof(e->st));
    if (e == &entities[sel] && cmdUi == CmdUi::Sending) cmdUi = CmdUi::None;
    if (confirmIdx >= 0 && e == &entities[confirmIdx] && !e->on) confirmIdx = -1;  // no longer locked
    dirty = true;
    return nullptr;
  }
  if (strcmp(t, "weather") == 0) {
    if (!doc["cond"].is<const char*>()) return kErrBadField;
    if (!doc["temp"].isNull() && !doc["temp"].is<int>()) return kErrBadField;
    JsonArray days = doc["days"];
    for (JsonObject day : days) {
      if (!day["d"].is<const char*>() || !day["cond"].is<const char*>()) return kErrBadField;
    }
    toAscii(doc["cond"], weatherCond, sizeof(weatherCond));
    weatherKnown = weatherCond[0] != '\0';
    weatherTemp = doc["temp"] | kNoTemp;
    weatherDayCount = 0;
    for (JsonObject day : days) {
      if (weatherDayCount == kMaxWeatherDays) break;
      WeatherDay& w = weatherDays[weatherDayCount++];
      toAscii(day["d"], w.d, sizeof(w.d));
      toAscii(day["cond"], w.cond, sizeof(w.cond));
      w.hi = day["hi"] | kNoTemp;
      w.lo = day["lo"] | kNoTemp;
      w.pop = day["pop"] | -1;
    }
    for (size_t i = weatherDayCount; i < kMaxWeatherDays; i++) weatherHourCount[i] = 0;  // days gone
    Serial.printf("EV weather: %s %d, %u days\n", weatherKnown ? weatherCond : "(cleared)", weatherTemp,
                  static_cast<unsigned>(weatherDayCount));
    dirty = true;
    return nullptr;
  }
  if (strcmp(t, "find") == 0) {
    if (!doc["on"].is<bool>()) return kErrBadField;
    const bool on = doc["on"];
    findUi = on ? FindUi::Ringing : FindUi::Idle;
    Serial.printf("EV phone %s\n", on ? "is ringing" : "stopped ringing");
    dirty = true;
    return nullptr;
  }
  if (strcmp(t, "media") == 0) {
    if (!doc["active"].is<bool>()) return kErrBadField;
    if (!doc["vol"].isNull() && (!doc["vol"].is<int>() || doc["vol"] < 0 || doc["vol"] > 100)) return kErrBadField;
    media.known = true;
    media.active = doc["active"];
    media.access = doc["access"] | true;
    media.playing = doc["playing"] | false;
    media.muted = doc["muted"] | false;
    media.vol = doc["vol"] | 0;
    media.pos = doc["pos"].is<int64_t>() ? doc["pos"].as<int64_t>() : -1;
    media.dur = doc["dur"].is<int64_t>() && doc["dur"].as<int64_t>() > 0 ? doc["dur"].as<int64_t>() : -1;
    media.posAt = millis();
    toAscii(doc["title"] | "", media.title, sizeof(media.title));
    toAscii(doc["artist"] | "", media.artist, sizeof(media.artist));
    toAscii(doc["app"] | "", media.app, sizeof(media.app));
    strlcpy(media.art, doc["art"] | "", sizeof(media.art));
    Serial.printf("EV media: %s%s, vol %d%s\n", media.active ? (media.playing ? "playing " : "paused ") : "nothing playing",
                  media.active ? media.title : "", media.vol, media.muted ? " muted" : "");
    dirty = true;
    return nullptr;
  }
  if (strcmp(t, "players") == 0) return applyPlayers(doc);
  if (strcmp(t, "brightness") == 0) {
    if (!doc["pct"].is<int>() || doc["pct"] < 1 || doc["pct"] > 100 || !doc["auto"].is<bool>()) return kErrBadField;
    if (briSendDue || briUnsent || briAsked) return nullptr;  // the user's own change is on its way: it wins
    const int pct = doc["pct"];
    const bool autoNow = doc["auto"];
    if (autoNow != briAuto) screenPrefs.putBool("auto", autoNow);
    if (pct != briPct) screenPrefs.putUChar("pct", static_cast<uint8_t>(pct));
    briAuto = autoNow;
    briPct = pct;
    briErr[0] = '\0';
    applyBacklight();
    Serial.printf("EV brightness %d%%%s\n", briPct, briAuto ? " (auto)" : "");
    if (currentScreen == Screen::Bright) dirty = true;
    return nullptr;
  }
  if (strcmp(t, "queue") == 0) {
    JsonArray items = doc["items"];
    if (items.isNull() || items.size() > kMaxQueue) return kErrBadField;
    for (JsonObject it : items) {
      if (!it["qid"].is<int64_t>() || !it["title"].is<const char*>()) return kErrBadField;
    }
    queueCount = 0;
    queueCur = doc["cur"].is<int64_t>() ? doc["cur"].as<int64_t>() : -1;
    size_t curAt = 0;
    for (JsonObject it : items) {
      QueueItem& q = queueItems[queueCount];
      q.qid = it["qid"].as<int64_t>();
      toAscii(it["title"], q.title, sizeof(q.title));
      toAscii(it["artist"] | "", q.artist, sizeof(q.artist));
      if (q.qid == queueCur) curAt = queueCount;
      queueCount++;
    }
    // The song playing now second from the top, so the one before it shows too.
    queueFirst = vw::scrollList(curAt > 0 ? curAt - 1 : 0, queueCount, kListVisible, 0);
    queueUi = QueueUi::Ready;
    Serial.printf("EV queue: %u songs\n", static_cast<unsigned>(queueCount));
    dirty = true;
    return nullptr;
  }
  if (strcmp(t, "cameras") == 0) return applyCameras(doc);
  if (strcmp(t, "img") == 0) return applyImage(doc);
  if (strcmp(t, "hourly") == 0) {
    if (!doc["day"].is<int>() || doc["day"] < 0 || doc["day"] >= static_cast<int>(kMaxWeatherDays)) return kErrBadField;
    JsonArray hours = doc["hours"];
    if (!hours.isNull() && hours.size() > kMaxHours) return kErrBadField;
    for (JsonObject hr : hours) {
      if (!hr["h"].is<int>() || hr["h"] < 0 || hr["h"] > 23 || !hr["cond"].is<const char*>()) return kErrBadField;
      if (!hr["temp"].isNull() && !hr["temp"].is<int>()) return kErrBadField;
      if (!hr["pop"].isNull() && (!hr["pop"].is<int>() || hr["pop"] < 0 || hr["pop"] > 100)) return kErrBadField;
    }
    const size_t day = doc["day"].as<size_t>();
    uint8_t n = 0;
    for (JsonObject hr : hours) {
      WeatherHour& w = weatherHours[day][n++];
      w.h = static_cast<int8_t>(hr["h"].as<int>());
      w.temp = static_cast<int16_t>(hr["temp"] | kNoTemp);
      w.pop = static_cast<int8_t>(hr["pop"] | -1);
      toAscii(hr["cond"], w.cond, sizeof(w.cond));
    }
    weatherHourCount[day] = n;
    Serial.printf("EV hourly: day %u, %u hours\n", static_cast<unsigned>(day), n);
    dirty = true;
    return nullptr;
  }
  if (strcmp(t, "settings") == 0) {
    if (!doc["wake_s"].is<int>() || doc["wake_s"] < 1 || doc["wake_s"] > 120) return kErrBadField;
    if (!doc["lock_s"].isNull() && (!doc["lock_s"].is<int>() || doc["lock_s"] < 0 || doc["lock_s"] > 600)) {
      return kErrBadField;
    }
    if (!doc["step_goal"].isNull() &&
        (!doc["step_goal"].is<int>() || doc["step_goal"] < 100 || doc["step_goal"] > 100000)) {
      return kErrBadField;
    }
    if (!doc["step_goal"].isNull() && doc["step_goal"].as<uint32_t>() != stepGoal) {
      stepGoal = doc["step_goal"].as<uint32_t>();
      stepPrefs.putUInt("goal", stepGoal);
    }
    wakeSeconds = doc["wake_s"].as<uint16_t>();
    if (!doc["lock_s"].isNull()) autoLockSeconds = doc["lock_s"].as<uint16_t>();
    markActivity();  // a new timeout counts from now
    Serial.printf("EV settings: wake %u s, auto-lock %u s\n", wakeSeconds, autoLockSeconds);
    return nullptr;
  }
  if (strcmp(t, "time") == 0) {
    if (!doc["epoch"].is<int64_t>() || !doc["tz_offset_min"].is<int>()) return kErrBadField;
    epochAtSet = doc["epoch"];
    tzOffsetMin = doc["tz_offset_min"];
    millisAtSet = millis();
    timeKnown = true;
    dirty = true;
    return nullptr;
  }
  return kErrUnknownType;
}

void handleAck(JsonDocument& doc) {
  if (!doc["ack"].is<int>()) return;
  const uint16_t ackId = doc["ack"];
  const bool ok = doc["ok"] | false;
  for (Pending& p : pending) {
    if (!p.used || p.id != ackId) continue;
    p.used = false;
    if (!ok && snapBusy && p.id == snapId) onSnapFailed(doc["err"] | "failed");
    if (stepsAsked && p.id == stepsAskId) onStepsAck(ok, doc["err"] | "failed");
    if (mediaAsked && p.id == mediaCmdId) {
      mediaAsked = false;
      if (ok) {
        mediaOp[0] = '\0';
      } else {
        showMediaError(doc["err"] | "failed");
      }
    }
    if (briAsked && p.id == briId) {
      briAsked = false;
      if (!ok) {
        const char* err = doc["err"] | "failed";
        strlcpy(briErr, strcmp(err, "unknown_type") == 0 ? "update the app" : err, sizeof(briErr));
        dirty = true;
      }
    }
    if (tvAsked && p.id == tvCmdId) {
      tvAsked = false;
      if (ok) {
        tvOp[0] = '\0';
      } else {
        showTvError(doc["err"] | "failed");
      }
    }
    if (findAsked && p.id == findId) {
      findAsked = false;
      if (!ok) {
        findUi = FindUi::Failed;
        strlcpy(findErr, doc["err"] | "failed", sizeof(findErr));
      } else if (findUi == FindUi::Asking) {
        findUi = FindUi::Ringing;  // the phone's own "find" confirms it
      } else if (findUi == FindUi::Stopping) {
        findUi = FindUi::Idle;
      }
      dirty = true;
    }
    if (p.isCmd && !ok) {
      cmdUi = CmdUi::NotSent;
      strlcpy(cmdErr, doc["err"] | "failed", sizeof(cmdErr));
      dirty = true;
    }
  }
}

void handleMessage(const char* msg, size_t len) {
  Serial.print("RX ");
  Serial.write(reinterpret_cast<const uint8_t*>(msg), len);
  Serial.println();

  JsonDocument doc;
  if (deserializeJson(doc, msg, len) || !doc.is<JsonObject>()) {
    Serial.println("EV bad_json: not acked (no id)");
    return;
  }
  if (!doc["id"].is<int>() || doc["id"] < 0 || doc["id"] > 65535) {
    Serial.println("EV no valid id: not acked");
    return;
  }
  const uint16_t id = doc["id"];
  const char* t = doc["t"] | "";

  if (strcmp(t, "ack") == 0) return handleAck(doc);
  if (strcmp(t, "pong") == 0) return;
  if (strcmp(t, "ping") == 0) {
    char pong[40];
    snprintf(pong, sizeof(pong), "{\"t\":\"pong\",\"id\":%u}", id);
    return sendJson(pong);
  }

  bool ok;
  const char* err;
  if (seen.find(id, &ok, &err)) {
    Serial.printf("EV repeat of id %u: acked again, not applied\n", id);
    return sendAck(id, ok, err);
  }
  err = *t ? apply(t, doc) : kErrBadField;
  ok = err == nullptr;
  seen.remember(id, ok, err);
  sendAck(id, ok, err);
  if (ok && strcmp(t, "hello") == 0) {
    sendHello();
    if (briUnsent) briSendDue = millis() + 1;  // the change made while the phone was away
  }
}

void requestLink() {
  if (!connected) return;
  const LinkParams& p = linkWantSlow ? kLinkSlow : kLinkFast;
  ble_gap_upd_params u = {};
  u.itvl_min = p.itvlMin;
  u.itvl_max = p.itvlMax;
  u.latency = p.latency;
  u.supervision_timeout = p.timeout;
  u.min_ce_len = BLE_GAP_INITIAL_CONN_MIN_CE_LEN;
  u.max_ce_len = BLE_GAP_INITIAL_CONN_MAX_CE_LEN;
  linkTries++;
  const int rc = ble_gap_update_params(connHandle, &u);
  Serial.printf("EV link: asking for %s settings (try %u, rc %d)\n", linkWantSlow ? "slow" : "fast", linkTries, rc);
  // An update already in progress: ask again once it's done. That doesn't count as
  // a try, so a quick run of locks and unlocks still ends on the right settings.
  linkRetryAt = 0;
  if (rc == BLE_HS_EALREADY) {
    linkTries--;
    linkRetryAt = millis() + 1000;
    if (linkRetryAt == 0) linkRetryAt = 1;
  }
}

void setLinkMode(bool slow) {
  linkWantSlow = slow;
  linkTries = 0;
  requestLink();
}

// Loop side of BLE_GAP_EVENT_CONN_UPDATE: log what the phone granted, retry on a mismatch.
void onLinkUpdated(uint16_t status) {
  ble_gap_conn_desc d;
  if (!connected || ble_gap_conn_find(connHandle, &d) != 0) return;
  Serial.printf("EV link: status %u, interval %.2f ms, latency %u, timeout %u ms\n", status, d.conn_itvl * 1.25f,
                d.conn_latency, d.supervision_timeout * 10u);
  const bool isSlow = d.conn_latency > 0;
  if (isSlow != linkWantSlow && linkTries < kLinkMaxTries && linkSettleAt == 0 && linkRetryAt == 0) requestLink();
}

void runAdvertising() {
  if (!advSlowAt || connected || static_cast<int32_t>(millis() - advSlowAt) < 0) return;
  advSlowAt = 0;
  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  adv->stop();
  setAdvRate(true);
  adv->start();
  Serial.println("EV advertising slowly (0.5-1 s)");
}

void runLink() {
  if (linkSettleAt && static_cast<int32_t>(millis() - linkSettleAt) >= 0) {
    linkSettleAt = 0;
    setLinkMode(screenLocked);
  }
  if (linkRetryAt && static_cast<int32_t>(millis() - linkRetryAt) >= 0) {
    linkRetryAt = 0;
    requestLink();
  }
}

void onConnect(uint16_t conn) {
  drainCheckpoint();
  connected = true;
  connHandle = conn;
  mtu = vw::kMinMtu;
  phoneHello = false;
  decoder.reset();
  seen.clear();
  for (Pending& p : pending) p.used = false;
  updateInfo();
  Serial.printf("EV connected (handle %u)\n", conn);
  // Ask for a forgiving link: 15-30 ms interval, no latency, 4 s supervision
  // timeout. Linux centrals default to 420 ms, which a busy adapter (scanning
  // while connected) easily misses. The central may refuse; that's fine.
  // Fast for the first sync; after kLinkSettleMs the settings follow the lock.
  linkSettleAt = millis() + kLinkSettleMs;
  if (linkSettleAt == 0) linkSettleAt = 1;
  setLinkMode(false);
  // NimBLE restarts advertising by itself at the next disconnect, with the
  // settings stored then, so they must be the fast ones already.
  setAdvRate(false);
  advSlowAt = 0;
  dirty = true;
}

void onDisconnect() {
  drainCheckpoint();
  connected = false;
  linkSettleAt = 0;
  linkRetryAt = 0;
  scheduleSlowAdv();
  phoneHello = false;
  decoder.reset();
  seen.clear();
  for (Pending& p : pending) p.used = false;
  if (cmdUi == CmdUi::Sending) cmdUi = CmdUi::None;
  snapBusy = false;
  rxParts = 0;
  findAsked = false;
  if (findUi != FindUi::Failed) findUi = FindUi::Idle;  // unknown until the phone says again
  for (size_t i = 0; i < camCount; i++) {
    PicState& st = cams[i].thumb.state;
    if (st == PicState::Wanted || st == PicState::Loading) st = PicState::NoPhone;
  }
  if (full.state == PicState::Wanted || full.state == PicState::Loading) full.state = PicState::NoPhone;
  if (art.state == PicState::Wanted || art.state == PicState::Loading) {
    art.state = PicState::Idle;
    artKey[0] = '\0';  // asked for again when the phone is back
  }
  media.known = false;
  mediaAsked = false;
  playersKnown = false;
  tvAsked = false;
  if (briAsked) briUnsent = true;
  briAsked = false;
  if (tvArt.state == PicState::Wanted || tvArt.state == PicState::Loading) {
    tvArt.state = PicState::Idle;
    tvArtKey[0] = '\0';  // asked for again when the phone is back
  }
  stepsAsked = false;
  if (queueUi == QueueUi::Loading) {
    queueUi = QueueUi::Failed;
    strlcpy(queueErr, "no phone", sizeof(queueErr));
  }
  lastSyncEpoch = nowEpoch();
  Serial.println("EV disconnected, advertising again");
  dirty = true;
}

void processEvents() {
  Event e;
  while (xQueueReceive(events, &e, 0) == pdTRUE) {
    switch (e.type) {
      case EvType::Connect:
        onConnect(e.conn);
        break;
      case EvType::Disconnect:
        onDisconnect();
        break;
      case EvType::Reason:
        Serial.printf("EV disconnect reason 0x%03x%s\n", e.len,
                      e.len == 0x208 ? " (supervision timeout: radio link lost)"
                      : e.len == 0x213 ? " (the phone disconnected)" : "");
        break;
      case EvType::ConnUpdate:
        if (connected && e.conn == connHandle) onLinkUpdated(e.len);
        break;
      case EvType::Mtu:
        mtu = e.len;
        Serial.printf("EV mtu %u\n", mtu);
        break;
      case EvType::Frame:
        switch (decoder.feed(e.data, e.len)) {
          case vw::FrameResult::Complete:
            handleMessage(decoder.message(), decoder.length());
            break;
          case vw::FrameResult::Rejected:
            Serial.printf("EV frame rejected (header %02x)\n", e.len ? e.data[0] : 0);
            break;
          case vw::FrameResult::Partial:
            break;
        }
        break;
    }
  }
}

// ---- Screen -----------------------------------------------------------------

void formatClock(int64_t epoch, char* out, size_t size) {
  const time_t local = static_cast<time_t>(epoch + static_cast<int64_t>(tzOffsetMin) * 60);
  struct tm tm;
  gmtime_r(&local, &tm);
  snprintf(out, size, "%02d:%02d", tm.tm_hour, tm.tm_min);
}

// Draws text word-wrapped into maxLines lines; the last line ends in "..." if cut.
void drawWrapped(const char* text, int x, int y, int maxW, int lineH, int maxLines) {
  char line[96];
  const char* p = text;
  for (int n = 0; n < maxLines && *p; n++) {
    while (*p == ' ') p++;
    size_t fit = 0;
    size_t lastSpace = 0;
    for (size_t i = 1; p[i - 1] && i < sizeof(line); i++) {
      memcpy(line, p, i);
      line[i] = '\0';
      if (screen.textWidth(line) > maxW) break;
      fit = i;
      if (p[i] == ' ' || p[i] == '\0') lastSpace = i;
    }
    size_t take = (p[fit] == '\0' || lastSpace == 0) ? fit : lastSpace;
    const bool lastLine = n == maxLines - 1;
    if (lastLine && p[take] != '\0') {
      // Cut: make room for "..." on the final line.
      while (take > 0) {
        memcpy(line, p, take);
        strcpy(line + take, "...");
        if (screen.textWidth(line) <= maxW) break;
        take--;
      }
    } else {
      memcpy(line, p, take);
      line[take] = '\0';
    }
    screen.drawString(line, x, y + n * lineH);
    p += take;
  }
}

void renderVenture() {
  screen.fillSprite(kBlack);
  screen.setTextDatum(TL_DATUM);
  screen.setFreeFont(&FreeSansBold12pt7b);
  char buf[48];

  // 1. Time, and a count when there is more than one notification.
  screen.setTextColor(kWhite, kBlack);
  if (timeKnown) {
    formatClock(nowEpoch(), buf, sizeof(buf));
  } else {
    strlcpy(buf, "--:--", sizeof(buf));
  }
  drawMenuIcon();
  screen.drawString(buf, kVentureTimeX, 4);
  const int timeW = screen.textWidth(buf);
  const int batW = drawBattery();  // top right
  if (notifCount > 1) {
    // Between the time and the battery.
    snprintf(buf, sizeof(buf), "%u new", static_cast<unsigned>(notifCount));
    screen.setTextColor(kYellow, kBlack);
    const int x = kVentureTimeX + timeW + 12;
    if (x + screen.textWidth(buf) <= 236 - batW - 8) screen.drawString(buf, x, 4);
  }

  // 2. Newest notification: its title on one line.
  if (notifCount > 0) {
    screen.setTextColor(kYellow, kBlack);
    drawWrapped(notifs[0].title[0] ? notifs[0].title : notifs[0].body, 4, 31, 232, 26, 1);
  } else {
    screen.setTextColor(kWhite, kBlack);
    drawWrapped("No notifications", 4, 31, 232, 26, 1);
  }
  screen.drawFastHLine(0, kListTop - 2, 240, kGrey);

  // 3. The list: name, then state with a filled (on/locked) or hollow circle.
  if (entityCount == 0) {
    screen.setTextColor(kWhite, kBlack);
    screen.drawString("Nothing chosen", 4, kListTop + 8);
    screen.drawString("Pick in the app", 4, kListTop + 36);
  }
  keepSelVisible();
  for (size_t row = 0; row < kListRows && listTop + row < entityCount; row++) {
    const size_t i = listTop + row;
    const Entity& e = entities[i];
    const int y = kListTop + static_cast<int>(row) * kRowH;
    const bool selected = i == sel && entityCount > 1;
    if (selected) {  // a frame, not color alone
      screen.drawRect(0, y, 240, kRowH, kYellow);
      screen.drawRect(1, y + 1, 238, kRowH - 2, kYellow);
      screen.drawRect(2, y + 2, 236, kRowH - 4, kYellow);
    } else if (row > 0) {
      screen.drawFastHLine(0, y, 240, kGrey);
    }
    screen.setTextColor(kWhite, kBlack);
    drawWrapped(e.name, 10, y + 6, 196, 26, 1);

    const bool mine = i == sel;
    const bool confirming = mine && confirmIdx == static_cast<int>(i) && millis() <= confirmUntil;
    bool plain = false;
    if (confirming) {
      strlcpy(buf, "Press again", sizeof(buf));
    } else if (mine && cmdUi == CmdUi::NotSent) {
      strlcpy(buf, strcmp(cmdErr, "not_allowed") == 0 ? "Unlock off" : "Not sent", sizeof(buf));
    } else if (mine && cmdUi == CmdUi::Sending) {
      strlcpy(buf, "Sending...", sizeof(buf));
    } else {
      vw::stateLabel(e.kind, e.known, e.on, e.bri, e.st[0] ? e.st : nullptr, buf, sizeof(buf));
      plain = e.known;
    }
    const int sy = y + 32;
    if (plain) {
      if (e.on) {
        screen.fillCircle(20, sy + 9, 8, kYellow);
      } else {
        screen.drawCircle(20, sy + 9, 8, kWhite);
        screen.drawCircle(20, sy + 9, 7, kWhite);
      }
      screen.setTextColor(e.on ? kYellow : kWhite, kBlack);
      screen.drawString(buf, 36, sy);
    } else {
      screen.setTextColor(kYellow, kBlack);
      screen.drawString(buf, 10, sy);
    }
  }

  // 4. Arrows when more items are above or below (swipe to scroll).
  if (listTop > 0) {
    screen.fillTriangle(222, kListTop + 22, 236, kListTop + 22, 229, kListTop + 10, kWhite);
  }
  if (listTop + kListRows < entityCount) {
    const int b = kListTop + static_cast<int>(kListRows) * kRowH;
    screen.fillTriangle(222, b - 22, 236, b - 22, 229, b - 10, kWhite);
  }

}

// Draws "21" plus a small degree ring; returns the x after it.
int drawTemp(int temp, int x, int y) {
  char buf[8];
  snprintf(buf, sizeof(buf), "%d", temp);
  screen.drawString(buf, x, y);
  const int right = x + screen.textWidth(buf);
  screen.drawCircle(right + 5, y + 4, 4, kWhite);
  screen.drawCircle(right + 5, y + 4, 3, kWhite);
  return right + 12;
}

// The default screen: the time as large as fits, the date, then the weather (now
// and 2 days) when the phone sends it, and the newest notification's title if it
// is unseen. White and yellow on black, at most 4 items.
void renderClock() {
  screen.fillSprite(kBlack);
  char buf[48];
  int64_t local = 0;
  if (timeKnown) {
    local = nowEpoch() + static_cast<int64_t>(tzOffsetMin) * 60;
    formatClock(nowEpoch(), buf, sizeof(buf));
  } else {
    strlcpy(buf, "--:--", sizeof(buf));
  }
  const bool weather = weatherKnown;
  drawBattery();  // top right; the time below starts under it

  // The bold sans at double size (about 68 px tall, thick strokes). The thin
  // 7-segment font is only a fallback if it ever doesn't fit.
  screen.setTextColor(kWhite, kBlack);
  screen.setTextDatum(MC_DATUM);
  // With weather below, the 18 pt face (about 50 px tall at double size) leaves room
  // for the battery above and the date below.
  screen.setFreeFont(weather ? &FreeSansBold18pt7b : &FreeSansBold24pt7b);
  screen.setTextSize(2);
  if (screen.textWidth(buf) > 236) {
    screen.setTextSize(1);
    screen.setTextFont(7);
  }
  drawMenuIcon();
  screen.drawString(buf, 120, weather ? 52 : 72);
  screen.setTextSize(1);

  screen.setTextDatum(TC_DATUM);
  screen.setFreeFont(&FreeSansBold18pt7b);
  if (timeKnown) {
    static const char* const kDays[] = {"Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"};
    static const char* const kMonths[] = {"Jan", "Feb", "Mar", "Apr", "May", "Jun",
                                          "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};
    const time_t t = static_cast<time_t>(local);
    struct tm tm;
    gmtime_r(&t, &tm);
    snprintf(buf, sizeof(buf), "%s %d %s", kDays[tm.tm_wday], tm.tm_mday, kMonths[tm.tm_mon]);
    screen.drawString(buf, 120, weather ? 86 : 120);
  }
  screen.setTextDatum(TL_DATUM);

  int bottomY = 196;
  clockNewTop = 240;
  if (weather) {
    // Now: "21°" large, the condition beside it.
    screen.drawFastHLine(0, 120, 240, kGrey);
    screen.setTextColor(kWhite, kBlack);
    int x = 4;
    if (weatherTemp != kNoTemp) {
      screen.setFreeFont(&FreeSansBold18pt7b);
      x = drawTemp(weatherTemp, 4, 126) + 6;
    }
    screen.setFreeFont(&FreeSansBold12pt7b);
    screen.setTextColor(kYellow, kBlack);
    drawWrapped(weatherCond, x, 132, 236 - x, 26, 1);
    // Forecast: "Today Rain" on the left, "24/15" on the right, 2 days.
    screen.setTextColor(kWhite, kBlack);
    for (size_t i = 0; i < weatherDayCount && i < 2; i++) {
      const WeatherDay& w = weatherDays[i];
      const int y = 164 + static_cast<int>(i) * 26;
      int rightW = 0;
      if (w.hi != kNoTemp) {
        if (w.lo != kNoTemp) {
          snprintf(buf, sizeof(buf), "%d/%d", w.hi, w.lo);
        } else {
          snprintf(buf, sizeof(buf), "%d", w.hi);
        }
        screen.setTextDatum(TR_DATUM);
        screen.drawString(buf, 236, y);
        screen.setTextDatum(TL_DATUM);
        rightW = screen.textWidth(buf) + 8;
      }
      char line[32];
      snprintf(line, sizeof(line), "%s %s", w.d, w.cond);
      drawWrapped(line, 4, y, 232 - rightW, 26, 1);
    }
    bottomY = 216;
  }

  screen.setFreeFont(&FreeSansBold12pt7b);
  if (unseenNotification && notifCount > 0) {
    char line[160];
    snprintf(line, sizeof(line), "New: %s", notifs[0].title);
    screen.setTextColor(kYellow, kBlack);
    if (weather) {
      screen.fillRect(0, bottomY - 2, 240, 240 - bottomY + 2, kBlack);  // over the 2nd forecast day if needed
      drawWrapped(line, 4, bottomY - 2, 232, 26, 1);
      clockNewTop = bottomY - 4;
    } else {
      drawWrapped(line, 4, 166, 232, 30, 2);
      clockNewTop = 160;
    }
  } else if (screenLocked) {
    screen.setTextColor(kYellow, kBlack);
    screen.drawString("Locked: hold button", 4, bottomY);
  } else if (!weather) {
    screen.setTextColor(kWhite, kBlack);
    screen.drawString("Tap for more", 4, bottomY);  // or a double press, or a swipe
  }
}

// A swatch: its fill, and a letter in black or white for contrast (never color alone).
struct Swatch {
  const char* name;
  uint16_t fill;
  const char* letter;
  uint16_t ink;
};
const Swatch kSwatches[] = {
    {"warm", 0xFD4B, "W", TFT_BLACK}, {"cool", TFT_WHITE, "C", TFT_BLACK}, {"red", TFT_RED, "R", TFT_BLACK},
    {"green", TFT_GREEN, "G", TFT_BLACK}, {"blue", TFT_BLUE, "B", TFT_WHITE},
};

// Light screen: back + name, brightness with - and +, a power button, color swatches.
void renderLight() {
  screen.fillSprite(kBlack);
  screen.setTextDatum(TL_DATUM);
  Entity* e = findEntity(detailEid);
  if (!e) {
    currentScreen = Screen::Venture;
    renderVenture();
    return;
  }
  char buf[32];

  // Header: a back arrow and the name.
  screen.fillTriangle(6, 22, 20, 10, 20, 34, kWhite);
  const int batW = drawBattery();  // top right
  screen.setFreeFont(&FreeSansBold12pt7b);
  screen.setTextColor(kWhite, kBlack);
  drawWrapped(e->name, 30, 10, 206 - (batW ? batW + 8 : 0), 26, 1);
  screen.drawFastHLine(0, vw::kDetailHeaderH, 240, kGrey);

  // Brightness: "40%" (yellow while waiting to send), - and + boxes.
  const int midY = (vw::kDetailBriTop + vw::kDetailBriBottom) / 2;
  const bool waiting = detailBri >= 0;
  if (waiting) {
    snprintf(buf, sizeof(buf), "%d%%", detailBri);
  } else if (!e->known) {
    strlcpy(buf, "?", sizeof(buf));
  } else if (!e->on) {
    strlcpy(buf, "Off", sizeof(buf));
  } else if (e->bri >= 0) {
    snprintf(buf, sizeof(buf), "%d%%", e->bri);
  } else {
    strlcpy(buf, "On", sizeof(buf));
  }
  screen.setFreeFont(&FreeSansBold24pt7b);
  screen.setTextColor(waiting ? kYellow : kWhite, kBlack);
  screen.setTextDatum(MC_DATUM);
  screen.drawString(buf, 120, midY);
  screen.setTextDatum(TL_DATUM);
  if (e->dim) {
    const int top = vw::kDetailBriTop + 4, h = vw::kDetailBriBottom - vw::kDetailBriTop - 8;
    const int w = vw::kDetailBriBoxW - 8;
    for (int k = 0; k < 2; k++) {
      screen.drawRoundRect(4 + k, top + k, w - 2 * k, h - 2 * k, 10, kWhite);
      screen.drawRoundRect(240 - 4 - w + k, top + k, w - 2 * k, h - 2 * k, 10, kWhite);
    }
    const int lx = 4 + w / 2, rx = 240 - 4 - w / 2;
    screen.fillRect(lx - 16, midY - 3, 32, 6, kWhite);  // minus
    screen.fillRect(rx - 16, midY - 3, 32, 6, kWhite);  // plus
    screen.fillRect(rx - 3, midY - 16, 6, 32, kWhite);
  }

  // Power button: what a tap will do, or what is happening.
  const char* swatches[5];
  const size_t n = vw::colorSwatches(e->ct, e->rgb, swatches, 5);
  const int powerBottom = n > 0 ? vw::kDetailSwatchTop - 4 : 236;
  const int ph = powerBottom - vw::kDetailPowerTop;
  screen.drawRoundRect(4, vw::kDetailPowerTop, 232, ph, 12, kWhite);
  screen.drawRoundRect(5, vw::kDetailPowerTop + 1, 230, ph - 2, 11, kWhite);
  const char* label;
  uint16_t ink = kWhite;
  if (cmdUi == CmdUi::Sending) {
    label = "Sending...";
    ink = kYellow;
  } else if (cmdUi == CmdUi::NotSent) {
    label = "Not sent";
    ink = kYellow;
  } else if (e->known && e->on) {
    label = "Turn off";
  } else {
    label = "Turn on";
  }
  screen.setFreeFont(&FreeSansBold18pt7b);
  screen.setTextColor(ink, kBlack);
  screen.setTextDatum(MC_DATUM);
  screen.drawString(label, 120, vw::kDetailPowerTop + ph / 2);

  // Swatches, equal widths, each with its letter.
  screen.setFreeFont(&FreeSansBold12pt7b);
  for (size_t i = 0; i < n; i++) {
    const Swatch* sw = &kSwatches[0];
    for (const Swatch& k : kSwatches) {
      if (strcmp(k.name, swatches[i]) == 0) sw = &k;
    }
    const int x0 = static_cast<int>(i * 240 / n), x1 = static_cast<int>((i + 1) * 240 / n);
    screen.fillRoundRect(x0 + 3, vw::kDetailSwatchTop, x1 - x0 - 6, 236 - vw::kDetailSwatchTop, 8, sw->fill);
    screen.drawRoundRect(x0 + 3, vw::kDetailSwatchTop, x1 - x0 - 6, 236 - vw::kDetailSwatchTop, 8, kWhite);
    screen.setTextColor(sw->ink, sw->fill);
    screen.drawString(sw->letter, (x0 + x1) / 2, (vw::kDetailSwatchTop + 236) / 2);
  }
  screen.setTextDatum(TL_DATUM);
}

// ---- Headers, lists and the app drawer -----------------------------------------

// Three bars in the top-left corner: opens the app drawer.
void drawMenuIcon() {
  for (int k = 0; k < 3; k++) screen.fillRoundRect(8, 6 + k * 8, 24, 4, 2, kWhite);
}

void drawBackIcon() { screen.fillTriangle(6, 22, 20, 10, 20, 34, kWhite); }

// The header of the screens below: menu or back, a title, the battery, a divider.
void drawHeader(bool back, const char* title) {
  if (back) {
    drawBackIcon();
  } else {
    drawMenuIcon();
  }
  const int batW = drawBattery();
  screen.setFreeFont(&FreeSansBold12pt7b);
  screen.setTextColor(kWhite, kBlack);
  screen.setTextDatum(TL_DATUM);
  drawWrapped(title, 42, 10, 236 - 42 - (batW ? batW + 8 : 0), 26, 1);
  screen.drawFastHLine(0, vw::kHeaderH, 240, kGrey);
}

// A white bar on the right edge when a list or text is longer than the screen.
void drawScrollbar(size_t first, size_t visible, size_t count, int top, int bottom) {
  if (count <= visible) return;
  const int h = bottom - top;
  int thumbH = static_cast<int>(h * visible / count);
  if (thumbH < 16) thumbH = 16;
  const int y = top + static_cast<int>((h - thumbH) * first / (count - visible));
  screen.fillRoundRect(235, y, 5, thumbH, 2, kWhite);
}

// A small raindrop before a rain chance, so "40%" isn't mistaken for the battery.
void drawDrop(int cx, int top) {
  screen.fillTriangle(cx - 5, top + 9, cx + 5, top + 9, cx, top, kWhite);
  screen.fillCircle(cx, top + 11, 5, kWhite);
}

// One forecast row (48 px): label and temperature on top, condition and rain chance below.
void drawForecastRow(int y, const char* label, const char* temps, bool degree, const char* cond, int pop,
                     bool divider) {
  if (divider) screen.drawFastHLine(0, y, 232, kGrey);
  screen.setFreeFont(&FreeSansBold12pt7b);
  screen.setTextColor(kWhite, kBlack);
  screen.setTextDatum(TL_DATUM);
  screen.drawString(label, 8, y + 3);
  if (temps[0]) {
    const int w = screen.textWidth(temps) + (degree ? 12 : 0);
    screen.drawString(temps, 230 - w, y + 3);
    if (degree) {
      const int right = 230 - 12;
      screen.drawCircle(right + 5, y + 7, 4, kWhite);
      screen.drawCircle(right + 5, y + 7, 3, kWhite);
    }
  }
  int condW = 222;
  if (pop > 0) {
    char buf[8];
    snprintf(buf, sizeof(buf), "%d%%", pop);
    const int w = screen.textWidth(buf);
    screen.drawString(buf, 230 - w, y + 25);
    drawDrop(230 - w - 10, y + 27);
    condW = 222 - w - 24;
  }
  screen.setTextColor(kYellow, kBlack);
  drawWrapped(cond, 8, y + 25, condW, 26, 1);
}

void formatTemps(int hi, int lo, char* buf, size_t n) {
  if (hi != kNoTemp && lo != kNoTemp) {
    snprintf(buf, n, "%d/%d", hi, lo);
  } else if (hi != kNoTemp) {
    snprintf(buf, n, "%d", hi);
  } else if (lo != kNoTemp) {
    snprintf(buf, n, "Low %d", lo);
  } else {
    buf[0] = '\0';
  }
}

// Weather app: one row per forecast day (up to 7); tap a day for its hours.
void renderWeather() {
  screen.fillSprite(kBlack);
  drawHeader(false, "Weather");
  screen.setFreeFont(&FreeSansBold12pt7b);
  if (!weatherKnown || weatherDayCount == 0) {
    screen.setTextColor(kWhite, kBlack);
    screen.drawString(weatherKnown ? "No forecast" : "No weather", 8, kListAreaTop + 12);
    screen.drawString(weatherKnown ? "from the phone" : "Pick in the app", 8, kListAreaTop + 40);
    return;
  }
  weatherFirst = vw::scrollList(weatherFirst, weatherDayCount, kListVisible, 0);
  for (size_t row = 0; row < kListVisible && weatherFirst + row < weatherDayCount; row++) {
    const WeatherDay& w = weatherDays[weatherFirst + row];
    char temps[16];
    formatTemps(w.hi, w.lo, temps, sizeof(temps));
    drawForecastRow(kListAreaTop + static_cast<int>(row) * kListRowH, w.d, temps, false, w.cond, w.pop, row > 0);
  }
  drawScrollbar(weatherFirst, kListVisible, weatherDayCount, kListAreaTop, 238);
}

// One day's hours: "15:00" and the temperature, the condition and rain chance below.
void renderHours() {
  if (hoursDay >= weatherDayCount) {  // the day is gone from the forecast
    currentScreen = Screen::Weather;
    renderWeather();
    return;
  }
  screen.fillSprite(kBlack);
  drawHeader(true, weatherDays[hoursDay].d);
  const size_t count = weatherHourCount[hoursDay];
  screen.setFreeFont(&FreeSansBold12pt7b);
  if (count == 0) {
    screen.setTextColor(kWhite, kBlack);
    screen.drawString("No hourly forecast", 8, kListAreaTop + 12);
    screen.drawString("for this day", 8, kListAreaTop + 40);
    return;
  }
  hoursFirst = vw::scrollList(hoursFirst, count, kListVisible, 0);
  for (size_t row = 0; row < kListVisible && hoursFirst + row < count; row++) {
    const WeatherHour& h = weatherHours[hoursDay][hoursFirst + row];
    char label[8], temps[8] = "";
    snprintf(label, sizeof(label), "%02d:00", h.h);
    if (h.temp != kNoTemp) snprintf(temps, sizeof(temps), "%d", h.temp);
    drawForecastRow(kListAreaTop + static_cast<int>(row) * kListRowH, label, temps, temps[0] != '\0', h.cond, h.pop,
                    row > 0);
  }
  drawScrollbar(hoursFirst, kListVisible, count, kListAreaTop, 238);
}

// "14:05" for today, "Mon 14:05" for another day; "" when the time isn't known.
void formatWhen(int64_t ts, char* out, size_t n) {
  out[0] = '\0';
  if (ts <= 0) return;
  static const char* const kDays[] = {"Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"};
  const int64_t off = static_cast<int64_t>(tzOffsetMin) * 60;
  const time_t local = static_cast<time_t>(ts + off);
  struct tm tm;
  gmtime_r(&local, &tm);
  const bool today = timeKnown && (nowEpoch() + off) / 86400 == (ts + off) / 86400;
  if (today) {
    snprintf(out, n, "%02d:%02d", tm.tm_hour, tm.tm_min);
  } else {
    snprintf(out, n, "%s %02d:%02d", kDays[tm.tm_wday], tm.tm_hour, tm.tm_min);
  }
}

// Alerts app (the notifications): newest first, the title and then the time and the start of the text.
void renderNotifs() {
  screen.fillSprite(kBlack);
  drawHeader(false, "Alerts");
  screen.setFreeFont(&FreeSansBold12pt7b);
  if (notifCount == 0) {
    screen.setTextColor(kWhite, kBlack);
    screen.drawString("No notifications", 8, kListAreaTop + 12);
    return;
  }
  notifsFirst = vw::scrollList(notifsFirst, notifCount, kListVisible, 0);
  for (size_t row = 0; row < kListVisible && notifsFirst + row < notifCount; row++) {
    const Notif& n = notifs[notifsFirst + row];
    const int y = kListAreaTop + static_cast<int>(row) * kListRowH;
    if (row > 0) screen.drawFastHLine(0, y, 232, kGrey);
    screen.setTextColor(kWhite, kBlack);
    drawWrapped(n.title[0] ? n.title : n.body, 8, y + 3, 222, 26, 1);
    char when[16], line[200];
    formatWhen(n.ts, when, sizeof(when));
    snprintf(line, sizeof(line), "%s%s%s", when, when[0] ? " " : "", n.title[0] ? n.body : "");
    screen.setTextColor(kYellow, kBlack);
    drawWrapped(line, 8, y + 25, 222, 26, 1);
  }
  drawScrollbar(notifsFirst, kListVisible, notifCount, kListAreaTop, 238);
}

Notif* findNotif(uint32_t seq) {
  for (size_t i = 0; i < notifCount; i++) {
    if (notifs[i].seq == seq) return &notifs[i];
  }
  return nullptr;
}

int spriteTextWidth(const char* text, void*) { return screen.textWidth(text); }

// The whole notification: its title in yellow, then the text in white, word-wrapped.
// Swipe up and down to scroll. Fills lines and returns how many there are.
constexpr size_t kNotifMaxLines = 64;
struct NotifLine {
  const char* text;
  vw::TextLine span;
};
size_t layoutNotif(const Notif& n, NotifLine* out, size_t* titleLines) {
  vw::TextLine spans[kNotifMaxLines];
  screen.setFreeFont(&FreeSansBold12pt7b);
  size_t count = 0;
  const size_t t = vw::wrapText(n.title, 224, spriteTextWidth, nullptr, spans, kNotifMaxLines);
  for (size_t i = 0; i < t; i++) out[count++] = {n.title, spans[i]};
  *titleLines = count;
  if (count > 0 && n.body[0] && count < kNotifMaxLines) out[count++] = {"", {0, 0}};  // a gap
  const size_t b = vw::wrapText(n.body, 224, spriteTextWidth, nullptr, spans, kNotifMaxLines - count);
  for (size_t i = 0; i < b; i++) out[count++] = {n.body, spans[i]};
  return count;
}

void renderNotif() {
  const Notif* n = findNotif(notifOpenSeq);
  if (!n) {  // cleared by the phone meanwhile
    currentScreen = notifReturn;
    switch (currentScreen) {
      case Screen::Clock: renderClock(); break;
      case Screen::Venture: renderVenture(); break;
      default: currentScreen = Screen::Notifs; renderNotifs(); break;
    }
    return;
  }
  screen.fillSprite(kBlack);
  char when[16];
  formatWhen(n->ts, when, sizeof(when));
  drawHeader(true, when[0] ? when : "Notification");
  static NotifLine lines[kNotifMaxLines];
  size_t titleLines = 0;
  const size_t count = layoutNotif(*n, lines, &titleLines);
  notifLineFirst = vw::scrollList(notifLineFirst, count, kNotifVisible, 0);
  char buf[128];
  for (size_t row = 0; row < kNotifVisible && notifLineFirst + row < count; row++) {
    const size_t i = notifLineFirst + row;
    memcpy(buf, lines[i].text + lines[i].span.start, lines[i].span.len);
    buf[lines[i].span.len] = '\0';
    screen.setTextColor(i < titleLines ? kYellow : kWhite, kBlack);
    screen.drawString(buf, 8, kListAreaTop + 4 + static_cast<int>(row) * kNotifLineH);
  }
  drawScrollbar(notifLineFirst, kNotifVisible, count, kListAreaTop, 238);
}

// ---- Cameras: the list and one camera full screen --------------------------------

// What a picture's state says in words; "" when there is nothing to say.
const char* pictureLabel(const Picture& p) {
  switch (p.state) {
    case PicState::Wanted:
    case PicState::Loading: return "Loading";  // "Loading..." is wider than the list's button
    case PicState::Failed: return "Failed";
    case PicState::NoPhone: return "No phone";
    default: return "";
  }
}

// Cameras app: two cameras a screen, each with its name, its picture, and Refresh.
void renderCameras() {
  screen.fillSprite(kBlack);
  drawHeader(false, "Cameras");
  screen.setFreeFont(&FreeSansBold12pt7b);
  screen.setTextDatum(TL_DATUM);
  if (!camerasOk || camCount == 0) {
    screen.setTextColor(kWhite, kBlack);
    if (!camerasOk) {
      screen.drawString("Not on this watch", 8, kListAreaTop + 12);
      screen.drawString("(no PSRAM)", 8, kListAreaTop + 40);
    } else if (connected && phoneHello) {
      screen.drawString("No cameras in", 8, kListAreaTop + 12);
      screen.drawString("Home Assistant", 8, kListAreaTop + 40);
    } else {
      screen.drawString("Waiting for", 8, kListAreaTop + 12);
      screen.drawString("the phone", 8, kListAreaTop + 40);
    }
    return;
  }
  camFirst = vw::scrollList(camFirst, camCount, vw::kCamVisible, 0);
  for (size_t row = 0; row < vw::kCamVisible && camFirst + row < camCount; row++) {
    const Camera& c = cams[camFirst + row];
    const int y = kListAreaTop + static_cast<int>(row) * vw::kCamRowH;
    if (row > 0) screen.drawFastHLine(0, y, 232, kGrey);
    screen.setTextColor(kWhite, kBlack);
    drawWrapped(c.name, 8, y + 3, 222, 26, 1);
    const int py = y + vw::kCamPicTop;
    if (c.thumb.has) {
      screen.pushImage(vw::kCamPicX, py, vw::kThumbW, vw::kThumbH, c.thumb.px);
    } else {
      screen.drawRect(vw::kCamPicX, py, vw::kThumbW, vw::kThumbH, kGrey);
    }
    // Refresh, and below it the state or when the picture was taken.
    const int bw = 232 - vw::kCamBtnX;
    for (int k = 0; k < 2; k++) {
      screen.drawRoundRect(vw::kCamBtnX + k, py + k, bw - 2 * k, vw::kThumbH - 2 * k, 10, kWhite);
    }
    screen.setTextDatum(TC_DATUM);
    const int cx = vw::kCamBtnX + bw / 2;
    screen.drawString("Refresh", cx, py + 6);
    const char* label = pictureLabel(c.thumb);
    char when[16] = "";
    if (!*label && c.thumb.has) formatWhen(c.thumb.ts, when, sizeof(when));
    screen.setTextColor(*label ? kYellow : kWhite, kBlack);
    screen.drawString(*label ? label : when, cx, py + 34);
    screen.setTextDatum(TL_DATUM);
  }
  drawScrollbar(camFirst, vw::kCamVisible, camCount, kListAreaTop, 238);
}

// One camera, its picture filling the screen; back (top left) and Refresh (bottom right)
// on black so they show on any picture, and the name and time top right.
void renderCamera() {
  if (camOpen >= camCount) {
    currentScreen = Screen::Cameras;
    renderCameras();
    return;
  }
  const Camera& c = cams[camOpen];
  screen.fillSprite(kBlack);
  const bool mine = full.has && strcmp(fullEid, c.eid) == 0;
  if (mine) {
    screen.pushImage(0, 0, vw::kFullSide, vw::kFullSide, full.px);
  } else if (c.thumb.has) {  // the small picture until the big one arrives
    screen.pushImage((240 - vw::kThumbW) / 2, (240 - vw::kThumbH) / 2, vw::kThumbW, vw::kThumbH, c.thumb.px);
  }
  // Back.
  screen.fillRoundRect(4, 4, 52, 44, 10, kBlack);
  screen.drawRoundRect(4, 4, 52, 44, 10, kWhite);
  screen.fillTriangle(16, 26, 34, 12, 34, 40, kWhite);
  // The name, top right of back.
  screen.setFreeFont(&FreeSansBold12pt7b);
  screen.setTextDatum(TL_DATUM);
  // The name and where it is in the list ("2/3"), so you know when you've seen them all.
  char title[40];
  if (camCount > 1) {
    snprintf(title, sizeof(title), "%u/%u %s", static_cast<unsigned>(camOpen + 1), static_cast<unsigned>(camCount),
             c.name);
  } else {
    strlcpy(title, c.name, sizeof(title));
  }
  const int nw = screen.textWidth(title) < 172 ? screen.textWidth(title) : 172;
  screen.fillRect(60, 4, nw + 12, 32, kBlack);
  screen.setTextColor(kWhite, kBlack);
  drawWrapped(title, 66, 8, 172, 26, 1);
  // Bottom left: what is happening, or when the picture was taken.
  char when[16] = "";
  const char* label = pictureLabel(full);
  if (!*label && mine) formatWhen(full.ts, when, sizeof(when));
  const char* status = *label ? label : when;
  if (*status) {
    const int sw = screen.textWidth(status);
    screen.fillRect(0, 204, sw + 14, 36, kBlack);
    screen.setTextColor(*label ? kYellow : kWhite, kBlack);
    screen.drawString(status, 7, 210);
  }
  // Refresh.
  const int bx = vw::kCamRefreshX + 4, by = vw::kCamRefreshY + 6, bw = 236 - bx, bh = 236 - by;
  screen.fillRoundRect(bx, by, bw, bh, 10, kBlack);
  screen.drawRoundRect(bx, by, bw, bh, 10, kWhite);
  screen.drawRoundRect(bx + 1, by + 1, bw - 2, bh - 2, 9, kWhite);
  screen.setTextDatum(MC_DATUM);
  screen.setTextColor(kWhite, kBlack);
  screen.drawString("Refresh", bx + bw / 2, by + bh / 2);
  screen.setTextDatum(TL_DATUM);
}

// ---- Find phone -------------------------------------------------------------------

// Find phone: a big button that says what a tap does (Ring phone / Stop), and the state below.
void renderFind() {
  screen.fillSprite(kBlack);
  drawHeader(false, "Find");  // "Find phone" is too wide beside "100%"; the button says "Ring phone"
  const bool ringing = findUi == FindUi::Ringing || findUi == FindUi::Stopping;
  const int top = vw::kFindBtnTop, h = vw::kFindBtnBottom - vw::kFindBtnTop;
  const uint16_t frame = ringing ? kYellow : kWhite;
  for (int k = 0; k < (ringing ? 4 : 2); k++) screen.drawRoundRect(8 + k, top + k, 224 - 2 * k, h - 2 * k, 16, frame);
  screen.setFreeFont(&FreeSansBold24pt7b);
  screen.setTextDatum(MC_DATUM);
  screen.setTextColor(ringing ? kYellow : kWhite, kBlack);
  screen.drawString(ringing ? "Stop" : "Ring", 120, top + h / 2 - 16);
  screen.setFreeFont(&FreeSansBold12pt7b);
  screen.drawString(ringing ? "ringing" : "phone", 120, top + h / 2 + 22);
  screen.setTextDatum(TL_DATUM);
  const char* line1 = "";
  const char* line2 = "";
  switch (findUi) {
    case FindUi::Idle:
      line1 = connected && phoneHello ? "Rings at full" : "Waiting for";
      line2 = connected && phoneHello ? "volume" : "the phone";
      break;
    case FindUi::Asking: line1 = "Asking the"; line2 = "phone..."; break;
    case FindUi::Stopping: line1 = "Stopping..."; break;
    case FindUi::Ringing: line1 = "Phone is"; line2 = "ringing"; break;
    case FindUi::Failed:
      line1 = "Not sent:";
      line2 = strcmp(findErr, "unknown_type") == 0 ? "update the app" : findErr;
      break;
  }
  screen.setTextColor(findUi == FindUi::Idle ? kWhite : kYellow, kBlack);
  screen.drawString(line1, 8, 184);
  screen.drawString(line2, 8, 210);
}

void sendFind(bool on) {
  if (!connected || !phoneHello) {
    findUi = FindUi::Failed;
    strlcpy(findErr, "no phone", sizeof(findErr));
    dirty = true;
    return;
  }
  JsonDocument doc;
  doc["t"] = "find";
  doc["on"] = on;
  findId = sendTracked(doc, false);
  findAsked = true;
  findUi = on ? FindUi::Asking : FindUi::Stopping;
  Serial.printf("EV find phone: %s\n", on ? "ring" : "stop");
  dirty = true;
}

// ---- Music ------------------------------------------------------------------------

void showMediaError(const char* err) {
  // Undo what the button showed at once.
  if (strcmp(mediaOp, "toggle") == 0 && media.active && media.access) {
    media.pos = vw::trackPosition(media.pos, media.posAt, millis(), media.playing, media.dur);
    media.posAt = millis();
    media.playing = !media.playing;
  } else if (strcmp(mediaOp, "mute") == 0 && media.known) {
    media.muted = !media.muted;
  }
  if (strcmp(mediaOp, "queue") == 0) {
    queueUi = QueueUi::Failed;
    strlcpy(queueErr, strcmp(err, "unknown_type") == 0 || strcmp(err, "bad_field") == 0 ? "update the app" : err,
            sizeof(queueErr));
  }
  mediaOp[0] = '\0';
  strlcpy(mediaErr, strcmp(err, "unknown_type") == 0 ? "update the app" : err, sizeof(mediaErr));
  mediaErrUntil = millis() + 3000;
  if (mediaErrUntil == 0) mediaErrUntil = 1;
  Serial.printf("EV media button not done: %s\n", mediaErr);
  dirty = true;
}

void sendMedia(const char* op) {
  strlcpy(mediaOp, op, sizeof(mediaOp));
  if (!connected || !phoneHello) return showMediaError("no phone");
  JsonDocument doc;
  doc["t"] = "media_cmd";
  doc["op"] = op;
  mediaCmdId = sendTracked(doc, false);
  mediaAsked = true;
  Serial.printf("EV media: %s\n", op);
}

// Buttons: prev / play-pause / next / volume; in volume mode down / mute / up / back.
// Play-pause and mute show their new state at once; the phone's answer corrects it.
void onMusicButton(int b) {
  if (b < 0) return;
  musicPressed = b;
  musicPressedUntil = millis() + 250;
  dirty = true;
  if (!musicVolume) {
    switch (b) {
      case 0: return sendMedia("prev");
      case 1:
        if (media.active && media.access) {
          media.pos = vw::trackPosition(media.pos, media.posAt, millis(), media.playing, media.dur);
          media.posAt = millis();
          media.playing = !media.playing;
        }
        return sendMedia("toggle");
      case 2: return sendMedia("next");
      default: musicVolume = true; return;
    }
  }
  switch (b) {
    case 0: return sendMedia("vol_down");
    case 1:
      if (media.known) media.muted = !media.muted;
      return sendMedia("mute");
    case 2: return sendMedia("vol_up");
    default: musicVolume = false; return;
  }
}

void drawSpeaker(int cx, int cy, bool muted) {
  screen.fillRect(cx - 13, cy - 5, 7, 10, kWhite);
  screen.fillTriangle(cx - 7, cy, cx + 2, cy - 11, cx + 2, cy + 11, kWhite);
  if (muted) {
    for (int k = 0; k < 3; k++) {
      screen.drawLine(cx + 6 + k, cy - 6, cx + 14 + k, cy + 6, kWhite);
      screen.drawLine(cx + 14 + k, cy - 6, cx + 6 + k, cy + 6, kWhite);
    }
  } else {
    screen.fillRect(cx + 6, cy - 4, 3, 8, kWhite);
    screen.fillRect(cx + 11, cy - 8, 3, 16, kWhite);
  }
}

// One of the 4 buttons of Music and TV: prev / play-pause / next / volume, or in volume
// mode down / mute / up / back.
void drawMediaButton(int i, bool volumeMode, bool pressed, bool playing, bool muted) {
  const int x = vw::kMusicBtnX0 + i * (vw::kMusicBtnW + vw::kMusicBtnGap);
  const int y = vw::kMusicBtnTop, h = 240 - vw::kMusicBtnTop - 1, w = vw::kMusicBtnW;
  const int cx = x + w / 2, cy = y + h / 2;
  if (pressed) screen.fillRoundRect(x, y, w, h, 10, kGrey);
  screen.drawRoundRect(x, y, w, h, 10, kWhite);
  screen.drawRoundRect(x + 1, y + 1, w - 2, h - 2, 9, kWhite);
  if (!volumeMode) {
    switch (i) {
      case 0:  // previous: |<<
        screen.fillRect(cx - 14, cy - 10, 4, 20, kWhite);
        screen.fillTriangle(cx - 10, cy, cx + 1, cy - 10, cx + 1, cy + 10, kWhite);
        screen.fillTriangle(cx + 1, cy, cx + 12, cy - 10, cx + 12, cy + 10, kWhite);
        break;
      case 1:
        if (playing) {
          screen.fillRect(cx - 10, cy - 12, 7, 24, kWhite);
          screen.fillRect(cx + 3, cy - 12, 7, 24, kWhite);
        } else {
          screen.fillTriangle(cx - 9, cy - 13, cx - 9, cy + 13, cx + 13, cy, kWhite);
        }
        break;
      case 2:  // next: >>|
        screen.fillTriangle(cx - 12, cy - 10, cx - 12, cy + 10, cx - 1, cy, kWhite);
        screen.fillTriangle(cx - 1, cy - 10, cx - 1, cy + 10, cx + 10, cy, kWhite);
        screen.fillRect(cx + 10, cy - 10, 4, 20, kWhite);
        break;
      default: drawSpeaker(cx, cy, muted); break;
    }
    return;
  }
  switch (i) {
    case 0: screen.fillRect(cx - 11, cy - 2, 22, 5, kWhite); break;  // -
    case 1: drawSpeaker(cx, cy, !muted); break;                // what a tap does: mute or unmute
    case 2:                                                          // +
      screen.fillRect(cx - 11, cy - 2, 22, 5, kWhite);
      screen.fillRect(cx - 2, cy - 11, 5, 22, kWhite);
      break;
    default: screen.fillTriangle(cx - 10, cy, cx + 6, cy - 12, cx + 6, cy + 12, kWhite); break;  // back
  }
}

void drawMusicButton(int i) { drawMediaButton(i, musicVolume, musicPressed == i, media.playing, media.muted); }

// A note when there is no album art.
void drawNoArt() {
  const int x = vw::kArtX, y = vw::kArtY, s = vw::kArtSide;
  screen.drawRoundRect(x, y, s, s, 8, kGrey);
  screen.fillCircle(x + 38, y + 66, 10, kGrey);
  screen.fillCircle(x + 66, y + 58, 10, kGrey);
  screen.fillRect(x + 44, y + 24, 5, 42, kGrey);
  screen.fillRect(x + 72, y + 16, 5, 42, kGrey);
  screen.fillTriangle(x + 44, y + 24, x + 77, y + 16, x + 77, y + 26, kGrey);
  screen.fillTriangle(x + 44, y + 24, x + 44, y + 34, x + 77, y + 26, kGrey);
}

// Queue: asks the phone each time, so it is never stale.
void openQueue(const char* why) {
  queueCount = 0;
  queueFirst = 0;
  if (!connected || !phoneHello) {
    queueUi = QueueUi::Failed;
    strlcpy(queueErr, "no phone", sizeof(queueErr));
  } else {
    queueUi = QueueUi::Loading;
    sendMedia("queue");
  }
  showScreen(Screen::Queue, why);
}

void playQueueItem(size_t i) {
  if (i >= queueCount) return;
  const QueueItem& q = queueItems[i];
  Serial.printf("EV queue: play %s\n", q.title);
  strlcpy(mediaOp, "play_item", sizeof(mediaOp));
  if (connected && phoneHello) {
    JsonDocument doc;
    doc["t"] = "media_cmd";
    doc["op"] = "play_item";
    doc["qid"] = q.qid;
    mediaCmdId = sendTracked(doc, false);
    mediaAsked = true;
  } else {
    showMediaError("no phone");
  }
  showScreen(Screen::Music, "queue");
}

// Queue: 4 songs a screen, each with its title and artist; the one playing now in yellow
// with a bar on its left. Tap one to play it; swipe up and down for more.
void renderQueue() {
  screen.fillSprite(kBlack);
  drawHeader(true, "Queue");
  screen.setFreeFont(&FreeSansBold12pt7b);
  screen.setTextDatum(TL_DATUM);
  screen.setTextColor(kWhite, kBlack);
  if (queueUi != QueueUi::Ready || queueCount == 0) {
    char line[48];
    if (queueUi == QueueUi::Loading || queueUi == QueueUi::Idle) {
      strlcpy(line, "Asking the phone...", sizeof(line));
    } else if (queueUi == QueueUi::Failed) {
      snprintf(line, sizeof(line), "Not sent: %s", queueErr);
    } else if (media.app[0]) {
      snprintf(line, sizeof(line), "No queue from %s", media.app);
    } else {
      strlcpy(line, "No queue", sizeof(line));
    }
    drawWrapped(line, 8, kListAreaTop + 12, 224, 26, 3);
    return;
  }
  queueFirst = vw::scrollList(queueFirst, queueCount, kListVisible, 0);
  for (size_t row = 0; row < kListVisible && queueFirst + row < queueCount; row++) {
    const QueueItem& q = queueItems[queueFirst + row];
    const bool now = q.qid == queueCur;
    const int y = kListAreaTop + static_cast<int>(row) * kListRowH;
    if (row > 0) screen.drawFastHLine(0, y, 232, kGrey);
    const int x = now ? 16 : 8;
    if (now) screen.fillRect(4, y + 6, 5, kListRowH - 12, kYellow);
    screen.setFreeFont(&FreeSansBold12pt7b);
    screen.setTextColor(now ? kYellow : kWhite, kBlack);
    drawWrapped(q.title, x, y + 3, 230 - x, 24, 1);
    screen.setFreeFont(&FreeSansBold9pt7b);
    screen.setTextColor(now ? kYellow : kGrey, kBlack);
    drawWrapped(q.artist, x, y + 28, 230 - x, 18, 1);
  }
  drawScrollbar(queueFirst, kListVisible, queueCount, kListAreaTop, 238);
}

// The width of the widest word of text in the current font.
int widestWord(const char* text) {
  char word[64];
  int widest = 0;
  for (const char* p = text; *p;) {
    while (*p == ' ') p++;
    size_t n = 0;
    while (p[n] && p[n] != ' ') n++;
    if (n == 0) break;
    const size_t k = n < sizeof(word) - 1 ? n : sizeof(word) - 1;
    memcpy(word, p, k);
    word[k] = '\0';
    const int w = screen.textWidth(word);
    if (w > widest) widest = w;
    p += n;
  }
  return widest;
}

// Music: the album art, title, artist and app; a progress bar with the time; four
// buttons. The volume button turns the row into volume buttons, and the bar into the volume.
void renderMusic() {
  screen.fillSprite(kBlack);
  drawHeader(false, "Music");
  musicDrawnSecond = millis() / 1000;
  const bool phone = connected && phoneHello && media.known;
  const bool showArt = phone && media.active && art.has && art.px && strcmp(artKey, media.art) == 0;
  if (showArt) {
    screen.pushImage(vw::kArtX, vw::kArtY, vw::kArtSide, vw::kArtSide, art.px);
  } else {
    drawNoArt();
  }
  const int tx = vw::kArtX + vw::kArtSide + 8, tw = 236 - tx;
  screen.setFreeFont(&FreeSansBold12pt7b);
  screen.setTextDatum(TL_DATUM);
  screen.setTextColor(kWhite, kBlack);
  if (!phone) {
    drawWrapped(connected && phoneHello ? "Waiting for the phone app" : "Waiting for the phone", tx, 52, tw, 25, 4);
  } else if (!media.access) {
    drawWrapped("Allow notification access in the app", tx, 50, tw, 25, 4);
  } else if (!media.active) {
    drawWrapped("Nothing playing", tx, 52, tw, 25, 3);
  } else {
    // A word too wide for the column would be split mid-word: then the smaller font, 3 lines.
    const char* title = media.title[0] ? media.title : "(no title)";
    if (widestWord(title) > tw) {
      screen.setFreeFont(&FreeSansBold9pt7b);
      drawWrapped(title, tx, 50, tw, 17, 3);
    } else {
      drawWrapped(title, tx, 50, tw, 25, 2);
    }
    screen.setFreeFont(&FreeSansBold9pt7b);  // the column is narrow: smaller, so names fit
    screen.setTextColor(kYellow, kBlack);
    drawWrapped(media.artist, tx, 102, tw, 20, 1);
    screen.setTextColor(kGrey, kBlack);
    drawWrapped(media.app, tx, 126, tw, 20, 1);
    screen.setFreeFont(&FreeSansBold12pt7b);
  }
  // The bar and the line below it: the song's time, or the volume.
  const int bx = 8, bw = 224, by = vw::kMusicBarY, bh = vw::kMusicBarH;
  const int textY = by + bh + 4;
  char left[40] = "", right[16] = "";
  int fill = -1;  // 0..bw; -1: no bar
  uint16_t fillColor = kWhite;
  if (musicVolume) {
    if (media.known) {
      fill = media.muted ? 0 : bw * media.vol / 100;
      fillColor = kYellow;
      if (media.muted) {
        strlcpy(left, "Muted", sizeof(left));
      } else {
        snprintf(left, sizeof(left), "Volume %d%%", media.vol);
      }
    }
  } else if (phone && media.active) {
    const int64_t pos = vw::trackPosition(media.pos, media.posAt, millis(), media.playing, media.dur);
    vw::formatTrackTime(pos, left, sizeof(left));
    if (media.dur > 0) {
      vw::formatTrackTime(media.dur, right, sizeof(right));
      fill = pos > 0 ? static_cast<int>(static_cast<int64_t>(bw) * pos / media.dur) : 0;
    }
  }
  if (fill >= 0) {
    screen.drawRect(bx, by, bw, bh, kGrey);
    if (fill > 0) screen.fillRect(bx, by, fill, bh, fillColor);
  }
  if (mediaErrUntil) {
    snprintf(left, sizeof(left), "Not sent: %s", mediaErr);
    right[0] = '\0';
  }
  screen.setTextColor(mediaErrUntil ? kYellow : kWhite, kBlack);
  if (mediaErrUntil) screen.setFreeFont(&FreeSansBold9pt7b);  // "Not sent: update the app" fits
  screen.drawString(left, bx, textY + (mediaErrUntil ? 4 : 0));
  screen.setFreeFont(&FreeSansBold12pt7b);
  if (right[0]) {
    screen.setTextDatum(TR_DATUM);
    screen.drawString(right, bx + bw, textY);
    screen.setTextDatum(TL_DATUM);
  }
  for (int i = 0; i < 4; i++) drawMusicButton(i);
}

// ---- TV ---------------------------------------------------------------------------

void showTvError(const char* err) {
  // Undo what the button showed at once.
  for (size_t i = 0; i < playerCount; i++) {
    Player& p = players[i];
    if (strcmp(p.eid, tvOpEid) != 0) continue;
    if (strcmp(tvOp, "toggle") == 0 && tvPrevSt[0]) {
      p.pos = vw::trackPosition(p.pos, p.posAt, millis(), strcmp(p.st, "playing") == 0, p.dur);
      p.posAt = millis();
      strlcpy(p.st, tvPrevSt, sizeof(p.st));
    } else if (strcmp(tvOp, "mute") == 0) {
      p.muted = !p.muted;
    }
  }
  tvOp[0] = '\0';
  strlcpy(tvErr, strcmp(err, "unknown_type") == 0 ? "update the app" : err, sizeof(tvErr));
  tvErrUntil = millis() + 3000;
  if (tvErrUntil == 0) tvErrUntil = 1;
  Serial.printf("EV TV button not done: %s\n", tvErr);
  dirty = true;
}

void sendPlayerCmd(Player& p, const char* op) {
  strlcpy(tvOp, op, sizeof(tvOp));
  strlcpy(tvOpEid, p.eid, sizeof(tvOpEid));
  if (!connected || !phoneHello) return showTvError("no phone");
  JsonDocument doc;
  doc["t"] = "player_cmd";
  doc["eid"] = p.eid;
  doc["op"] = op;
  tvCmdId = sendTracked(doc, false);
  tvAsked = true;
  Serial.printf("EV TV %s: %s\n", p.eid, op);
}

// The Player screen's buttons, as in Music. Play-pause and mute show their new state at
// once; the phone's next "players" corrects it.
void onTvButton(int b) {
  if (b < 0 || playerOpen >= playerCount) return;
  Player& p = players[playerOpen];
  tvPressed = b;
  tvPressedUntil = millis() + 250;
  dirty = true;
  if (!tvVolume) {
    switch (b) {
      case 0: return sendPlayerCmd(p, "prev");
      case 1: {
        tvPrevSt[0] = '\0';
        const bool playing = strcmp(p.st, "playing") == 0;
        if (playing || strcmp(p.st, "paused") == 0) {
          strlcpy(tvPrevSt, p.st, sizeof(tvPrevSt));
          p.pos = vw::trackPosition(p.pos, p.posAt, millis(), playing, p.dur);
          p.posAt = millis();
          strlcpy(p.st, playing ? "paused" : "playing", sizeof(p.st));
        }
        return sendPlayerCmd(p, "toggle");
      }
      case 2: return sendPlayerCmd(p, "next");
      default: tvVolume = true; return;
    }
  }
  switch (b) {
    case 0: return sendPlayerCmd(p, "vol_down");
    case 1: p.muted = !p.muted; return sendPlayerCmd(p, "mute");
    case 2: return sendPlayerCmd(p, "vol_up");
    default: tvVolume = false; return;
  }
}

void openPlayer(size_t i, const char* why) {
  if (i >= playerCount) return;
  playerOpen = i;
  strlcpy(playerOpenEid, players[i].eid, sizeof(playerOpenEid));
  tvVolume = false;
  if (currentScreen == Screen::Player) {  // swiped: the header names it
    Serial.printf("EV %s: player %s\n", why, players[i].name);
    dirty = true;
    return;
  }
  showScreen(Screen::Player, why);
}

// "Playing - Netflix", or just the state.
void playerStatus(const Player& p, char* out, size_t n) {
  const char* label = vw::playerStateLabel(p.st);
  if (p.app[0] && !vw::playerIsOff(p.st)) {
    snprintf(out, n, "%s - %s", label, p.app);
  } else {
    strlcpy(out, label, n);
  }
}

// A TV in grey where the picture goes when there is none.
void drawNoTvPicture() {
  const int x = vw::kArtX, y = vw::kArtY, s = vw::kArtSide;
  screen.drawRoundRect(x, y, s, s, 8, kGrey);
  screen.drawRoundRect(x + 14, y + 22, s - 28, 44, 4, kGrey);
  screen.drawRoundRect(x + 15, y + 23, s - 30, 42, 3, kGrey);
  screen.fillRect(x + s / 2 - 3, y + 66, 6, 8, kGrey);
  screen.fillRect(x + s / 2 - 18, y + 74, 36, 4, kGrey);
}

// Power: a circle open at the top with a bar through the gap.
void drawPowerIcon(int cx, int cy, uint16_t color) {
  for (int r = 10; r <= 12; r++) screen.drawCircle(cx, cy, r, color);
  screen.fillRect(cx - 6, cy - 14, 12, 9, kBlack);
  screen.fillRect(cx - 2, cy - 15, 4, 14, color);
}

// TV app: two players a screen, each with its name, what it is doing and what it plays.
void renderTv() {
  screen.fillSprite(kBlack);
  drawHeader(false, "TV");
  screen.setFreeFont(&FreeSansBold12pt7b);
  screen.setTextDatum(TL_DATUM);
  screen.setTextColor(kWhite, kBlack);
  if (!connected || !phoneHello || !playersKnown) {
    drawWrapped(connected && phoneHello ? "Waiting for the phone app" : "Waiting for the phone", 8,
                kListAreaTop + 12, 224, 26, 3);
    return;
  }
  if (playerCount == 0) {
    drawWrapped("No TVs. Pick them in the phone app: Settings, TV.", 8, kListAreaTop + 12, 224, 26, 5);
    return;
  }
  tvDrawnSecond = millis() / 1000;
  tvFirst = vw::scrollList(tvFirst, playerCount, vw::kTvVisible, 0);
  for (size_t row = 0; row < vw::kTvVisible && tvFirst + row < playerCount; row++) {
    const Player& p = players[tvFirst + row];
    const int y = kListAreaTop + static_cast<int>(row) * vw::kTvRowH;
    if (row > 0) screen.drawFastHLine(0, y, 232, kGrey);
    screen.setFreeFont(&FreeSansBold12pt7b);
    screen.setTextColor(kWhite, kBlack);
    drawWrapped(p.name, 8, y + 4, 222, 26, 1);
    char status[48];
    playerStatus(p, status, sizeof(status));
    screen.setFreeFont(&FreeSansBold9pt7b);
    const bool off = vw::playerIsOff(p.st);
    screen.setTextColor(off ? kGrey : kYellow, kBlack);
    drawWrapped(status, 8, y + 31, 222, 18, 1);
    if (!off) {
      screen.setTextColor(kWhite, kBlack);
      drawWrapped(p.title, 8, y + 51, 222, 18, 1);
      screen.setTextColor(kGrey, kBlack);
      drawWrapped(p.sub, 8, y + 70, 222, 18, 1);
      if (p.dur > 0) {
        const int64_t pos = vw::trackPosition(p.pos, p.posAt, millis(), strcmp(p.st, "playing") == 0, p.dur);
        const int bw = 222;
        screen.drawRect(8, y + 90, bw, 4, kGrey);
        if (pos > 0) screen.fillRect(8, y + 90, static_cast<int>(static_cast<int64_t>(bw) * pos / p.dur), 4, kWhite);
      }
    }
  }
  drawScrollbar(tvFirst, vw::kTvVisible, playerCount, kListAreaTop, 238);
}

// One player, laid out like Music: the picture, title, subtitle and state; a bar with the
// time (or the volume); four buttons. Back and power in the header; swipe for the next one.
void renderPlayer() {
  if (playerOpen >= playerCount) {
    currentScreen = Screen::Tv;
    renderTv();
    return;
  }
  const Player& p = players[playerOpen];
  const bool off = vw::playerIsOff(p.st);
  const bool playing = strcmp(p.st, "playing") == 0;
  tvDrawnSecond = millis() / 1000;
  screen.fillSprite(kBlack);
  // Header: back, the name, "1/2" (where you are), power.
  drawBackIcon();
  screen.setTextDatum(TL_DATUM);
  int nameRight = vw::kTvPowerX - 4;
  if (playerCount > 1) {
    char where[8];
    snprintf(where, sizeof(where), "%u/%u", static_cast<unsigned>(playerOpen + 1), static_cast<unsigned>(playerCount));
    screen.setFreeFont(&FreeSansBold9pt7b);
    screen.setTextColor(kGrey, kBlack);
    screen.setTextDatum(TR_DATUM);
    screen.drawString(where, nameRight, 14);
    nameRight -= screen.textWidth(where) + 6;
    screen.setTextDatum(TL_DATUM);
  }
  // The name in one line; too long: smaller, in two.
  screen.setTextColor(kWhite, kBlack);
  screen.setFreeFont(&FreeSansBold12pt7b);
  if (screen.textWidth(p.name) <= nameRight - 30) {
    drawWrapped(p.name, 30, 10, nameRight - 30, 26, 1);
  } else {
    screen.setFreeFont(&FreeSansBold9pt7b);
    const bool two = screen.textWidth(p.name) > nameRight - 30;
    drawWrapped(p.name, 30, two ? 3 : 13, nameRight - 30, 19, 2);
    screen.setFreeFont(&FreeSansBold12pt7b);
  }
  drawPowerIcon(214, 22, off ? kWhite : kYellow);
  screen.drawFastHLine(0, vw::kHeaderH, 240, kGrey);
  // The picture of what it plays.
  const bool showArt = !off && p.art[0] && tvArt.has && tvArt.px && strcmp(tvArtEid, p.eid) == 0 &&
                       strcmp(tvArtKey, p.art) == 0;
  if (showArt) {
    screen.pushImage(vw::kArtX, vw::kArtY, vw::kArtSide, vw::kArtSide, tvArt.px);
  } else {
    drawNoTvPicture();
  }
  const int tx = vw::kArtX + vw::kArtSide + 8, tw = 236 - tx;
  char status[48];
  playerStatus(p, status, sizeof(status));
  if (off || (!p.title[0] && !p.sub[0])) {
    drawWrapped(vw::playerStateLabel(p.st), tx, 52, tw, 25, 2);
    screen.setFreeFont(&FreeSansBold9pt7b);
    screen.setTextColor(kGrey, kBlack);
    if (off) {
      drawWrapped("Power (top right) turns it on", tx, 104, tw, 20, 3);
    } else if (p.app[0]) {
      drawWrapped(p.app, tx, 104, tw, 20, 2);
    }
  } else {
    const char* t = p.title[0] ? p.title : p.app;
    if (widestWord(t) > tw) {
      screen.setFreeFont(&FreeSansBold9pt7b);
      drawWrapped(t, tx, 50, tw, 17, 3);
    } else {
      drawWrapped(t, tx, 50, tw, 25, 2);
    }
    screen.setFreeFont(&FreeSansBold9pt7b);
    screen.setTextColor(kYellow, kBlack);
    drawWrapped(p.sub, tx, 102, tw, 20, 1);
    screen.setTextColor(kGrey, kBlack);
    drawWrapped(status, tx, 126, tw, 20, 1);
  }
  screen.setFreeFont(&FreeSansBold12pt7b);
  // The bar and the line below it: the time, or the volume.
  const int bx = 8, bw = 224, by = vw::kMusicBarY, bh = vw::kMusicBarH;
  const int textY = by + bh + 4;
  char left[40] = "", right[16] = "";
  int fill = -1;
  uint16_t fillColor = kWhite;
  if (tvVolume) {
    if (p.vol >= 0) {
      fill = p.muted ? 0 : bw * p.vol / 100;
      fillColor = kYellow;
    }
    if (p.muted) {
      strlcpy(left, "Muted", sizeof(left));
    } else if (p.vol >= 0) {
      snprintf(left, sizeof(left), "Volume %d%%", p.vol);
    } else {
      strlcpy(left, "Volume", sizeof(left));
    }
  } else if (!off && p.pos >= 0) {
    const int64_t pos = vw::trackPosition(p.pos, p.posAt, millis(), playing, p.dur);
    vw::formatTrackTime(pos, left, sizeof(left));
    if (p.dur > 0) {
      vw::formatTrackTime(p.dur, right, sizeof(right));
      fill = pos > 0 ? static_cast<int>(static_cast<int64_t>(bw) * pos / p.dur) : 0;
    }
  }
  if (fill >= 0) {
    screen.drawRect(bx, by, bw, bh, kGrey);
    if (fill > 0) screen.fillRect(bx, by, fill, bh, fillColor);
  }
  if (tvErrUntil) {
    snprintf(left, sizeof(left), "Not sent: %s", tvErr);
    right[0] = '\0';
  }
  screen.setTextColor(tvErrUntil ? kYellow : kWhite, kBlack);
  if (tvErrUntil) screen.setFreeFont(&FreeSansBold9pt7b);
  screen.drawString(left, bx, textY + (tvErrUntil ? 4 : 0));
  screen.setFreeFont(&FreeSansBold12pt7b);
  if (right[0]) {
    screen.setTextDatum(TR_DATUM);
    screen.drawString(right, bx + bw, textY);
    screen.setTextDatum(TL_DATUM);
  }
  for (int i = 0; i < 4; i++) drawMediaButton(i, tvVolume, tvPressed == i, playing, p.muted);
}

// ---- Brightness -------------------------------------------------------------------

void applyBacklight() {
  if (screenLocked && peekUntil == 0) return;  // the screen is off
  ledcWrite(kBlChannel, vw::backlightDuty(briPct));
}

// The backlight as PWM on GPIO 15, at the level kept in flash.
void setupBrightness() {
  screenPrefs.begin("screen", false);
  briAuto = screenPrefs.getBool("auto", true);
  briPct = screenPrefs.getUChar("pct", 60);
  if (briPct < 1 || briPct > 100) briPct = 60;
  ledcSetup(kBlChannel, 5000, 8);
  ledcAttachPin(TFT_BL, kBlChannel);
  applyBacklight();
  Serial.printf("EV brightness %d%%%s\n", briPct, briAuto ? " (auto)" : "");
}

// A tap on the Brightness screen: by hand (-, +) or automatic. Shown at once, sent soon.
void changeBrightness(int pct, bool autoNow, const char* why) {
  briPct = pct;
  briAuto = autoNow;
  briErr[0] = '\0';
  screenPrefs.putBool("auto", briAuto);
  screenPrefs.putUChar("pct", static_cast<uint8_t>(briPct));
  applyBacklight();
  briSendDue = millis() + kBriSendDelayMs;
  if (briSendDue == 0) briSendDue = 1;
  Serial.printf("EV %s: brightness %d%%%s\n", why, briPct, briAuto ? " (auto)" : "");
  dirty = true;
}

void runBrightness() {
  if (!briSendDue || static_cast<int32_t>(millis() - briSendDue) < 0) return;
  briSendDue = 0;
  if (!connected || !phoneHello) {
    briUnsent = true;
    return;
  }
  JsonDocument doc;
  doc["t"] = "brightness";
  doc["pct"] = briPct;
  doc["auto"] = briAuto;
  briId = sendTracked(doc, false);
  briAsked = true;
  briUnsent = false;
}

// Brightness: the level in large type, how it is set, a bar, - and +, and Auto.
void renderBright() {
  screen.fillSprite(kBlack);
  drawHeader(true, "Brightness");
  char big[8];
  snprintf(big, sizeof(big), "%d%%", briPct);
  screen.setFreeFont(&FreeSansBold24pt7b);
  screen.setTextDatum(MC_DATUM);
  screen.setTextColor(kWhite, kBlack);
  screen.drawString(big, 120, 72);
  screen.setFreeFont(&FreeSansBold9pt7b);
  screen.setTextColor(briErr[0] ? kYellow : kGrey, kBlack);
  char line[40];
  if (briErr[0]) {
    snprintf(line, sizeof(line), "Not sent: %s", briErr);
  } else {
    strlcpy(line, briAuto ? "Automatic: the phone's light" : "Set by hand", sizeof(line));
  }
  screen.drawString(line, 120, 106);
  screen.drawRect(8, 122, 224, 10, kGrey);
  screen.fillRect(8, 122, 224 * briPct / 100, 10, kYellow);
  // - and +
  for (int i = 0; i < 2; i++) {
    const int x = i == 0 ? 4 : 124, w = 112, y = vw::kBriBtnTop, h = vw::kBriBtnBottom - vw::kBriBtnTop;
    screen.drawRoundRect(x, y, w, h, 10, kWhite);
    screen.drawRoundRect(x + 1, y + 1, w - 2, h - 2, 9, kWhite);
    const int cx = x + w / 2, cy = y + h / 2;
    screen.fillRect(cx - 14, cy - 3, 28, 6, kWhite);
    if (i == 1) screen.fillRect(cx - 3, cy - 14, 6, 28, kWhite);
  }
  // Auto: yellow and thick while on.
  const int y = vw::kBriAutoTop, h = 238 - y;
  for (int k = 0; k < (briAuto ? 3 : 2); k++) {
    screen.drawRoundRect(4 + k, y + k, 232 - 2 * k, h - 2 * k, 10, briAuto ? kYellow : kWhite);
  }
  screen.setFreeFont(&FreeSansBold12pt7b);
  screen.setTextColor(briAuto ? kYellow : kWhite, kBlack);
  screen.drawString(briAuto ? "Auto: on" : "Auto: off", 120, y + h / 2);
  screen.setTextDatum(TL_DATUM);
}

// ---- Steps ------------------------------------------------------------------------

void setupSteps() {
  stepPrefs.begin("steps", false);
  stepGoal = stepPrefs.getUInt("goal", 10000);
  stepDayCount = stepPrefs.getUInt("count", 0);
  if (stepDayCount > vw::kStepDays ||
      stepPrefs.getBytes("days", stepDays, sizeof(stepDays)) != stepDayCount * sizeof(vw::StepDay)) {
    stepDayCount = 0;
  }
  for (StepSent& e : stepSent) e = {INT32_MIN, -1};
  stepsOk = bma.begin(Wire, BMA4XX_I2C_ADDR_SDO_HIGH, kPinI2cSda, kPinI2cScl) &&
            bma.configAccelerometer(OperationMode::NORMAL, AccelFullScaleRange::FS_2G, 100.0f,
                                    AccelBandwidth::OSR2_AVG2, AccelPerfMode::CIC_AVG_MODE) &&
            bma.enableStepCounter(true, 1, false);
  // The counter may still hold steps from before a restart: those were counted already.
  if (stepsOk) stepCounterLast = bma.getStepCount();
  Serial.printf("EV steps: sensor %s, %u days from flash, goal %lu\n", stepsOk ? "BMA423 ok" : "not found",
                static_cast<unsigned>(stepDayCount), static_cast<unsigned long>(stepGoal));
}

void saveSteps() {
  stepPrefs.putBytes("days", stepDays, stepDayCount * sizeof(vw::StepDay));
  stepPrefs.putUInt("count", stepDayCount);
  stepsChanged = false;
  stepsSavedAt = millis();
}

const vw::StepDay* stepsDay(int32_t day) {
  for (size_t i = 0; i < stepDayCount; i++) {
    if (stepDays[i].day == day) return &stepDays[i];
  }
  return nullptr;
}

uint32_t stepsToday() {
  if (!timeKnown) return 0;
  const vw::StepDay* d = stepsDay(vw::localDay(nowEpoch(), tzOffsetMin));
  return d ? vw::dayTotal(*d) : 0;
}

int32_t sentTotal(int32_t day) {
  for (const StepSent& e : stepSent) {
    if (e.day == day) return e.total;
  }
  return -1;
}

void markSent(int32_t day, int32_t total) {
  StepSent* slot = &stepSent[0];
  for (StepSent& e : stepSent) {
    if (e.day == day) {
      slot = &e;
      break;
    }
    if (e.day < slot->day) slot = &e;  // reuse the oldest
  }
  *slot = {day, total};
}

void onStepsAck(bool ok, const char* err) {
  stepsAsked = false;
  if (ok) {
    markSent(stepsAskDay, stepsAskTotal);
  } else if (strcmp(err, "unknown_type") == 0) {
    stepsUnsupported = true;  // until the next connect
  } else {
    stepsRetryAt = millis() + 60000;
  }
}

void sendStepDay(const vw::StepDay& d) {
  JsonDocument doc;
  doc["t"] = "steps";
  char date[12];
  vw::formatDay(d.day, date, sizeof(date));
  doc["date"] = date;
  JsonArray hours = doc["hours"].to<JsonArray>();
  for (uint16_t h : d.hours) hours.add(h);
  doc["total"] = vw::dayTotal(d);
  stepsAskId = sendTracked(doc, false);
  stepsAsked = true;
  stepsAskDay = d.day;
  stepsAskTotal = static_cast<int32_t>(vw::dayTotal(d));
  stepsSentAt = millis();
}

void runSteps() {
  static uint32_t lastRead = 0;
  if (!stepsOk || millis() - lastRead < 1000) return;
  lastRead = millis();
  const uint32_t counter = bma.getStepCount();
  const uint32_t n = vw::stepDelta(stepCounterLast, counter);
  stepCounterLast = counter;
  if (n > 0 || (stepsUnplaced > 0 && timeKnown)) {
    if (timeKnown) {
      const int64_t now = nowEpoch();
      vw::addSteps(stepDays, stepDayCount, vw::localDay(now, tzOffsetMin), vw::localHour(now, tzOffsetMin),
                   n + stepsUnplaced);
      stepsUnplaced = 0;
      stepsChanged = true;
      if (currentScreen == Screen::Steps) dirty = true;
    } else {
      stepsUnplaced += n;
    }
  }
  // Flash: every 5 minutes while walking, and at each new hour.
  const int hour = timeKnown ? vw::localHour(nowEpoch(), tzOffsetMin) : -1;
  if (stepsChanged && (millis() - stepsSavedAt > 5 * 60000UL || hour != stepsSavedHour)) {
    saveSteps();
    stepsSavedHour = hour;
  }
  if (!connected || !phoneHello || stepsAsked || stepsUnsupported) return;
  if (static_cast<int32_t>(millis() - stepsRetryAt) < 0) return;
  for (size_t i = 0; i < stepDayCount; i++) {
    const vw::StepDay& d = stepDays[i];
    const int32_t sent = sentTotal(d.day);
    if (sent == static_cast<int32_t>(vw::dayTotal(d))) continue;
    // Today changes all the time: once a minute is enough.
    if (i == stepDayCount - 1 && sent >= 0 && millis() - stepsSentAt < 60000) continue;
    return sendStepDay(d);
  }
}

// Steps: today's count, what is left to the goal (from the phone), a bar, and today's hours.
void renderSteps() {
  screen.fillSprite(kBlack);
  drawHeader(false, "Steps");
  screen.setTextDatum(TL_DATUM);
  if (!stepsOk) {
    screen.setFreeFont(&FreeSansBold12pt7b);
    screen.setTextColor(kWhite, kBlack);
    screen.drawString("No step sensor", 8, kListAreaTop + 12);
    return;
  }
  // Today by hour (the demo's, after serial D).
  const vw::StepDay* d = demoStepsOn ? &demoSteps
                                     : (timeKnown ? stepsDay(vw::localDay(nowEpoch(), tzOffsetMin)) : nullptr);
  const uint32_t today = d ? vw::dayTotal(*d) : 0;
  char num[16], line[40];
  vw::formatThousands(today, num, sizeof(num));
  screen.setFreeFont(&FreeSansBold24pt7b);
  screen.setTextColor(kWhite, kBlack);
  screen.setTextDatum(TC_DATUM);
  screen.drawString(num, 120, 52);
  screen.setFreeFont(&FreeSansBold12pt7b);
  const bool reached = today >= stepGoal;
  if (!timeKnown) {
    strlcpy(line, "Waiting for the time", sizeof(line));
  } else if (reached) {
    strlcpy(line, "Goal reached!", sizeof(line));
  } else {
    vw::formatThousands(stepGoal - today, num, sizeof(num));
    snprintf(line, sizeof(line), "%s to go", num);
  }
  screen.setTextColor(reached ? kYellow : kWhite, kBlack);
  screen.drawString(line, 120, 100);
  screen.setTextDatum(TL_DATUM);
  const int bx = 8, bw = 224, by = 128, bh = 10;
  screen.drawRect(bx, by, bw, bh, kGrey);
  const uint32_t fill = stepGoal ? (today >= stepGoal ? bw : bw * today / stepGoal) : 0;
  if (fill > 0) screen.fillRect(bx, by, static_cast<int>(fill), bh, reached ? kYellow : kWhite);
  screen.setFreeFont(&FreeSansBold9pt7b);
  screen.setTextColor(kGrey, kBlack);
  vw::formatThousands(stepGoal, num, sizeof(num));
  snprintf(line, sizeof(line), "Goal %s", num);
  screen.drawString(line, bx, by + bh + 4);
  // 24 bars, the current hour in yellow.
  const int nowHour = timeKnown ? vw::localHour(nowEpoch(), tzOffsetMin) : -1;
  const int cy = 166, ch = 54, cw = 9;
  uint32_t most = 100;
  if (d) {
    for (uint16_t h : d->hours) most = h > most ? h : most;
  }
  screen.drawFastHLine(bx, cy + ch, 24 * cw, kGrey);
  for (int h = 0; h < 24; h++) {
    const uint32_t v = d ? d->hours[h] : 0;
    const int bar = static_cast<int>(ch * v / most);
    if (bar > 0) screen.fillRect(bx + h * cw, cy + ch - bar, cw - 2, bar, h == nowHour ? kYellow : kWhite);
  }
  const char* labels[] = {"0", "6", "12", "18"};
  for (int k = 0; k < 4; k++) screen.drawString(labels[k], bx + k * 6 * cw, cy + ch + 3);
}

// The app a screen belongs to, for the drawer's highlight.
Screen appOf(Screen s) {
  switch (s) {
    case Screen::Light: return Screen::Venture;
    case Screen::Hours: return Screen::Weather;
    case Screen::Notif: return Screen::Notifs;
    case Screen::Camera: return Screen::Cameras;
    case Screen::Queue: return Screen::Music;
    case Screen::Player: return Screen::Tv;
    case Screen::Bright: return Screen::Clock;
    default: return s;
  }
}

// The drawer: the whole screen, one 80 px tile per app, so each is easy to hit. The open
// app is yellow with a thick frame (not color alone).
void drawDrawer() {
  screen.fillSprite(kBlack);
  screen.setTextDatum(MC_DATUM);
  const Screen open = appOf(currentScreen);
  const int c = vw::kDrawerCell;
  for (size_t i = 0; i < kAppCount; i++) {
    const int x = static_cast<int>(i % vw::kDrawerCols) * c, y = static_cast<int>(i / vw::kDrawerCols) * c;
    const bool here = kApps[i].screen == open;
    const uint16_t color = here ? kYellow : kWhite;
    for (int k = 0; k < (here ? 4 : 1); k++) screen.drawRoundRect(x + 2 + k, y + 2 + k, c - 4 - 2 * k, c - 4 - 2 * k, 10, here ? kYellow : kGrey);
    screen.setTextColor(color, kBlack);
    // One size for every name (mixed sizes look uneven); a name with a space in two lines.
    screen.setFreeFont(&FreeSansBold9pt7b);
    const char* name = kApps[i].name;
    const char* space = strchr(name, ' ');
    if (space) {
      char first[16];
      const size_t n = static_cast<size_t>(space - name) + 1;
      strlcpy(first, name, n < sizeof(first) ? n : sizeof(first));
      screen.drawString(first, x + c / 2, y + c / 2 - 11);
      screen.drawString(space + 1, x + c / 2, y + c / 2 + 11);
    } else {
      screen.drawString(name, x + c / 2, y + c / 2);
    }
  }
  screen.setTextDatum(TL_DATUM);
}

void render() {
  switch (currentScreen) {
    case Screen::Clock: renderClock(); break;
    case Screen::Light: renderLight(); break;
    case Screen::Weather: renderWeather(); break;
    case Screen::Hours: renderHours(); break;
    case Screen::Notifs: renderNotifs(); break;
    case Screen::Notif: renderNotif(); break;
    case Screen::Cameras: renderCameras(); break;
    case Screen::Camera: renderCamera(); break;
    case Screen::Find: renderFind(); break;
    case Screen::Music: renderMusic(); break;
    case Screen::Queue: renderQueue(); break;
    case Screen::Steps: renderSteps(); break;
    case Screen::Tv: renderTv(); break;
    case Screen::Bright: renderBright(); break;
    case Screen::Player: renderPlayer(); break;
    default: renderVenture(); break;
  }
  if (drawerOpen) drawDrawer();
  screen.pushSprite(0, 0);
  dirty = false;
}

// ---- Serial console -----------------------------------------------------------

// Prints the screen as base64 of run-length pairs (count 1-255, RGB332 pixel).
// The screen is mostly black, so this is ~20x smaller than raw pixels and the
// dump takes well under a second at 115200 baud (loop() is blocked meanwhile).
void dumpScreen() {
  static const char kB64[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
  // A 16-bit screen is sent as RGB332 too, so pictures lose colors in screenshots only.
  const bool deep = screen.getColorDepth() == 16;
  const auto* px8 = static_cast<const uint8_t*>(screen.getPointer());
  const auto* px16 = static_cast<const uint16_t*>(screen.getPointer());
  auto pixel = [&](size_t i) -> uint8_t {
    if (!deep) return px8[i];
    const uint16_t c = static_cast<uint16_t>((px16[i] << 8) | (px16[i] >> 8));  // stored byte-swapped
    return static_cast<uint8_t>(((c & 0xE000) >> 8) | ((c & 0x0700) >> 6) | ((c & 0x0018) >> 3));
  };
  const size_t total = 240 * 240;
  Serial.printf("#SHOT 240 240 rgb332-rle %u\n", static_cast<unsigned>(total));
  char out[80];
  size_t o = 0;
  uint8_t pend[3];
  size_t np = 0;
  auto flush3 = [&](bool final) {
    if (np == 0) return;
    const uint32_t v = (pend[0] << 16) | ((np > 1 ? pend[1] : 0) << 8) | (np > 2 ? pend[2] : 0);
    out[o++] = kB64[(v >> 18) & 63];
    out[o++] = kB64[(v >> 12) & 63];
    out[o++] = np > 1 ? kB64[(v >> 6) & 63] : '=';
    out[o++] = np > 2 ? kB64[v & 63] : '=';
    np = 0;
    if (o >= 76 || final) {
      out[o++] = '\n';
      Serial.write(reinterpret_cast<uint8_t*>(out), o);
      o = 0;
    }
  };
  auto put = [&](uint8_t b) {
    pend[np++] = b;
    if (np == 3) flush3(false);
  };
  for (size_t i = 0; i < total;) {
    size_t run = 1;
    const uint8_t v = pixel(i);
    while (i + run < total && run < 255 && pixel(i + run) == v) run++;
    put(static_cast<uint8_t>(run));
    put(v);
    i += run;
  }
  flush3(true);
  if (o) {
    out[o++] = '\n';
    Serial.write(reinterpret_cast<uint8_t*>(out), o);
  }
  Serial.println("#END");
}

void printStatus() {
  Serial.printf("EV status: %s, connected=%d hello=%d mtu=%u lights=%u notifs=%u bat=%d touch=%d locked=%d\n", deviceName, connected,
                phoneHello, mtu, static_cast<unsigned>(entityCount), static_cast<unsigned>(notifCount),
                batteryPercent(), touchOk, screenLocked);
  Serial.printf("EV steps: sensor %s, counter %lu, today %lu, goal %lu, %u days kept\n", stepsOk ? "ok" : "missing",
                static_cast<unsigned long>(stepCounterLast), static_cast<unsigned long>(stepsToday()),
                static_cast<unsigned long>(stepGoal), static_cast<unsigned>(stepDayCount));
}

// Serial "D [epoch tz_min]": feeds sample messages through handleMessage() as if
// the phone had sent them, so the screens can be checked and screenshotted
// without a Bluetooth link. Ids from 60000 up; nothing is sent back unconnected.
void loadDemo(const char* args) {
  static uint16_t demoId = 60000;
  long long epoch = 0;
  int tz = 0;
  static char msg[4096];
  auto feed = [&](const char* json) {
    const int n = snprintf(msg, sizeof(msg), json, demoId++);
    handleMessage(msg, static_cast<size_t>(n));
  };
  if (sscanf(args, "%lld %d", &epoch, &tz) >= 1) {
    snprintf(msg, sizeof(msg), "{\"t\":\"time\",\"id\":%u,\"epoch\":%lld,\"tz_offset_min\":%d}", demoId++, epoch, tz);
    handleMessage(msg, strlen(msg));
  }
  feed("{\"t\":\"entities\",\"id\":%u,\"items\":["
       "{\"eid\":\"light.kitchen\",\"name\":\"Kitchen\",\"kind\":\"light\",\"dim\":true,\"ct\":true,\"rgb\":true},"
       "{\"eid\":\"light.bedroom\",\"name\":\"Bedroom\",\"kind\":\"light\",\"dim\":true},"
       "{\"eid\":\"lock.front_door\",\"name\":\"Front Door\",\"kind\":\"lock\",\"dim\":false},"
       "{\"eid\":\"switch.coffee_maker\",\"name\":\"Coffee Maker\",\"kind\":\"switch\",\"dim\":false},"
       "{\"eid\":\"light.porch\",\"name\":\"Porch\",\"kind\":\"light\",\"dim\":false}]}");
  feed("{\"t\":\"state\",\"id\":%u,\"eid\":\"light.kitchen\",\"on\":true,\"bri\":40}");
  feed("{\"t\":\"state\",\"id\":%u,\"eid\":\"light.bedroom\",\"on\":false}");
  feed("{\"t\":\"state\",\"id\":%u,\"eid\":\"lock.front_door\",\"on\":true,\"st\":\"locked\"}");
  feed("{\"t\":\"state\",\"id\":%u,\"eid\":\"switch.coffee_maker\",\"on\":false}");
  feed("{\"t\":\"state\",\"id\":%u,\"eid\":\"light.porch\",\"on\":true}");
  // Notifications 8 and 2 minutes before the demo time (ts 1 without one).
  const long long ts = epoch > 0 ? epoch - 480 : 1;
  int len = snprintf(msg, sizeof(msg),
                     "{\"t\":\"notify\",\"id\":%u,\"title\":\"Washer\",\"body\":\"Cycle finished\",\"prio\":0,"
                     "\"tag\":\"washer\",\"ts\":%lld}",
                     demoId++, ts);
  handleMessage(msg, static_cast<size_t>(len));
  len = snprintf(msg, sizeof(msg),
                 "{\"t\":\"notify\",\"id\":%u,\"title\":\"Front door opened\",\"body\":\"Someone opened the "
                 "front door while the alarm was set to Away. The hallway camera saw one person. The door closed "
                 "again after 40 seconds and is now locked. Open Home Assistant for the camera clip.\",\"prio\":0,"
                 "\"tag\":\"door\",\"ts\":%lld}",
                 demoId++, epoch > 0 ? epoch - 120 : 1);
  handleMessage(msg, static_cast<size_t>(len));
  feed("{\"t\":\"weather\",\"id\":%u,\"cond\":\"Partly cloudy\",\"temp\":21,\"unit\":\"C\",\"days\":["
       "{\"d\":\"Today\",\"cond\":\"Rain\",\"hi\":24,\"lo\":15,\"pop\":80},"
       "{\"d\":\"Wed\",\"cond\":\"Storms, rain\",\"hi\":20,\"lo\":-3,\"pop\":60},"
       "{\"d\":\"Thu\",\"cond\":\"Sleet\",\"hi\":2,\"lo\":-4,\"pop\":30},"
       "{\"d\":\"Fri\",\"cond\":\"Sunny\",\"hi\":8,\"lo\":-2},"
       "{\"d\":\"Sat\",\"cond\":\"Partly cloudy\",\"hi\":10,\"lo\":1},"
       "{\"d\":\"Sun\",\"cond\":\"Heavy rain\",\"hi\":12,\"lo\":6,\"pop\":90},"
       "{\"d\":\"Mon\",\"cond\":\"Cloudy\",\"hi\":11,\"lo\":5,\"pop\":10}]}");
  // Hours for today (from 14:00) and Wednesday; the other days have none.
  static const char* const kConds[] = {"Rain", "Heavy rain", "Cloudy", "Partly cloudy", "Clear"};
  for (int day = 0; day < 2; day++) {
    int n = snprintf(msg, sizeof(msg), "{\"t\":\"hourly\",\"id\":%u,\"day\":%d,\"hours\":[", demoId++, day);
    for (int h = day == 0 ? 14 : 0; h < 24; h++) {
      n += snprintf(msg + n, sizeof(msg) - n, "%s{\"h\":%d,\"cond\":\"%s\",\"temp\":%d,\"pop\":%d}",
                    msg[n - 1] == '[' ? "" : ",", h, kConds[(h + day) % 5], 18 - (h % 12), (h * 7 + day * 30) % 100);
    }
    n += snprintf(msg + n, sizeof(msg) - n, "]}");
    handleMessage(msg, static_cast<size_t>(n));
  }
  // Cameras with test patterns instead of pictures (no phone needed).
  feed("{\"t\":\"cameras\",\"id\":%u,\"items\":[{\"eid\":\"camera.front_door\",\"name\":\"Front door\"},"
       "{\"eid\":\"camera.driveway\",\"name\":\"Driveway\"},{\"eid\":\"camera.back_yard\",\"name\":\"Back yard\"}]}");
  if (camerasOk) {
    auto pattern = [](uint16_t* px, int w, int h, int k) {
      for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
          const uint8_t r = static_cast<uint8_t>((x * 255 / w + k * 80) & 0xFF), g = static_cast<uint8_t>(y * 255 / h);
          const uint8_t b = static_cast<uint8_t>(((x / 16 + y / 16) % 2) ? 200 : 40);
          px[y * w + x] = static_cast<uint16_t>(((r & 0xF8) << 8) | ((g & 0xFC) << 3) | (b >> 3));
        }
      }
    };
    for (size_t i = 0; i + 1 < camCount; i++) {  // the last one stays without a picture
      Picture& t = cams[i].thumb;
      if (!t.px) t.px = static_cast<uint16_t*>(ps_malloc(vw::kThumbW * vw::kThumbH * 2));
      if (!t.px) break;
      pattern(t.px, vw::kThumbW, vw::kThumbH, static_cast<int>(i));
      t.has = true;
      t.ts = epoch > 0 ? epoch - 60 : 0;
      t.state = PicState::Idle;
    }
    if (camCount > 0) {
      strlcpy(fullEid, cams[0].eid, sizeof(fullEid));
      pattern(full.px, vw::kFullSide, vw::kFullSide, 0);
      full.has = true;
      full.ts = epoch > 0 ? epoch - 30 : 0;
      full.state = PicState::Idle;
    }
    // A real JPEG for the first camera, through the "img" path (base64, decode).
    const int n = snprintf(msg, sizeof(msg),
                           "{\"t\":\"img\",\"id\":%u,\"eid\":\"camera.front_door\",\"w\":112,\"h\":63,"
                           "\"part\":0,\"parts\":1,\"ts\":%lld,\"data\":\"%s\"}",
                           demoId++, epoch > 0 ? epoch - 60 : 0LL, kDemoThumbB64);
    if (n > 0 && n < static_cast<int>(sizeof(msg))) handleMessage(msg, static_cast<size_t>(n));
  }
  // A song, with made-up album art (the phone would send a JPEG).
  feed("{\"t\":\"media\",\"id\":%u,\"active\":true,\"access\":true,\"app\":\"Music\","
       "\"title\":\"Demo song with a longer title\",\"artist\":\"Demo artist\",\"playing\":true,"
       "\"pos\":61000,\"dur\":215000,\"vol\":40,\"muted\":false,\"art\":\"demo\"}");
  if (camerasOk) {
    if (!art.px) art.px = static_cast<uint16_t*>(ps_malloc(vw::kArtSide * vw::kArtSide * 2));
    if (art.px) {
      for (int y = 0; y < vw::kArtSide; y++) {
        for (int x = 0; x < vw::kArtSide; x++) {
          const bool ring = abs((x - 48) * (x - 48) + (y - 48) * (y - 48) - 900) < 200;
          const uint8_t r = static_cast<uint8_t>(ring ? 255 : 40 + x * 2), g = static_cast<uint8_t>(ring ? 220 : 20);
          const uint8_t b = static_cast<uint8_t>(ring ? 0 : 80 + y);
          art.px[y * vw::kArtSide + x] = static_cast<uint16_t>(((r & 0xF8) << 8) | ((g & 0xFC) << 3) | (b >> 3));
        }
      }
      art.has = true;
      art.state = PicState::Idle;
      strlcpy(artKey, "demo", sizeof(artKey));
    }
  }
  // Two Shields: one playing a show, one off.
  feed("{\"t\":\"players\",\"id\":%u,\"items\":["
       "{\"eid\":\"media_player.living_room_shield\",\"name\":\"Living room\",\"st\":\"playing\","
       "\"app\":\"Netflix\",\"title\":\"Chapter 3\",\"sub\":\"House of Cards S1 E3\",\"pos\":1260000,"
       "\"dur\":3120000,\"vol\":35,\"muted\":false},"
       "{\"eid\":\"media_player.bedroom_shield\",\"name\":\"Bedroom\",\"st\":\"off\",\"vol\":20,\"muted\":false}]}");
  // Today's steps up to now, for the Steps screen only: not counted, saved or sent.
  if (timeKnown) {
    const int64_t now = nowEpoch();
    const int32_t day = vw::localDay(now, tzOffsetMin);
    const int hourNow = vw::localHour(now, tzOffsetMin);
    const uint16_t pattern[24] = {0, 0, 0, 0, 0, 0, 0, 350, 1200, 640, 210, 380, 1500, 420, 260, 300, 900, 1700, 600, 400, 250, 120, 40, 0};
    demoSteps.day = day;
    for (int h = 0; h < 24; h++) demoSteps.hours[h] = h <= hourNow ? pattern[h] : 0;
    demoStepsOn = true;
  }
  Serial.println("EV demo loaded");
}

void handleSerial() {
  while (Serial.available()) {
    const char c = static_cast<char>(Serial.read());
    if (c != '\n' && c != '\r') {
      if (serialLine.length() < 32) serialLine += c;
      continue;
    }
    serialLine.trim();
    if (serialLine != "i" && serialLine != "s" && serialLine != "r" && serialLine != "c" && serialLine != "C") {
      markActivity();  // not for read-only commands, nor the drain counters
    }  // not for read-only commands
    if (serialLine == "t") {
      requestToggle("serial");
    } else if (serialLine == "s") {
      if (dirty) render();
      dumpScreen();
    } else if (serialLine == "i") {
      printStatus();
    } else if (serialLine == "c") {
      drainReport();
    } else if (serialLine == "C") {
      drainReset();
    } else if (serialLine == "b") {
      onButtonPress("serial");  // like one side-button press
    } else if (serialLine == "n") {
      onLongPress("serial");  // like a long press
    } else if (serialLine.startsWith("D")) {
      loadDemo(serialLine.c_str() + 1);
    } else if (serialLine == "r") {
      Serial.printf("EV touch chip 0x%02X vendor 0x%02X mode %d points %d\n", touchReg(0xA3), touchReg(0xA8),
                    touchReg(0xA4), touchReg(0x02));
    } else if (serialLine.startsWith("T ") || serialLine.startsWith("H ")) {
      int x = 0, y = 0;
      if (sscanf(serialLine.c_str() + 2, "%d %d", &x, &y) == 2) {
        if (serialLine[0] == 'T') {
          onGesture(vw::Gesture::Tap, x, y, "serial");
        } else {
          onTouchLongPress(x, y, "serial");
        }
      }
    } else if (serialLine == "u") {
      onGesture(vw::Gesture::SwipeUp, 120, 200, "serial");
    } else if (serialLine == "v") {
      onGesture(vw::Gesture::SwipeDown, 120, 100, "serial");
    } else if (serialLine == "p") {
      onGesture(vw::Gesture::Tap, 120, kListTop + static_cast<int>(sel - listTop) * kRowH + kRowH / 2,
                "serial");  // tap the selected row
    } else if (serialLine == "w") {
      onGesture(vw::Gesture::SwipeLeft, 200, 120, "serial");
    } else if (serialLine == "m") {
      if (!screenLocked) setDrawer(!drawerOpen, "serial");
    } else if (serialLine == "d") {
      onButtonPress("serial");  // like a double press
      onButtonPress("serial");
    } else if (serialLine == "h") {
      Serial.println("EV commands: t = toggle selected item, b = button press, n = long press (lock/unlock), r = touch chip registers, D [epoch tz] = demo data, u/v = swipe up/down, p = tap control, T x y = tap at, H x y = long touch at, w = swipe sideways, d = double press, m = menu (drawer), s = screenshot, i = status, c = battery drain per state, C = reset drain counters");
    }
    serialLine = "";
  }
}

const char* screenName(Screen s) {
  switch (s) {
    case Screen::Clock: return "clock";
    case Screen::Venture: return "venture";
    case Screen::Light: return "light";
    case Screen::Weather: return "weather";
    case Screen::Hours: return "hours";
    case Screen::Notifs: return "notifications";
    case Screen::Notif: return "notification";
    case Screen::Cameras: return "cameras";
    case Screen::Camera: return "camera";
    case Screen::Find: return "find phone";
    case Screen::Music: return "music";
    case Screen::Queue: return "queue";
    case Screen::Steps: return "steps";
    case Screen::Tv: return "tv";
    case Screen::Player: return "player";
    case Screen::Bright: return "brightness";
  }
  return "?";
}

// A notification that was read is cleared from the watch when its screen is left
// (back, a swipe, a double press). Locking doesn't leave it.
void clearReadNotif() {
  size_t w = 0;
  for (size_t r = 0; r < notifCount; r++) {
    if (notifs[r].seq == notifOpenSeq) {
      Serial.printf("EV notification read, cleared: %s\n", notifs[r].title);
      continue;
    }
    if (w != r) notifs[w] = notifs[r];
    w++;
  }
  notifCount = w;
  notifOpenSeq = 0;
}

void showScreen(Screen to, const char* why) {
  if (currentScreen == Screen::Notif && to != Screen::Notif) clearReadNotif();
  currentScreen = to;
  drawerOpen = false;
  if (to == Screen::Venture || to == Screen::Notifs || to == Screen::Notif) unseenNotification = false;
  Serial.printf("EV %s: %s screen\n", why, screenName(to));
  dirty = true;
}

// A double press or a sideways swipe: a screen opened from an app goes back to it;
// the clock opens the Venture screen; any other app goes back to the clock.
void switchScreen(const char* why) {
  switch (currentScreen) {
    case Screen::Light:
    case Screen::Clock: showScreen(Screen::Venture, why); break;
    case Screen::Hours: showScreen(Screen::Weather, why); break;
    case Screen::Notif: showScreen(notifReturn, why); break;
    case Screen::Camera: showScreen(Screen::Cameras, why); break;
    case Screen::Queue: showScreen(Screen::Music, why); break;
    case Screen::Player: showScreen(Screen::Tv, why); break;
    case Screen::Bright: showScreen(Screen::Clock, why); break;
    default: showScreen(Screen::Clock, why); break;
  }
}

void setDrawer(bool open, const char* why) {
  if (drawerOpen == open) return;
  drawerOpen = open;
  Serial.printf("EV %s: drawer %s\n", why, open ? "open" : "closed");
  dirty = true;
}

void openApp(Screen app, const char* why) {
  if (app == Screen::Weather) weatherFirst = 0;
  if (app == Screen::Notifs) notifsFirst = 0;
  if (app == Screen::Cameras) camFirst = 0;
  if (app == Screen::Music) musicVolume = false;
  if (app == Screen::Tv) tvFirst = 0;
  showScreen(app, why);
  if (app == Screen::Cameras) wantStaleThumbs();
}

// ---- Picture requests: one at a time ---------------------------------------------

void wantPicture(Picture& p) {
  p.state = connected && phoneHello ? PicState::Wanted : PicState::NoPhone;
  dirty = true;
}

// List pictures that are missing or more than kThumbStaleS old.
void wantStaleThumbs() {
  const int64_t now = nowEpoch();
  for (size_t i = 0; i < camCount; i++) {
    Picture& p = cams[i].thumb;
    if (p.state == PicState::Wanted || p.state == PicState::Loading) continue;
    if (!p.has || (now > 0 && p.ts > 0 && now - p.ts > kThumbStaleS)) wantPicture(p);
  }
}

void openCamera(size_t i) {
  if (i >= camCount) return;
  camOpen = i;
  if (strcmp(fullEid, cams[i].eid) != 0) {
    strlcpy(fullEid, cams[i].eid, sizeof(fullEid));
    full.has = false;  // the buffer holds another camera
  }
  wantPicture(full);
  showScreen(Screen::Camera, "camera");
}

void sendSnap(const char* eid, int w, int h, Picture& p) {
  JsonDocument doc;
  doc["t"] = "snap";
  doc["eid"] = eid;
  doc["w"] = w;
  doc["h"] = h;
  snapId = sendTracked(doc, false);
  snapBusy = true;
  snapAt = millis();
  snapW = w;
  snapH = h;
  strlcpy(snapEid, eid, sizeof(snapEid));
  p.state = PicState::Loading;
  dirty = true;
}

void runCameras() {
  if (snapBusy && millis() - snapAt > kSnapTimeoutMs) onSnapFailed("no picture in 20 s");
  if (snapBusy || !connected || !phoneHello || !jpg) return;
  if (currentScreen == Screen::Music) {
    // The art of another song than the one shown (or none yet): ask for the current one.
    if (media.active && media.art[0] && strcmp(artKey, media.art) != 0 && art.state != PicState::Loading) {
      strlcpy(artKey, media.art, sizeof(artKey));
      art.has = false;
      return sendSnap(kArtEid, vw::kArtSide, vw::kArtSide, art);
    }
    if (art.state == PicState::Wanted) return sendSnap(kArtEid, vw::kArtSide, vw::kArtSide, art);
  }
  if (currentScreen == Screen::Player && playerOpen < playerCount) {
    const Player& p = players[playerOpen];
    const bool other = strcmp(tvArtEid, p.eid) != 0 || strcmp(tvArtKey, p.art) != 0;
    if (!vw::playerIsOff(p.st) && p.art[0] && other && tvArt.state != PicState::Loading) {
      strlcpy(tvArtEid, p.eid, sizeof(tvArtEid));
      strlcpy(tvArtKey, p.art, sizeof(tvArtKey));
      tvArt.has = false;
      return sendSnap(p.eid, vw::kArtSide, vw::kArtSide, tvArt);
    }
  }
  if (camCount == 0) return;
  if (currentScreen == Screen::Camera && full.state == PicState::Wanted && fullEid[0]) {
    return sendSnap(fullEid, vw::kFullSide, vw::kFullSide, full);
  }
  for (size_t k = 0; k < camCount; k++) {  // the ones on screen first
    const size_t i = (camFirst + k) % camCount;
    if (cams[i].thumb.state == PicState::Wanted) {
      return sendSnap(cams[i].eid, vw::kThumbW, vw::kThumbH, cams[i].thumb);
    }
  }
}

void openNotif(size_t i, Screen from) {
  if (i >= notifCount) return;
  notifOpenSeq = notifs[i].seq;
  notifLineFirst = 0;
  notifReturn = from;
  showScreen(Screen::Notif, "notification");
}

void openHours(size_t day) {
  if (day >= weatherDayCount) return;
  hoursDay = day;
  hoursFirst = 0;
  showScreen(Screen::Hours, "forecast day");
}

// Locked, a double press lights the clock for wakeSeconds; nothing else reacts.
void peek(const char* source) {
  if (peekUntil == 0) {
    drainCheckpoint();
    screenBeforePeek = currentScreen;
    currentScreen = Screen::Clock;
    peekUntil = millis() + wakeSeconds * 1000UL;
    displayOn();
  } else {
    peekUntil = millis() + wakeSeconds * 1000UL;  // again: keep it on longer
  }
  if (peekUntil == 0) peekUntil = 1;
  Serial.printf("EV double press (%s) while locked: screen on for %u s\n", source, wakeSeconds);
}

void runAutoLock() {
  if (screenLocked || autoLockSeconds == 0) return;
  if (millis() - lastActivity >= autoLockSeconds * 1000UL) {
    Serial.printf("EV idle for %u s\n", autoLockSeconds);
    setLocked(true, "idle");
  }
}

void runPeekTimer() {
  if (peekUntil != 0 && static_cast<int32_t>(millis() - peekUntil) >= 0) {
    drainCheckpoint();
    endPeek();
    displayOff();
    Serial.println("EV peek over: screen off");
  }
}

void onButtonPress(const char* source) {
  if (!screenLocked) markActivity();
  if (screenLocked) {
    if (pressPending && millis() - firstPressAt < kDoublePressMs) {
      pressPending = false;
      peek(source);
    } else {
      pressPending = true;  // a single press stays ignored (runButtonTimer)
      firstPressAt = millis();
      Serial.printf("EV press (%s) ignored: locked\n", source);
    }
    return;
  }
  if (pressPending && millis() - firstPressAt < kDoublePressMs) {
    pressPending = false;
    switchScreen("double press");
    return;
  }
  pressPending = true;
  firstPressAt = millis();
  Serial.printf("EV press (%s)\n", source);
}

// A press with no second one within kDoublePressMs is a single press.
void runButtonTimer() {
  if (pressPending && millis() - firstPressAt >= kDoublePressMs) {
    pressPending = false;
    if (!screenLocked) requestToggle("button");
  }
  if (confirmIdx >= 0 && millis() > confirmUntil) {  // "Press again" timed out
    confirmIdx = -1;
    Serial.println("EV unlock not confirmed");
    dirty = true;
  }
}

// Move the selection by delta (+1 next, -1 previous), wrapping around.
void selectItem(int delta, const char* how) {
  if (entityCount == 0) return;
  const int n = static_cast<int>(entityCount);
  sel = static_cast<size_t>(((static_cast<int>(sel) + delta) % n + n) % n);
  confirmIdx = -1;
  cmdUi = CmdUi::None;
  Serial.printf("EV %s: item %u of %u %s\n", how, static_cast<unsigned>(sel + 1), static_cast<unsigned>(entityCount),
                entities[sel].eid);
  dirty = true;
}

// Long press: on the clock, open the Venture screen; there, select the next item.
// Locked, the FT6336 goes into deep sleep (~0.1 mA instead of ~3-4 mA, LilyGO's
// focaltech.h). Only a reset wakes it, and it reads zeros for ~300 ms after one
// (see setupTouch()). Unlocking is always the button, never touch, so that's safe.
bool touchAsleep = false;
bool touchWaking = false;
uint32_t touchWakeAt = 0;

void touchWrite(uint8_t reg, uint8_t val) {
  Wire1.beginTransmission(kTouchAddr);
  Wire1.write(reg);
  Wire1.write(val);
  Wire1.endTransmission();
}

void touchSleep() {
  if (!touchOk || touchAsleep) return;
  touchWrite(0xA5, 0x03);  // FT6336 power mode register: deep sleep
  touchAsleep = true;
  touchWaking = false;
  Serial.println("EV touch: deep sleep");
}

void touchWake() {
  if (!touchOk || !touchAsleep) return;
  digitalWrite(kPinTouchRst, LOW);
  delay(20);  // as setupTouch()
  digitalWrite(kPinTouchRst, HIGH);
  touchAsleep = false;
  touchWaking = true;  // pollTouch() waits 300 ms; a reset restores the boot defaults
  touchWakeAt = millis();
  Serial.println("EV touch: reset, ready in 300 ms");
}

// Long press of the button: lock (screen off, touch and presses ignored) or unlock
// (screen on, back where it was). The panel sleeps and its backlight (GPIO 15) is off.
// The backlight rail (AXP202 LDO2) is off too, as LilyGO's closeBL() / openBL() do.
void displayOff() {
  ledcWrite(kBlChannel, 0);
  tft.writecommand(0x10);  // ST7789 SLPIN
  if (axpOk) axp.setPowerOutPut(AXP202_LDO2, AXP202_OFF);
}

void displayOn() {
  if (axpOk) axp.setPowerOutPut(AXP202_LDO2, AXP202_ON);  // still 3.3 V from setupPower()
  tft.writecommand(0x11);  // SLPOUT; the panel needs ~120 ms before drawing
  delay(120);
  dirty = true;
  render();
  applyBacklight();
}

void endPeek() {
  if (peekUntil == 0) return;
  peekUntil = 0;
  currentScreen = screenBeforePeek;
}

void setLocked(bool lock, const char* source) {
  if (lock == screenLocked) return;
  drainCheckpoint();
  if (!lock) touchWake();  // first, so its 300 ms overlaps displayOn()'s 120 ms
  const bool wasOn = !screenLocked || peekUntil != 0;
  endPeek();
  screenLocked = lock;
  pressPending = false;
  touchDown = false;
  drawerOpen = false;
  if (lock) {
    confirmIdx = -1;  // an unlock waiting for its second press is dropped
    displayOff();
    touchSleep();
  } else if (wasOn) {
    dirty = true;  // already lit by a peek: just redraw the screen we came from
  } else {
    displayOn();
  }
  if (!lock) markActivity();
  Serial.printf("EV %s: %s\n", source, lock ? "locked, screen off" : "unlocked, screen on");
  if (connected && linkSettleAt == 0) setLinkMode(lock);
}

void onLongPress(const char* source) {
  char why[32];
  snprintf(why, sizeof(why), "long press (%s)", source);
  setLocked(!screenLocked, why);
}

// Lines the Notification screen has for the one open now (for scrolling).
size_t notifLineCount() {
  const Notif* n = findNotif(notifOpenSeq);
  if (!n) return 0;
  static NotifLine lines[kNotifMaxLines];
  size_t titleLines = 0;
  return layoutNotif(*n, lines, &titleLines);
}

// Swipe up shows what is below (the next page), swipe down what is above.
void scrollScreen(int pages) {
  switch (currentScreen) {
    case Screen::Weather: weatherFirst = vw::scrollList(weatherFirst, weatherDayCount, kListVisible, pages); break;
    case Screen::Hours:
      hoursFirst = vw::scrollList(hoursFirst, weatherHourCount[hoursDay], kListVisible, pages);
      break;
    case Screen::Notifs: notifsFirst = vw::scrollList(notifsFirst, notifCount, kListVisible, pages); break;
    case Screen::Cameras: camFirst = vw::scrollList(camFirst, camCount, vw::kCamVisible, pages); break;
    case Screen::Tv: tvFirst = vw::scrollList(tvFirst, playerCount, vw::kTvVisible, pages); break;
    case Screen::Queue: queueFirst = vw::scrollList(queueFirst, queueCount, kListVisible, pages); break;
    case Screen::Notif:
      notifLineFirst = vw::scrollList(notifLineFirst, notifLineCount(), kNotifVisible, pages, 2);
      break;
    default: return;
  }
  dirty = true;
}

// The drawer is open: tap an app to open it; any swipe closes it.
void onDrawerGesture(vw::Gesture g, int x, int y) {
  if (g != vw::Gesture::Tap) return setDrawer(false, vw::gestureName(g));
  const int hit = vw::drawerHit(x, y, kAppCount);
  if (hit < 0) return setDrawer(false, "tap");
  if (hit >= 0) openApp(kApps[hit].screen, "drawer");
}

// Clock: the menu button opens the drawer, the weather opens the Weather app, the
// "New: ..." line opens that notification; any other tap or a sideways swipe opens
// the Venture screen.
// Venture screen: the menu button, the notification line opens the newest one,
// swipe up for the next control, down for the previous one, tap a control to
// toggle it, swipe sideways for the clock.
// Weather, Notifications: tap a row to open it, swipe up and down to scroll.
// Light, Hours, Notification: the header goes back, as does a sideways swipe.
void onGesture(vw::Gesture g, int x, int y, const char* source) {
  Serial.printf("EV %s (%s) at %d,%d\n", vw::gestureName(g), source, x, y);
  if (g == vw::Gesture::None || screenLocked) return;
  pressPending = false;
  if (drawerOpen) return onDrawerGesture(g, x, y);
  const bool sideways = g == vw::Gesture::SwipeLeft || g == vw::Gesture::SwipeRight;
  const bool tap = g == vw::Gesture::Tap;
  // On a camera, sideways swipes go through the cameras; everywhere else they go back.
  if (sideways && currentScreen == Screen::Camera && camCount > 1) {
    const bool next = g == vw::Gesture::SwipeLeft;  // like turning a page
    return openCamera(next ? (camOpen + 1) % camCount : (camOpen + camCount - 1) % camCount);
  }
  // On a player, sideways swipes go through the players.
  if (sideways && currentScreen == Screen::Player && playerCount > 1) {
    const bool next = g == vw::Gesture::SwipeLeft;
    return openPlayer(next ? (playerOpen + 1) % playerCount : (playerOpen + playerCount - 1) % playerCount,
                      next ? "swipe left" : "swipe right");
  }
  if (sideways) return switchScreen(vw::gestureName(g));
  switch (currentScreen) {
    case Screen::Clock:
      if (g == vw::Gesture::SwipeDown) return showScreen(Screen::Bright, "swipe down");
      if (!tap) return;
      if (vw::inMenuButton(x, y)) return setDrawer(true, "menu");
      if (y >= clockNewTop && notifCount > 0) return openNotif(0, Screen::Clock);
      if (weatherKnown && y >= kClockWeatherTop) return openApp(Screen::Weather, "tap on the weather");
      return switchScreen("tap");
    case Screen::Light:
      if (tap) onDetailTap(x, y);
      return;
    case Screen::Weather:
    case Screen::Notifs: {
      if (!tap) return scrollScreen(g == vw::Gesture::SwipeUp ? 1 : -1);
      if (vw::inMenuButton(x, y)) return setDrawer(true, "menu");
      const bool weather = currentScreen == Screen::Weather;
      const int i = vw::rowAt(y, kListAreaTop, kListRowH, weather ? weatherFirst : notifsFirst, kListVisible,
                              weather ? weatherDayCount : notifCount);
      if (i < 0) return;
      if (weather) return openHours(static_cast<size_t>(i));
      return openNotif(static_cast<size_t>(i), Screen::Notifs);
    }
    case Screen::Hours:
    case Screen::Notif:
      if (!tap) return scrollScreen(g == vw::Gesture::SwipeUp ? 1 : -1);
      if (y < vw::kHeaderH) switchScreen("back");
      return;
    case Screen::Cameras: {
      if (!tap) return scrollScreen(g == vw::Gesture::SwipeUp ? 1 : -1);
      if (vw::inMenuButton(x, y)) return setDrawer(true, "menu");
      const int i = vw::rowAt(y, kListAreaTop, vw::kCamRowH, camFirst, vw::kCamVisible, camCount);
      if (i < 0) return;
      const int rowTop = kListAreaTop + (i - static_cast<int>(camFirst)) * vw::kCamRowH;
      if (vw::cameraRowHit(x, y - rowTop) == vw::CamHit::Refresh) {
        Serial.printf("EV refresh %s\n", cams[i].eid);
        wantPicture(cams[i].thumb);
      } else {
        openCamera(static_cast<size_t>(i));
      }
      return;
    }
    case Screen::Camera:
      if (camCount == 0) return;
      if (g == vw::Gesture::SwipeUp) return openCamera((camOpen + 1) % camCount);
      if (g == vw::Gesture::SwipeDown) return openCamera((camOpen + camCount - 1) % camCount);
      switch (vw::cameraViewHit(x, y)) {
        case vw::CamViewHit::Back: return switchScreen("back");
        case vw::CamViewHit::Refresh:
          Serial.printf("EV refresh %s (full screen)\n", fullEid);
          return wantPicture(full);
        default: return;
      }
    case Screen::Music:
      if (g == vw::Gesture::SwipeUp) return openQueue("swipe up");
      if (!tap) return;
      if (vw::inMenuButton(x, y)) return setDrawer(true, "menu");
      if (y >= vw::kHeaderH && y < vw::kMusicBarY - 4) return openQueue("tap on the song");
      onMusicButton(vw::musicButtonAt(x, y));
      return;
    case Screen::Queue: {
      if (!tap) return scrollScreen(g == vw::Gesture::SwipeUp ? 1 : -1);
      if (y < vw::kHeaderH) return switchScreen("back");
      if (queueUi != QueueUi::Ready) return;
      const int i = vw::rowAt(y, kListAreaTop, kListRowH, queueFirst, kListVisible, queueCount);
      if (i < 0) return;
      playQueueItem(static_cast<size_t>(i));
      return;
    }
    case Screen::Steps:
      if (tap && vw::inMenuButton(x, y)) return setDrawer(true, "menu");
      return;
    case Screen::Bright:
      if (g == vw::Gesture::SwipeUp) return switchScreen("swipe up");
      if (!tap) return;
      switch (vw::brightnessHit(x, y)) {
        case vw::BriHit::Back: return switchScreen("back");
        case vw::BriHit::Down: return changeBrightness(vw::stepScreenBrightness(briPct, false), false, "minus");
        case vw::BriHit::Up: return changeBrightness(vw::stepScreenBrightness(briPct, true), false, "plus");
        case vw::BriHit::Auto: return changeBrightness(briPct, !briAuto, "auto");
        default: return;
      }
    case Screen::Tv: {
      if (!tap) return scrollScreen(g == vw::Gesture::SwipeUp ? 1 : -1);
      if (vw::inMenuButton(x, y)) return setDrawer(true, "menu");
      const int i = vw::rowAt(y, kListAreaTop, vw::kTvRowH, tvFirst, vw::kTvVisible, playerCount);
      if (i >= 0) openPlayer(static_cast<size_t>(i), "tap");
      return;
    }
    case Screen::Player:
      if (playerCount == 0) return switchScreen("no players");
      if (g == vw::Gesture::SwipeUp) return openPlayer((playerOpen + 1) % playerCount, "swipe up");
      if (g == vw::Gesture::SwipeDown) return openPlayer((playerOpen + playerCount - 1) % playerCount, "swipe down");
      if (!tap) return;
      switch (vw::tvHeaderHit(x, y)) {
        case vw::TvHeaderHit::Back: return switchScreen("back");
        case vw::TvHeaderHit::Power:
          if (playerOpen < playerCount) sendPlayerCmd(players[playerOpen], "power");
          return;
        default: break;
      }
      onTvButton(vw::musicButtonAt(x, y));
      return;
    case Screen::Find:
      if (!tap) return;
      if (vw::inMenuButton(x, y)) return setDrawer(true, "menu");
      if (vw::inFindButton(y)) {
        const bool ringing = findUi == FindUi::Ringing || findUi == FindUi::Stopping;
        sendFind(!ringing);
      }
      return;
    case Screen::Venture:
      break;
  }
  if (g == vw::Gesture::SwipeUp) {
    selectItem(1, "swipe up");
  } else if (g == vw::Gesture::SwipeDown) {
    selectItem(-1, "swipe down");
  } else if (tap && vw::inMenuButton(x, y, kVentureHeaderH)) {
    setDrawer(true, "menu");
  } else if (tap && y >= kVentureHeaderH && y < kListTop) {
    if (notifCount > 0) openNotif(0, Screen::Venture);
  } else if (tap && y >= kListTop) {
    // Tap a row: select it, then toggle it (a locked lock still asks first).
    const size_t i = listTop + static_cast<size_t>((y - kListTop) / kRowH);
    if (i >= entityCount) return;
    if (i != sel) {
      sel = i;
      confirmIdx = -1;
      cmdUi = CmdUi::None;
      dirty = true;
    }
    requestToggle(source);
  }
}

// Sends `cmd set` for the light on the detail screen: bri (0 turns it off) or a color.
void sendLightSet(const Entity& e, int bri, const char* color) {
  if (!connected || !phoneHello) {
    cmdUi = CmdUi::NotSent;
    strlcpy(cmdErr, "no phone", sizeof(cmdErr));
    dirty = true;
    return;
  }
  lastCmdAt = millis();
  JsonDocument doc;
  doc["t"] = "cmd";
  doc["eid"] = e.eid;
  doc["op"] = "set";
  if (color) {
    doc["color"] = color;
  } else if (bri <= 0) {
    doc["on"] = false;
  } else {
    doc["bri"] = bri;
  }
  sendTracked(doc, true);
  cmdUi = CmdUi::Sending;
  dirty = true;
}

// Sends what the detail screen is waiting on, once its time and the 300 ms gap allow.
void runDetailTimer() {
  if (currentScreen != Screen::Light) return;
  Entity* e = findEntity(detailEid);
  if (!e) return;
  if (millis() - lastCmdAt < kCmdMinGapMs) return;
  if (detailColor) {
    Serial.printf("EV color %s for %s\n", detailColor, e->eid);
    sendLightSet(*e, -1, detailColor);
    detailColor = nullptr;
  } else if (detailBri >= 0 && static_cast<int32_t>(millis() - detailBriDue) >= 0) {
    Serial.printf("EV brightness %d%% for %s\n", detailBri, e->eid);
    sendLightSet(*e, detailBri, nullptr);
    detailBri = -1;
  }
}

void openDetail(size_t i) {
  sel = i;
  strlcpy(detailEid, entities[i].eid, sizeof(detailEid));
  detailBri = -1;
  detailColor = nullptr;
  confirmIdx = -1;
  cmdUi = CmdUi::None;
  currentScreen = Screen::Light;
  Serial.printf("EV light screen: %s\n", detailEid);
  dirty = true;
}

// A finger held still: on the list, a light opens its screen. Switches and locks have none.
void onTouchLongPress(int x, int y, const char* source) {
  Serial.printf("EV long touch (%s) at %d,%d\n", source, x, y);
  if (screenLocked) return;
  pressPending = false;
  if (drawerOpen || currentScreen != Screen::Venture || y < kListTop) return;
  const size_t i = listTop + static_cast<size_t>((y - kListTop) / kRowH);
  if (i >= entityCount) return;
  if (entities[i].kind != vw::Kind::Light) {
    Serial.printf("EV %s has no detail screen\n", entities[i].eid);
    return;
  }
  openDetail(i);
}

void onDetailTap(int x, int y) {
  Entity* e = findEntity(detailEid);
  if (!e) return;
  const char* swatches[5];
  const size_t n = vw::colorSwatches(e->ct, e->rgb, swatches, 5);
  size_t sw = 0;
  const vw::DetailHit hit = vw::detailHitTest(x, y, e->dim, n, &sw);
  switch (hit) {
    case vw::DetailHit::Back:
      switchScreen("back");
      break;
    case vw::DetailHit::Dimmer:
    case vw::DetailHit::Brighter: {
      const int now = detailBri >= 0 ? detailBri : (e->known && e->on ? (e->bri >= 0 ? e->bri : 100) : 0);
      detailBri = vw::stepBrightness(now, hit == vw::DetailHit::Brighter);
      detailBriDue = millis() + kBriSendDelayMs;
      cmdUi = CmdUi::None;
      Serial.printf("EV %s: target %d%%\n", hit == vw::DetailHit::Brighter ? "brighter" : "dimmer", detailBri);
      dirty = true;
      break;
    }
    case vw::DetailHit::Power:
      detailBri = -1;
      requestToggle("light screen");
      break;
    case vw::DetailHit::Swatch:
      detailBri = -1;
      detailColor = swatches[sw];
      Serial.printf("EV swatch %s\n", detailColor);
      break;
    default:
      break;
  }
}

// Reads one FT6336 register; -1 if the bus read fails.
int touchReg(uint8_t reg) {
  Wire1.beginTransmission(kTouchAddr);
  Wire1.write(reg);
  if (Wire1.endTransmission() != 0) return -1;
  if (Wire1.requestFrom(kTouchAddr, static_cast<uint8_t>(1)) != 1) return -1;
  return Wire1.read();
}

// FT6336 registers 0x02..0x06: touch count, then X and Y (12 bits each).
bool readTouch(int& x, int& y) {
  Wire1.beginTransmission(kTouchAddr);
  Wire1.write(0x02);
  if (Wire1.endTransmission(false) != 0) return false;
  if (Wire1.requestFrom(kTouchAddr, static_cast<uint8_t>(5)) != 5) return false;
  uint8_t b[5];
  for (uint8_t& v : b) v = Wire1.read();
  const uint8_t count = b[0] & 0x0F;
  if (count == 0 || count > 2) return false;
  // With tft rotation 2 the panel's axes match the screen (TTGO.h getTouch).
  x = constrain(((b[1] & 0x0F) << 8) | b[2], 0, 239);
  y = constrain(((b[3] & 0x0F) << 8) | b[4], 0, 239);
  return true;
}

void pollTouch() {
  if (!touchOk || screenLocked || millis() - lastTouchPoll < kTouchPollMs) return;
  if (touchWaking) {
    if (millis() - touchWakeAt < 300) return;
    touchWaking = false;
  }
  lastTouchPoll = millis();
  int x = 0, y = 0;
  if (readTouch(x, y)) {
    if (!touchDown) {
      touchDown = true;
      touchStartX = x;
      touchStartY = y;
      touchStartAt = millis();
      touchLongFired = false;
      Serial.printf("EV touch down at %d,%d\n", x, y);
    }
    touchLastX = x;
    touchLastY = y;
    markActivity();  // a finger on the screen keeps it awake
    if (!touchLongFired && vw::isLongPress(x - touchStartX, y - touchStartY, millis() - touchStartAt)) {
      touchLongFired = true;  // fires while the finger is still down; the lift then does nothing
      onTouchLongPress(touchStartX, touchStartY, "touch");
    }
  } else if (touchDown) {
    touchDown = false;
    if (touchLongFired) return;
    const int dx = touchLastX - touchStartX, dy = touchLastY - touchStartY;
    const uint32_t ms = millis() - touchStartAt;
    Serial.printf("EV touch up: moved %d,%d in %u ms\n", dx, dy, static_cast<unsigned>(ms));
    const vw::Gesture g = vw::classifyGesture(dx, dy, ms);
    onGesture(g, touchStartX, touchStartY, "touch");
  }
}

void pollButton() {
  if (!axpOk || digitalRead(kPinAxpIrq) != LOW) return;
  axp.readIRQ();
  const bool pressed = axp.isPEKShortPressIRQ();
  const bool longPressed = axp.isPEKLongtPressIRQ();
  axp.clearIRQ();
  if (pressed) onButtonPress("button");
  if (longPressed) onLongPress("button");
}

// ---- Setup --------------------------------------------------------------------

void setupPower() {
  Wire.begin(kPinI2cSda, kPinI2cScl);
  axpOk = axp.begin(Wire, AXP202_SLAVE_ADDRESS) == AXP_PASS;
  if (!axpOk) {
    Serial.println("EV AXP202 not found");
    return;
  }
  // The 2020 V3 backlight runs from LDO2 (TTGO_TWatch_Library openBL()).
  axp.setLDO2Voltage(3300);
  axp.setPowerOutPut(AXP202_LDO2, AXP202_ON);
  axp.adc1Enable(AXP202_BATT_VOL_ADC1 | AXP202_BATT_CUR_ADC1, AXP202_ON);
  // Charge counter for the drain measurement (serial c / C, docs/power.md). At
  // 100 Hz one count is ~0.09 mAh; keep the same rate for every measurement.
  axp.setAdcSamplingRate(AXP_ADC_SAMPLING_RATE_100HZ);
  axp.EnableCoulombcounter();
  drainCheckpoint();  // first mark
  axp.enableIRQ(AXP202_ALL_IRQ, AXP202_OFF);
  axp.enableIRQ(AXP202_PEK_SHORTPRESS_IRQ | AXP202_PEK_LONGPRESS_IRQ, AXP202_ON);
  axp.clearIRQ();
  pinMode(kPinAxpIrq, INPUT);  // open drain with an external pull-up
}

void setupTouch() {
  // Reset as TTGO.h initTouch() does, but wait for the FT6336 to boot: read
  // 50 ms after reset it acks yet returns zeros (chip id 0x00 instead of 0x64).
  pinMode(kPinTouchRst, OUTPUT);
  digitalWrite(kPinTouchRst, LOW);
  delay(20);
  digitalWrite(kPinTouchRst, HIGH);
  delay(300);
  Wire1.begin(kPinTouchSda, kPinTouchScl, 100000);  // 5 bytes per poll is ~0.6 ms at 100 kHz
  const int chip = touchReg(0xA3);
  touchOk = chip > 0;
  Serial.printf("EV touch panel %s (chip 0x%02X vendor 0x%02X)\n", touchOk ? "found" : "not found", chip & 0xFF,
                touchReg(0xA8) & 0xFF);
}

void setupBle() {
  uint8_t mac[6];
  esp_read_mac(mac, ESP_MAC_BT);
  snprintf(deviceName, sizeof(deviceName), "VentureWatch-%02X%02X", mac[4], mac[5]);

  NimBLEDevice::init(deviceName);
  NimBLEDevice::setMTU(kPreferredMtu);
  server = NimBLEDevice::createServer();
  server->setCallbacks(new ServerCallbacks());
  NimBLEDevice::setCustomGapHandler(gapListener);

  NimBLEService* svc = server->createService(kServiceUuid);
  NimBLECharacteristic* rx = svc->createCharacteristic(kRxUuid, NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR);
  rx->setCallbacks(new RxCallbacks());
  txChr = svc->createCharacteristic(kTxUuid, NIMBLE_PROPERTY::NOTIFY);
  infoChr = svc->createCharacteristic(kInfoUuid, NIMBLE_PROPERTY::READ);
  updateInfo();
  svc->start();

  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  adv->addServiceUUID(kServiceUuid);
  adv->setScanResponse(true);  // the name goes in the scan response
  setAdvRate(false);
  adv->start();
  scheduleSlowAdv();
  Serial.printf("EV advertising as %s, service %s, fw %s\n", deviceName, kServiceUuid, kFwVersion);
}

}  // namespace

void setup() {
  Serial.begin(115200);
  delay(50);
  Serial.println();
  Serial.printf("EV Venture Watch stub %s booting\n", kFwVersion);
  Serial.printf("EV cpu %u MHz\n", static_cast<unsigned>(getCpuFrequencyMhz()));
  events = xQueueCreate(48, sizeof(Event));
  pinMode(kPinMotor, OUTPUT);
  digitalWrite(kPinMotor, LOW);
  setupPower();
  setupTouch();
  tft.init();
  tft.setRotation(2);  // as TTGO_TWatch_Library does for the 2020 watches
  // 16-bit color (camera pictures) when PSRAM holds the buffer; 8-bit otherwise.
  screen.setColorDepth(16);
  if (!psramFound() || !screen.createSprite(240, 240)) {
    screen.setColorDepth(8);
    screen.createSprite(240, 240);
  }
  if (psramFound()) {
    jpg = static_cast<uint8_t*>(ps_malloc(kJpgMax));
    full.px = static_cast<uint16_t*>(ps_malloc(vw::kFullSide * vw::kFullSide * 2));
    camerasOk = jpg && full.px && screen.getColorDepth() == 16;
  }
  TJpgDec.setJpgScale(1);
  TJpgDec.setSwapBytes(true);  // its output is byte-swapped otherwise (checked on the watch)
  TJpgDec.setCallback(jpgBlock);
  Serial.printf("EV screen %d-bit, cameras %s\n", screen.getColorDepth(), camerasOk ? "on" : "off (no PSRAM)");
  setupSteps();
  setupBrightness();
  render();
  setupBle();
}

void loop() {
  processEvents();
  runRetries();
  handleSerial();
  pollButton();
  pollTouch();
  runButtonTimer();
  runDetailTimer();
  runCameras();
  runSteps();
  runBrightness();
  runVibration();

  static uint32_t lastUsbCheck = 0, lastDrain = 0;
  if (millis() - lastUsbCheck > 5000) {
    lastUsbCheck = millis();
    if (axpOk && axp.isVBUSPlug()) drainUsbSeen = true;  // this interval is dropped
  }
  if (millis() - lastDrain > 60000) {
    lastDrain = millis();
    drainCheckpoint();
  }

  static uint32_t lastInfo = 0;
  if (millis() - lastInfo > 30000) {
    lastInfo = millis();
    updateInfo();
    if (batteryPercent() != lastDrawnBattery) dirty = true;  // redraw the corner
  }
  if (timeKnown) {
    const int minute = static_cast<int>((nowEpoch() / 60) % 60);
    if (minute != lastDrawnMinute) {
      lastDrawnMinute = minute;
      dirty = true;
    }
  }
  if (currentScreen == Screen::Music && !screenLocked) {
    const uint32_t sec = millis() / 1000;
    if (media.playing && sec != musicDrawnSecond) dirty = true;  // the time moves on
    if (musicPressed >= 0 && static_cast<int32_t>(millis() - musicPressedUntil) >= 0) {
      musicPressed = -1;
      dirty = true;
    }
    if (mediaErrUntil && static_cast<int32_t>(millis() - mediaErrUntil) >= 0) {
      mediaErrUntil = 0;
      dirty = true;
    }
  }
  if ((currentScreen == Screen::Tv || currentScreen == Screen::Player) && !screenLocked) {
    const uint32_t sec = millis() / 1000;
    if (sec != tvDrawnSecond) {
      for (size_t i = 0; i < playerCount; i++) {
        if (strcmp(players[i].st, "playing") == 0 && players[i].dur > 0) dirty = true;  // the time moves on
      }
    }
    if (tvPressed >= 0 && static_cast<int32_t>(millis() - tvPressedUntil) >= 0) {
      tvPressed = -1;
      dirty = true;
    }
    if (tvErrUntil && static_cast<int32_t>(millis() - tvErrUntil) >= 0) {
      tvErrUntil = 0;
      dirty = true;
    }
  }
  runLink();
  runAdvertising();
  runPeekTimer();
  runAutoLock();
  if (dirty && (!screenLocked || peekUntil != 0)) render();
  delay(5);
}

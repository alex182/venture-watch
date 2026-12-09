// Venture Watch minimal firmware stub (T15): a NimBLE GATT server that speaks
// protocol v1 (docs/protocol.md) on the LilyGO T-Watch 2020 V3. A test stub,
// not the Phase 2 firmware: two screens, the side button, touch and a serial console.
//
// Serial (115200 baud): every reassembled message is logged as "RX <json>" and
// every sent one as "TX <json>". Commands, each followed by Enter:
//   t  send "cmd toggle" for the first light (same as a side-button press)
//   s  dump the screen as base64 RGB332 (scripts/watch-screenshot.py)
//   i  print status        h  help
//   u/v  swipe up/down      p  tap the selected item   w  swipe sideways
#include <Arduino.h>
#include <ArduinoJson.h>
#include <NimBLEDevice.h>
#include <TFT_eSPI.h>
#include <Wire.h>
#include <axp20x.h>
#include <esp_system.h>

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

enum class EvType : uint8_t { Frame, Connect, Disconnect, Mtu, Reason };
struct Event {
  EvType type;
  uint16_t conn;
  uint16_t len;  // frame length, the MTU (Mtu) or the disconnect reason (Reason)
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
// (0x208 supervision timeout, 0x213 the phone disconnected).
int gapListener(ble_gap_event* event, void*) {
  if (event->type == BLE_GAP_EVENT_DISCONNECT) {
    postEvent(EvType::Reason, event->disconnect.conn.conn_handle, nullptr,
              static_cast<size_t>(event->disconnect.reason));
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
  char title[130];
  char body[650];
  char tag[40];
  uint8_t prio;
  int64_t ts;
};
Notif notifs[kMaxNotifs];  // [0] is the newest
size_t notifCount = 0;

// Weather for the clock screen (docs/protocol.md "weather"); cleared by an empty cond.
constexpr int kNoTemp = -999;
constexpr size_t kMaxWeatherDays = 3;
struct WeatherDay {
  char d[8];
  char cond[16];
  int hi, lo;
};
bool weatherKnown = false;
char weatherCond[16] = "";
int weatherTemp = kNoTemp;
WeatherDay weatherDays[kMaxWeatherDays];
size_t weatherDayCount = 0;

bool timeKnown = false;
int64_t epochAtSet = 0;
int32_t tzOffsetMin = 0;
uint32_t millisAtSet = 0;
int64_t lastSyncEpoch = -1;  // when the phone was last connected (for "possibly out of date")

bool dirty = true;
int lastDrawnMinute = -1;
int lastDrawnBattery = -2;  // the battery percent on screen (-1: none shown)

// Two screens: a big clock (the default) and the Venture screen with the newest
// notification and the first light. A double press of the side button switches.
enum class Screen { Clock, Venture, Light };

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
  caps.add("settings");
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

// Applies one message. Returns nullptr on success or an error code for the ack.
const char* apply(const char* t, JsonDocument& doc) {
  if (strcmp(t, "hello") == 0) {
    if (!doc["v"].is<int>() || !doc["name"].is<const char*>()) return kErrBadField;
    phoneHello = true;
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
    toAscii(doc["title"], n.title, sizeof(n.title));
    toAscii(doc["body"], n.body, sizeof(n.body));
    strlcpy(n.tag, tag, sizeof(n.tag));
    n.prio = static_cast<uint8_t>(prio);
    n.ts = doc["ts"];
    notifCount++;
    if (currentScreen == Screen::Clock) unseenNotification = true;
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
    }
    Serial.printf("EV weather: %s %d, %u days\n", weatherKnown ? weatherCond : "(cleared)", weatherTemp,
                  static_cast<unsigned>(weatherDayCount));
    dirty = true;
    return nullptr;
  }
  if (strcmp(t, "settings") == 0) {
    if (!doc["wake_s"].is<int>() || doc["wake_s"] < 1 || doc["wake_s"] > 120) return kErrBadField;
    if (!doc["lock_s"].isNull() && (!doc["lock_s"].is<int>() || doc["lock_s"] < 0 || doc["lock_s"] > 600)) {
      return kErrBadField;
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
  if (ok && strcmp(t, "hello") == 0) sendHello();
}

void onConnect(uint16_t conn) {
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
  server->updateConnParams(conn, 12, 24, 0, 400);
  dirty = true;
}

void onDisconnect() {
  connected = false;
  phoneHello = false;
  decoder.reset();
  seen.clear();
  for (Pending& p : pending) p.used = false;
  if (cmdUi == CmdUi::Sending) cmdUi = CmdUi::None;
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
  screen.drawString(buf, 4, 4);
  const int timeW = screen.textWidth(buf);
  const int batW = drawBattery();  // top right
  if (notifCount > 1) {
    // Between the time and the battery.
    snprintf(buf, sizeof(buf), "%u new", static_cast<unsigned>(notifCount));
    screen.setTextColor(kYellow, kBlack);
    const int x = 4 + timeW + 12;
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

  screen.pushSprite(0, 0);
  dirty = false;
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
    } else {
      drawWrapped(line, 4, 166, 232, 30, 2);
    }
  } else if (screenLocked) {
    screen.setTextColor(kYellow, kBlack);
    screen.drawString("Locked: hold button", 4, bottomY);
  } else if (!weather) {
    screen.setTextColor(kWhite, kBlack);
    screen.drawString("Tap for more", 4, bottomY);  // or a double press, or a swipe
  }
  screen.pushSprite(0, 0);
  dirty = false;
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
  screen.pushSprite(0, 0);
  dirty = false;
}

void render() {
  if (currentScreen == Screen::Clock) {
    renderClock();
  } else if (currentScreen == Screen::Light) {
    renderLight();
  } else {
    renderVenture();
  }
}

// ---- Serial console -----------------------------------------------------------

// Prints the screen as base64 of run-length pairs (count 1-255, RGB332 pixel).
// The screen is mostly black, so this is ~20x smaller than raw pixels and the
// dump takes well under a second at 115200 baud (loop() is blocked meanwhile).
void dumpScreen() {
  static const char kB64[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
  const auto* px = static_cast<const uint8_t*>(screen.getPointer());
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
    while (i + run < total && run < 255 && px[i + run] == px[i]) run++;
    put(static_cast<uint8_t>(run));
    put(px[i]);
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
}

// Serial "D [epoch tz_min]": feeds sample messages through handleMessage() as if
// the phone had sent them, so the screens can be checked and screenshotted
// without a Bluetooth link. Ids from 60000 up; nothing is sent back unconnected.
void loadDemo(const char* args) {
  static uint16_t demoId = 60000;
  long long epoch = 0;
  int tz = 0;
  char msg[300];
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
  feed("{\"t\":\"notify\",\"id\":%u,\"title\":\"Washer\",\"body\":\"Cycle finished\",\"prio\":0,\"tag\":\"washer\"}");
  feed("{\"t\":\"notify\",\"id\":%u,\"title\":\"Front door opened\",\"body\":\"Someone opened the front door\",\"prio\":0,\"tag\":\"door\"}");
  feed("{\"t\":\"weather\",\"id\":%u,\"cond\":\"Partly cloudy\",\"temp\":21,\"unit\":\"C\",\"days\":["
       "{\"d\":\"Today\",\"cond\":\"Rain\",\"hi\":24,\"lo\":15},{\"d\":\"Wed\",\"cond\":\"Storms, rain\",\"hi\":20,\"lo\":-3}]}");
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
    if (serialLine != "i" && serialLine != "s" && serialLine != "r") markActivity();  // not for read-only commands
    if (serialLine == "t") {
      requestToggle("serial");
    } else if (serialLine == "s") {
      if (dirty) render();
      dumpScreen();
    } else if (serialLine == "i") {
      printStatus();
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
    } else if (serialLine == "d") {
      onButtonPress("serial");  // like a double press
      onButtonPress("serial");
    } else if (serialLine == "h") {
      Serial.println("EV commands: t = toggle selected item, b = button press, n = long press (lock/unlock), r = touch chip registers, D [epoch tz] = demo data, u/v = swipe up/down, p = tap control, T x y = tap at, H x y = long touch at, w = swipe sideways, d = double press, s = screenshot, i = status");
    }
    serialLine = "";
  }
}

void switchScreen(const char* why) {
  // From the light screen, anything that switches goes back to the list.
  currentScreen = currentScreen == Screen::Clock ? Screen::Venture
                  : currentScreen == Screen::Light ? Screen::Venture
                                                   : Screen::Clock;
  if (currentScreen == Screen::Venture) unseenNotification = false;
  Serial.printf("EV %s: %s screen\n", why, currentScreen == Screen::Clock ? "clock" : "venture");
  dirty = true;
}

// Locked, a double press lights the clock for wakeSeconds; nothing else reacts.
void peek(const char* source) {
  if (peekUntil == 0) {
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
// Long press of the button: lock (screen off, touch and presses ignored) or unlock
// (screen on, back where it was). The panel sleeps and its backlight (GPIO 15) is off.
void displayOff() {
  digitalWrite(TFT_BL, LOW);
  tft.writecommand(0x10);  // ST7789 SLPIN
}

void displayOn() {
  tft.writecommand(0x11);  // SLPOUT; the panel needs ~120 ms before drawing
  delay(120);
  dirty = true;
  render();
  digitalWrite(TFT_BL, HIGH);
}

void endPeek() {
  if (peekUntil == 0) return;
  peekUntil = 0;
  currentScreen = screenBeforePeek;
}

void setLocked(bool lock, const char* source) {
  if (lock == screenLocked) return;
  const bool wasOn = !screenLocked || peekUntil != 0;
  endPeek();
  screenLocked = lock;
  pressPending = false;
  touchDown = false;
  if (lock) {
    confirmIdx = -1;  // an unlock waiting for its second press is dropped
    displayOff();
  } else if (wasOn) {
    dirty = true;  // already lit by a peek: just redraw the screen we came from
  } else {
    displayOn();
  }
  if (!lock) markActivity();
  Serial.printf("EV %s: %s\n", source, lock ? "locked, screen off" : "unlocked, screen on");
}

void onLongPress(const char* source) {
  char why[32];
  snprintf(why, sizeof(why), "long press (%s)", source);
  setLocked(!screenLocked, why);
}

// Clock screen: a tap or a sideways swipe opens the Venture screen.
// Venture screen: swipe up for the next control, down for the previous one, tap
// the control (bottom part) to toggle it, swipe sideways for the clock.
void onGesture(vw::Gesture g, int x, int y, const char* source) {
  Serial.printf("EV %s (%s) at %d,%d\n", vw::gestureName(g), source, x, y);
  if (g == vw::Gesture::None || screenLocked) return;
  pressPending = false;
  const bool sideways = g == vw::Gesture::SwipeLeft || g == vw::Gesture::SwipeRight;
  if (currentScreen == Screen::Clock) {
    if (g == vw::Gesture::Tap || sideways) switchScreen(vw::gestureName(g));
    return;
  }
  if (currentScreen == Screen::Light) {
    if (sideways) {
      switchScreen(vw::gestureName(g));
    } else if (g == vw::Gesture::Tap) {
      onDetailTap(x, y);
    }
    return;
  }
  if (sideways) {
    switchScreen(vw::gestureName(g));
  } else if (g == vw::Gesture::SwipeUp) {
    selectItem(1, "swipe up");
  } else if (g == vw::Gesture::SwipeDown) {
    selectItem(-1, "swipe down");
  } else if (g == vw::Gesture::Tap && y >= kListTop) {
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
  if (currentScreen != Screen::Venture || y < kListTop) return;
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
  adv->start();
  Serial.printf("EV advertising as %s, service %s, fw %s\n", deviceName, kServiceUuid, kFwVersion);
}

}  // namespace

void setup() {
  Serial.begin(115200);
  delay(50);
  Serial.println();
  Serial.printf("EV Venture Watch stub %s booting\n", kFwVersion);
  events = xQueueCreate(48, sizeof(Event));
  pinMode(kPinMotor, OUTPUT);
  digitalWrite(kPinMotor, LOW);
  setupPower();
  setupTouch();
  tft.init();
  tft.setRotation(2);  // as TTGO_TWatch_Library does for the 2020 watches
  screen.setColorDepth(8);
  screen.createSprite(240, 240);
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
  runVibration();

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
  runPeekTimer();
  runAutoLock();
  if (dirty && (!screenLocked || peekUntil != 0)) render();
  delay(5);
}

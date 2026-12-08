// Host unit tests for the firmware's framing (pio test -e native). The cases
// mirror android/core-protocol FramingTest, including the §8 worked example.
#include <string.h>
#include <unity.h>

#include <string>
#include <vector>

#include "proto.h"

using vw::FrameDecoder;
using vw::FrameResult;

static const char* kSpecNotify =
    "{\"t\":\"notify\",\"id\":7,\"title\":\"Front door\",\"body\":\"Front door opened\","
    "\"prio\":1,\"tag\":\"door\",\"ts\":1765200000}";

static std::vector<std::vector<uint8_t>> frames(const std::string& msg, size_t mtu) {
  std::vector<std::vector<uint8_t>> out;
  vw::encodeFrames(msg.data(), msg.size(), mtu,
                   [&](const uint8_t* f, size_t n) { out.emplace_back(f, f + n); });
  return out;
}

static std::vector<uint8_t> hex(const char* s) {
  std::vector<uint8_t> out;
  unsigned v;
  int used;
  while (sscanf(s, "%2x%n", &v, &used) == 1) {
    out.push_back(static_cast<uint8_t>(v));
    s += used;
    while (*s == ' ') s++;
  }
  return out;
}

static FrameDecoder decoder;

void setUp() { decoder.reset(); }
void tearDown() {}

void test_spec_example_encodes_byte_for_byte() {
  TEST_ASSERT_EQUAL(107, strlen(kSpecNotify));
  auto f = frames(kSpecNotify, 23);
  const char* expected[] = {
      "80 7b 22 74 22 3a 22 6e 6f 74 69 66 79 22 2c 22 69 64 22 3a",
      "01 37 2c 22 74 69 74 6c 65 22 3a 22 46 72 6f 6e 74 20 64 6f",
      "02 6f 72 22 2c 22 62 6f 64 79 22 3a 22 46 72 6f 6e 74 20 64",
      "03 6f 6f 72 20 6f 70 65 6e 65 64 22 2c 22 70 72 69 6f 22 3a",
      "04 31 2c 22 74 61 67 22 3a 22 64 6f 6f 72 22 2c 22 74 73 22",
      "45 3a 31 37 36 35 32 30 30 30 30 30 7d",
  };
  TEST_ASSERT_EQUAL(6, f.size());
  for (size_t i = 0; i < 6; i++) {
    auto want = hex(expected[i]);
    TEST_ASSERT_EQUAL(want.size(), f[i].size());
    TEST_ASSERT_EQUAL_UINT8_ARRAY(want.data(), f[i].data(), want.size());
  }
}

void test_spec_example_reassembles() {
  auto f = frames(kSpecNotify, 23);
  for (size_t i = 0; i < f.size(); i++) {
    auto r = decoder.feed(f[i].data(), f[i].size());
    TEST_ASSERT_TRUE(r == (i + 1 == f.size() ? FrameResult::Complete : FrameResult::Partial));
  }
  TEST_ASSERT_EQUAL_STRING(kSpecNotify, decoder.message());
}

void test_mtu_247_is_one_frame() {
  auto f = frames(kSpecNotify, 247);
  TEST_ASSERT_EQUAL(1, f.size());
  TEST_ASSERT_EQUAL_HEX8(0xC0, f[0][0]);
  TEST_ASSERT_EQUAL(108, f[0].size());
}

void test_spec_ack_is_two_frames_at_mtu_23() {
  auto f = frames("{\"t\":\"ack\",\"id\":1,\"ack\":7,\"ok\":true}", 23);
  TEST_ASSERT_EQUAL(2, f.size());
  TEST_ASSERT_EQUAL_HEX8(0x80, f[0][0]);
  TEST_ASSERT_EQUAL(20, f[0].size());
  TEST_ASSERT_EQUAL_HEX8(0x41, f[1][0]);
  TEST_ASSERT_EQUAL(18, f[1].size());
}

void test_rejects_seq_gap_then_recovers() {
  auto f = frames(kSpecNotify, 23);
  decoder.feed(f[0].data(), f[0].size());
  TEST_ASSERT_TRUE(decoder.feed(f[2].data(), f[2].size()) == FrameResult::Rejected);
  // A continuation after a reject is also rejected until a new FIRST frame.
  TEST_ASSERT_TRUE(decoder.feed(f[3].data(), f[3].size()) == FrameResult::Rejected);
  for (size_t i = 0; i < f.size(); i++) decoder.feed(f[i].data(), f[i].size());
  TEST_ASSERT_EQUAL_STRING(kSpecNotify, decoder.message());
}

void test_rejects_bad_headers_and_empty() {
  const uint8_t firstSeq1[] = {0x81, '{', '}'};
  TEST_ASSERT_TRUE(decoder.feed(firstSeq1, 3) == FrameResult::Rejected);
  const uint8_t orphan[] = {0x41, '{', '}'};
  TEST_ASSERT_TRUE(decoder.feed(orphan, 3) == FrameResult::Rejected);
  TEST_ASSERT_TRUE(decoder.feed(orphan, 0) == FrameResult::Rejected);
  const uint8_t emptyMessage[] = {0xC0};
  TEST_ASSERT_TRUE(decoder.feed(emptyMessage, 1) == FrameResult::Rejected);
}

void test_new_first_frame_discards_unfinished_message() {
  auto f = frames(kSpecNotify, 23);
  decoder.feed(f[0].data(), f[0].size());
  decoder.feed(f[1].data(), f[1].size());
  const uint8_t ping[] = "\xC0{\"t\":\"ping\",\"id\":3}";
  TEST_ASSERT_TRUE(decoder.feed(ping, sizeof(ping) - 1) == FrameResult::Complete);
  TEST_ASSERT_EQUAL_STRING("{\"t\":\"ping\",\"id\":3}", decoder.message());
}

void test_max_size_and_seq_wrap() {
  std::string big(vw::kMaxMessage, 'x');
  auto f = frames(big, 23);
  TEST_ASSERT_EQUAL(216, f.size());  // ceil(4096 / 19), seq wraps 63 -> 0 three times
  TEST_ASSERT_EQUAL_HEX8(0x00, f[64][0]);
  for (size_t i = 0; i < f.size(); i++) decoder.feed(f[i].data(), f[i].size());
  TEST_ASSERT_EQUAL(vw::kMaxMessage, decoder.length());
  TEST_ASSERT_EQUAL(0, frames(big + "x", 23).size());
}

void test_rejects_oversize_reassembly() {
  std::string big(vw::kMaxMessage, 'x');
  auto f = frames(big, 247);
  f.back()[0] &= ~vw::kLast;  // pretend more follows
  for (auto& fr : f) decoder.feed(fr.data(), fr.size());
  const uint8_t more[] = {static_cast<uint8_t>(f.size() & vw::kSeqMask), 'x'};
  TEST_ASSERT_TRUE(decoder.feed(more, 2) == FrameResult::Rejected);
}

void test_id_memory_keeps_last_16() {
  vw::IdMemory mem;
  bool ok;
  const char* err;
  mem.remember(1, false, "busy");
  for (uint16_t id = 2; id <= 16; id++) mem.remember(id, true, nullptr);
  TEST_ASSERT_TRUE(mem.find(1, &ok, &err));
  TEST_ASSERT_FALSE(ok);
  TEST_ASSERT_EQUAL_STRING("busy", err);
  mem.remember(17, true, nullptr);
  TEST_ASSERT_FALSE(mem.find(1, &ok, &err));
  TEST_ASSERT_TRUE(mem.find(17, &ok, &err));
  TEST_ASSERT_TRUE(ok);
  mem.clear();
  TEST_ASSERT_FALSE(mem.find(17, &ok, &err));
}

void test_to_ascii_transliterates() {
  char out[64];
  vw::toAscii("W\xC3\xA4sche fertig \xE2\x80\x93 21\xC2\xB0" "C \xE2\x80\x9Cok\xE2\x80\x9D\xE2\x80\xA6", out, sizeof(out));
  TEST_ASSERT_EQUAL_STRING("Waesche fertig - 21 deg C \"ok\"...", out);
  vw::toAscii("Stra\xC3\x9F" "e caf\xC3\xA9 \xF0\x9F\x92\xA1!", out, sizeof(out));
  TEST_ASSERT_EQUAL_STRING("Strasse cafe ?!", out);
  vw::toAscii("a\tb\xFF" "c", out, sizeof(out));  // control char, stray byte
  TEST_ASSERT_EQUAL_STRING("a b?c", out);
  vw::toAscii("\xC3\xBC\xC3\xBC", out, 4);  // cut at the buffer, still terminated
  TEST_ASSERT_EQUAL_STRING("ueu", out);
}

void test_kinds_and_state_labels() {
  using vw::Kind;
  TEST_ASSERT_TRUE(vw::kindFromString("light") == Kind::Light);
  TEST_ASSERT_TRUE(vw::kindFromString("switch") == Kind::Switch);
  TEST_ASSERT_TRUE(vw::kindFromString("lock") == Kind::Lock);
  TEST_ASSERT_TRUE(vw::kindFromString("fan") == Kind::Unknown);
  TEST_ASSERT_TRUE(vw::kindFromString(nullptr) == Kind::Unknown);
  char b[16];
  TEST_ASSERT_EQUAL_STRING("On 40%", vw::stateLabel(Kind::Light, true, true, 40, nullptr, b, sizeof(b)));
  TEST_ASSERT_EQUAL_STRING("Off", vw::stateLabel(Kind::Light, true, false, -1, nullptr, b, sizeof(b)));
  TEST_ASSERT_EQUAL_STRING("On", vw::stateLabel(Kind::Switch, true, true, 40, nullptr, b, sizeof(b)));
  TEST_ASSERT_EQUAL_STRING("Locked", vw::stateLabel(Kind::Lock, true, true, -1, "locked", b, sizeof(b)));
  TEST_ASSERT_EQUAL_STRING("Jammed", vw::stateLabel(Kind::Lock, true, false, -1, "jammed", b, sizeof(b)));
  TEST_ASSERT_EQUAL_STRING("Unlocked", vw::stateLabel(Kind::Lock, true, false, -1, nullptr, b, sizeof(b)));
  TEST_ASSERT_EQUAL_STRING("Unknown", vw::stateLabel(Kind::Lock, false, false, -1, nullptr, b, sizeof(b)));
  TEST_ASSERT_TRUE(vw::pressNeedsConfirm(Kind::Lock, true, true));
  TEST_ASSERT_FALSE(vw::pressNeedsConfirm(Kind::Lock, true, false));
  TEST_ASSERT_FALSE(vw::pressNeedsConfirm(Kind::Switch, true, true));
  TEST_ASSERT_FALSE(vw::pressNeedsConfirm(Kind::Lock, false, false));  // unknown: the press locks, no confirm
}

void test_gestures() {
  using vw::Gesture;
  TEST_ASSERT_TRUE(vw::classifyGesture(3, -4, 120) == Gesture::Tap);
  TEST_ASSERT_TRUE(vw::classifyGesture(0, 0, 900) == Gesture::None);  // a long rest is not a tap
  TEST_ASSERT_TRUE(vw::classifyGesture(5, -80, 250) == Gesture::SwipeUp);
  TEST_ASSERT_TRUE(vw::classifyGesture(-10, 90, 250) == Gesture::SwipeDown);
  TEST_ASSERT_TRUE(vw::classifyGesture(-100, 20, 300) == Gesture::SwipeLeft);
  TEST_ASSERT_TRUE(vw::classifyGesture(70, 0, 300) == Gesture::SwipeRight);
  TEST_ASSERT_TRUE(vw::classifyGesture(60, 60, 300) == Gesture::None);   // diagonal
  TEST_ASSERT_TRUE(vw::classifyGesture(0, 35, 300) == Gesture::None);    // between a tap and a swipe
  TEST_ASSERT_TRUE(vw::classifyGesture(-17, 49, 64) == Gesture::SwipeDown);  // a short flick, measured on the watch
  TEST_ASSERT_TRUE(vw::classifyGesture(0, 120, 1500) == Gesture::None);  // a slow drag
  TEST_ASSERT_EQUAL_STRING("swipe up", vw::gestureName(Gesture::SwipeUp));
}

void test_light_detail() {
  using vw::DetailHit;
  TEST_ASSERT_TRUE(vw::isLongPress(5, -3, 650));
  TEST_ASSERT_FALSE(vw::isLongPress(5, -3, 300));
  TEST_ASSERT_FALSE(vw::isLongPress(40, 0, 900));  // a slow swipe
  size_t sw = 99;
  TEST_ASSERT_TRUE(vw::detailHitTest(120, 10, true, 5, &sw) == DetailHit::Back);
  TEST_ASSERT_TRUE(vw::detailHitTest(20, 80, true, 5, &sw) == DetailHit::Dimmer);
  TEST_ASSERT_TRUE(vw::detailHitTest(220, 80, true, 5, &sw) == DetailHit::Brighter);
  TEST_ASSERT_TRUE(vw::detailHitTest(220, 80, false, 5, &sw) == DetailHit::None);  // not dimmable
  TEST_ASSERT_TRUE(vw::detailHitTest(120, 150, true, 5, &sw) == DetailHit::Power);
  TEST_ASSERT_TRUE(vw::detailHitTest(239, 220, true, 5, &sw) == DetailHit::Swatch);
  TEST_ASSERT_EQUAL(4, sw);
  TEST_ASSERT_TRUE(vw::detailHitTest(0, 220, true, 2, &sw) == DetailHit::Swatch);
  TEST_ASSERT_EQUAL(0, sw);
  TEST_ASSERT_TRUE(vw::detailHitTest(120, 220, true, 0, &sw) == DetailHit::Power);  // no colors: power fills it
  TEST_ASSERT_EQUAL(50, vw::stepBrightness(40, true));
  TEST_ASSERT_EQUAL(50, vw::stepBrightness(45, true));
  TEST_ASSERT_EQUAL(100, vw::stepBrightness(100, true));
  TEST_ASSERT_EQUAL(40, vw::stepBrightness(45, false));
  TEST_ASSERT_EQUAL(30, vw::stepBrightness(40, false));
  TEST_ASSERT_EQUAL(0, vw::stepBrightness(10, false));
  TEST_ASSERT_EQUAL(10, vw::stepBrightness(-1, true));
  const char* c[5];
  TEST_ASSERT_EQUAL(5, vw::colorSwatches(true, true, c, 5));
  TEST_ASSERT_EQUAL(2, vw::colorSwatches(true, false, c, 5));
  TEST_ASSERT_EQUAL_STRING("cool", c[1]);
  TEST_ASSERT_EQUAL(0, vw::colorSwatches(false, false, c, 5));
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_spec_example_encodes_byte_for_byte);
  RUN_TEST(test_spec_example_reassembles);
  RUN_TEST(test_mtu_247_is_one_frame);
  RUN_TEST(test_spec_ack_is_two_frames_at_mtu_23);
  RUN_TEST(test_rejects_seq_gap_then_recovers);
  RUN_TEST(test_rejects_bad_headers_and_empty);
  RUN_TEST(test_new_first_frame_discards_unfinished_message);
  RUN_TEST(test_max_size_and_seq_wrap);
  RUN_TEST(test_rejects_oversize_reassembly);
  RUN_TEST(test_id_memory_keeps_last_16);
  RUN_TEST(test_to_ascii_transliterates);
  RUN_TEST(test_kinds_and_state_labels);
  RUN_TEST(test_gestures);
  RUN_TEST(test_light_detail);
  return UNITY_END();
}

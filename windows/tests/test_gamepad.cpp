#include "../host/rtc/Gamepad.h"

#include <cstdio>
#include <cstdlib>
#include <memory>
#include <string>
#include <vector>

using namespace tv;

static int g_checks = 0;

#define CHECK(cond)                                                                      \
    do {                                                                                 \
        ++g_checks;                                                                      \
        if (!(cond)) {                                                                   \
            std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond);         \
            std::exit(1);                                                                \
        }                                                                                \
    } while (0)

namespace {

struct FakeBackend final : GamepadBackend {
    bool isAvailable = true;
    bool failPlug = false;
    std::vector<uint8_t> plugs;
    std::vector<uint8_t> unplugs;
    std::vector<std::pair<uint8_t, GamepadReport>> reports;
    bool available() override { return isAvailable; }
    bool plug(uint8_t slot) override {
        if (failPlug) return false;
        plugs.push_back(slot);
        return true;
    }
    bool submit(uint8_t slot, const GamepadReport& report) override {
        reports.emplace_back(slot, report);
        return true;
    }
    void unplug(uint8_t slot) override { unplugs.push_back(slot); }
};

struct Sent {
    std::vector<std::vector<uint8_t>> frames;
    static void cb(void* ctx, const uint8_t* data, size_t len) {
        static_cast<Sent*>(ctx)->frames.emplace_back(data, data + len);
    }
};

std::vector<uint8_t> packet(uint8_t index, bool connected, uint16_t seq, uint16_t buttons = 0,
                            uint8_t lt = 0, uint8_t rt = 0, int16_t lx = 0, int16_t ly = 0,
                            int16_t rx = 0, int16_t ry = 0) {
    std::vector<uint8_t> p(kGamepadPacketSize, 0);
    auto put16 = [&](size_t off, uint16_t v) {
        p[off] = static_cast<uint8_t>(v & 0xFFu);
        p[off + 1] = static_cast<uint8_t>(v >> 8);
    };
    p[0] = kGamepadOpcode;
    p[1] = index;
    p[2] = connected ? 1u : 0u;
    put16(3, seq);
    put16(5, buttons);
    p[7] = lt;
    p[8] = rt;
    put16(9, static_cast<uint16_t>(lx));
    put16(11, static_cast<uint16_t>(ly));
    put16(13, static_cast<uint16_t>(rx));
    put16(15, static_cast<uint16_t>(ry));
    return p;
}

void testParse() {
    GamepadPacket out;
    auto p = packet(3, true, 0xBEEF, 0x1001, 10, 255, -32768, 32767, -1, 1);
    CHECK(parseGamepadPacket(p.data(), p.size(), out));
    CHECK(out.index == 3 && out.connected && out.seq == 0xBEEF);
    CHECK(out.report.buttons == 0x1001 && out.report.leftTrigger == 10 && out.report.rightTrigger == 255);
    CHECK(out.report.thumbLX == -32768 && out.report.thumbLY == 32767);
    CHECK(out.report.thumbRX == -1 && out.report.thumbRY == 1);

    auto bad = packet(4, true, 1);
    CHECK(!parseGamepadPacket(bad.data(), bad.size(), out)); // slot out of range
    bad = packet(0, true, 1);
    bad[2] = 0x80;
    CHECK(!parseGamepadPacket(bad.data(), bad.size(), out)); // unknown flag bits
    bad = packet(0, true, 1);
    CHECK(!parseGamepadPacket(bad.data(), bad.size() - 1, out));
    CHECK(!parseGamepadPacket(nullptr, 0, out));
}

void testPlugSubmitOrderAndUnplug() {
    auto owned = std::make_unique<FakeBackend>();
    FakeBackend* backend = owned.get();
    Sent sent;
    VirtualGamepads pads(std::move(owned), &Sent::cb, &sent);

    auto first = packet(0, true, 10, 0x1000);
    pads.receive(first.data(), first.size());
    CHECK(sent.frames.size() == 2);
    CHECK(sent.frames[0] == (std::vector<uint8_t>{kGamepadStatusOpcode, 1}));
    CHECK(sent.frames[1] == (std::vector<uint8_t>{kGamepadStatusOpcode, 1, 1, 0, 1})); // pad 0 added
    CHECK(backend->plugs == std::vector<uint8_t>{0});
    CHECK(backend->reports.size() == 1 && backend->reports[0].second.buttons == 0x1000);
    CHECK(pads.pluggedCount() == 1);

    // Stale and duplicate packets from the unordered channel are dropped.
    auto stale = packet(0, true, 9, 0x2000);
    pads.receive(stale.data(), stale.size());
    pads.receive(first.data(), first.size());
    CHECK(backend->reports.size() == 1);

    // An idle controller's heartbeat is not passed on as new input.
    auto idle = packet(0, true, 11, 0x1000);
    pads.receive(idle.data(), idle.size());
    CHECK(backend->reports.size() == 1);
    auto moved = packet(0, true, 12, 0x1000, 0, 0, 500);
    pads.receive(moved.data(), moved.size());
    CHECK(backend->reports.size() == 2);
    backend->reports.pop_back();

    // The vibration test reaches connected controllers.
    const size_t framesBefore = sent.frames.size();
    CHECK(VirtualGamepads::testRumble(200) == 1);
    CHECK(sent.frames.back() == (std::vector<uint8_t>{kGamepadRumbleOpcode, 0, 200, 200}));
    sent.frames.resize(framesBefore);

    // Sequence wrap-around still counts as newer.
    auto high = packet(2, true, 0xFFFE);
    auto wrapped = packet(2, true, 3, 0x4000);
    pads.receive(high.data(), high.size());
    pads.receive(wrapped.data(), wrapped.size());
    CHECK(backend->reports.size() == 3 && backend->reports.back().second.buttons == 0x4000);
    auto unplugWrapped = packet(2, false, 4);
    pads.receive(unplugWrapped.data(), unplugWrapped.size());
    CHECK(backend->unplugs == std::vector<uint8_t>{2});
    backend->unplugs.clear();

    // Second slot plugs independently; disconnect unplugs only that slot.
    auto second = packet(1, true, 1);
    pads.receive(second.data(), second.size());
    CHECK(pads.pluggedCount() == 2);
    auto gone = packet(1, false, 2);
    pads.receive(gone.data(), gone.size());
    CHECK(backend->unplugs == std::vector<uint8_t>{1});
    CHECK(pads.pluggedCount() == 1);

    // A re-connected slot starts a fresh sequence.
    auto again = packet(1, true, 1);
    pads.receive(again.data(), again.size());
    CHECK(pads.pluggedCount() == 2);

    pads.close();
    CHECK(pads.pluggedCount() == 0);
    CHECK(backend->unplugs.size() == 3);
    const size_t before = backend->reports.size();
    pads.receive(first.data(), first.size());
    CHECK(backend->reports.size() == before);
    size_t statusFrames = 0;
    for (const auto& f : sent.frames) statusFrames += f.size() == 2;
    CHECK(statusFrames == 1); // driver status is only sent once
    CHECK(sent.frames.size() == 5); // plus one "added" frame per plug
}

void testMissingDriver() {
    auto owned = std::make_unique<FakeBackend>();
    owned->isAvailable = false;
    FakeBackend* backend = owned.get();
    Sent sent;
    VirtualGamepads pads(std::move(owned), &Sent::cb, &sent);
    auto p = packet(0, true, 1);
    pads.receive(p.data(), p.size());
    auto p2 = packet(0, true, 2);
    pads.receive(p2.data(), p2.size());
    CHECK(sent.frames.size() == 1);
    CHECK(sent.frames[0] == (std::vector<uint8_t>{kGamepadStatusOpcode, 0}));
    CHECK(backend->plugs.empty() && backend->reports.empty());
    const auto diag = VirtualGamepads::diagnostics();
    CHECK(diag.messages >= 2 && diag.secondsSinceLast >= 0);
    CHECK(std::string(diag.problem) == "driver");
}

void testPlugFailureBacksOff() {
    auto owned = std::make_unique<FakeBackend>();
    owned->failPlug = true;
    FakeBackend* backend = owned.get();
    Sent sent;
    VirtualGamepads pads(std::move(owned), &Sent::cb, &sent);
    for (uint16_t seq = 1; seq < 20; ++seq) {
        auto p = packet(0, true, seq);
        pads.receive(p.data(), p.size());
    }
    CHECK(backend->reports.empty());
    CHECK(pads.pluggedCount() == 0);
    // The failure is reported to the viewer once, not on every retry.
    CHECK(sent.frames.size() == 2);
    CHECK(sent.frames[1] == (std::vector<uint8_t>{kGamepadStatusOpcode, 1, 1, 0, 0}));
}

void testTraffic() {
    auto owned = std::make_unique<FakeBackend>();
    Sent sent;
    VirtualGamepads pads(std::move(owned), &Sent::cb, &sent);
    for (uint16_t seq : {1, 2, 5, 4}) {
        auto p = packet(0, true, seq);
        pads.receive(p.data(), p.size());
    }
    const auto traffic = pads.traffic();
    CHECK(traffic[0].plugged && !traffic[1].plugged);
    CHECK(traffic[0].received == 3);  // the late one is ignored
    CHECK(traffic[0].missing == 2);
}

} // namespace

int main() {
    testTraffic();
    testParse();
    testPlugSubmitOrderAndUnplug();
    testMissingDriver();
    testPlugFailureBacksOff();
    std::printf("PASS test_gamepad (%d checks)\n", g_checks);
    return 0;
}

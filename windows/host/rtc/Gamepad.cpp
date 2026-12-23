#include "Gamepad.h"
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstring>
#include <vector>

namespace tv {
namespace {
uint16_t readLE16(const uint8_t* p) {
    return static_cast<uint16_t>(p[0] | (p[1] << 8));
}
int16_t readLEI16(const uint8_t* p) {
    return static_cast<int16_t>(readLE16(p));
}
constexpr uint64_t kPlugRetryMs = 2000;

std::mutex g_liveMutex;
std::vector<VirtualGamepads*> g_live;
std::atomic<uint64_t> g_rumbles{0};

void addLive(VirtualGamepads* pads) {
    std::lock_guard lock(g_liveMutex);
    g_live.push_back(pads);
}
void removeLive(VirtualGamepads* pads) {
    std::lock_guard lock(g_liveMutex);
    g_live.erase(std::remove(g_live.begin(), g_live.end(), pads), g_live.end());
}
}

bool parseGamepadPacket(const uint8_t* data, size_t len, GamepadPacket& out) {
    // type(u8=0x0a) index(u8) flags(u8: bit0=connected) seq(u16)
    // buttons(u16) lt(u8) rt(u8) lx(i16) ly(i16) rx(i16) ry(i16)
    if (!data || len != kGamepadPacketSize || data[0] != kGamepadOpcode) return false;
    if (data[1] >= kMaxGamepads || (data[2] & ~0x01u) != 0) return false;
    out.index = data[1];
    out.connected = (data[2] & 0x01u) != 0;
    out.seq = readLE16(data + 3);
    out.report.buttons = readLE16(data + 5);
    out.report.leftTrigger = data[7];
    out.report.rightTrigger = data[8];
    out.report.thumbLX = readLEI16(data + 9);
    out.report.thumbLY = readLEI16(data + 11);
    out.report.thumbRX = readLEI16(data + 13);
    out.report.thumbRY = readLEI16(data + 15);
    return true;
}

VirtualGamepads::VirtualGamepads(NotifyFn notify, void* ctx)
    : notify_(notify), ctx_(ctx), backend_(makeViGEmBackend(&VirtualGamepads::onRumble, this)) {
    addLive(this);
}

VirtualGamepads::VirtualGamepads(std::unique_ptr<GamepadBackend> backend, NotifyFn notify, void* ctx)
    : notify_(notify), ctx_(ctx), backend_(std::move(backend)) {
    addLive(this);
}

VirtualGamepads::~VirtualGamepads() {
    removeLive(this);
    close();
}

void VirtualGamepads::onRumble(void* ctx, uint8_t slot, uint8_t largeMotor, uint8_t smallMotor) {
    // Runs on a backend thread; must not take mutex_ (unplug waits for that thread).
    auto* self = static_cast<VirtualGamepads*>(ctx);
    if (!self->notify_ || slot >= kMaxGamepads) return;
    if (largeMotor || smallMotor) g_rumbles.fetch_add(1, std::memory_order_relaxed);
    const uint8_t frame[4] = {kGamepadRumbleOpcode, slot, largeMotor, smallMotor};
    self->notify_(self->ctx_, frame, sizeof(frame));
}

namespace {
std::atomic<unsigned> g_totalPlugged{0};
std::atomic<uint64_t> g_messages{0};
std::atomic<uint64_t> g_lastMessageMs{0};
std::atomic<int> g_problem{0};  // 0 none, 1 driver, 2 add

uint64_t steadyMs() {
    return static_cast<uint64_t>(std::chrono::duration_cast<std::chrono::milliseconds>(
                                     std::chrono::steady_clock::now().time_since_epoch())
                                     .count());
}
}

VirtualGamepads::Diagnostics VirtualGamepads::diagnostics() {
    Diagnostics d;
    d.messages = g_messages.load(std::memory_order_relaxed);
    if (d.messages) {
        const uint64_t ago = steadyMs() - g_lastMessageMs.load(std::memory_order_relaxed);
        d.secondsSinceLast = static_cast<int>(ago / 1000);
    }
    const int problem = g_problem.load(std::memory_order_relaxed);
    d.rumbles = g_rumbles.load(std::memory_order_relaxed);
    d.problem = problem == 1 ? "driver" : problem == 2 ? "add" : "";
    return d;
}

unsigned VirtualGamepads::testRumble(uint8_t strength) {
    unsigned told = 0;
    std::lock_guard live(g_liveMutex);
    for (auto* pads : g_live) {
        std::lock_guard lock(pads->mutex_);
        if (pads->closed_ || !pads->notify_) continue;
        for (uint8_t i = 0; i < kMaxGamepads; ++i) {
            if (!pads->pads_[i].plugged) continue;
            const uint8_t frame[4] = {kGamepadRumbleOpcode, i, strength, strength};
            pads->notify_(pads->ctx_, frame, sizeof(frame));
            ++told;
        }
    }
    return told;
}

unsigned VirtualGamepads::totalPlugged() {
    return g_totalPlugged.load(std::memory_order_relaxed);
}

void VirtualGamepads::receive(const uint8_t* data, size_t len) {
    GamepadPacket packet;
    if (!parseGamepadPacket(data, len, packet)) return;
    g_messages.fetch_add(1, std::memory_order_relaxed);
    g_lastMessageMs.store(steadyMs(), std::memory_order_relaxed);
    std::lock_guard lock(mutex_);
    if (closed_ || !backend_) return;
    if (!statusSent_) {
        statusSent_ = true;
        available_ = backend_->available();
        g_problem.store(available_ ? 0 : 1, std::memory_order_relaxed);
        if (notify_) {
            const uint8_t frame[2] = {kGamepadStatusOpcode, available_ ? uint8_t{1} : uint8_t{0}};
            notify_(ctx_, frame, sizeof(frame));
        }
    }
    if (!available_) return;

    Pad& pad = pads_[packet.index];
    if (!packet.connected) {
        if (pad.plugged) {
            backend_->unplug(packet.index);
            g_totalPlugged.fetch_sub(1, std::memory_order_relaxed);
        }
        pad = Pad{};
        return;
    }
    // Packets arrive on an unordered channel; drop anything older than the last applied.
    const int ahead = static_cast<int16_t>(static_cast<uint16_t>(packet.seq - pad.seq));
    if (pad.hasSeq && ahead <= 0) return;
    const bool wasRunning = pad.hasSeq;
    if (!pad.plugged) {
        const uint64_t now = GetTickCount64();
        if (now < pad.plugRetryAtMs) return;
        const bool ok = backend_->plug(packet.index);
        g_problem.store(ok ? 0 : 2, std::memory_order_relaxed);
        // Tell the viewer whether the virtual controller was added, once per attempt
        // series, so it can show "controller connected" or what went wrong.
        if (notify_ && (ok || !pad.failReported)) {
            const uint8_t frame[5] = {kGamepadStatusOpcode, 1, 1, packet.index, ok ? uint8_t{1} : uint8_t{0}};
            notify_(ctx_, frame, sizeof(frame));
        }
        if (!ok) {
            pad.failReported = true;
            pad.plugRetryAtMs = now + kPlugRetryMs;
            return;
        }
        pad.plugged = true;
        g_totalPlugged.fetch_add(1, std::memory_order_relaxed);
    }
    pad.hasSeq = true;
    pad.seq = packet.seq;
    ++pad.received;
    if (wasRunning && ahead > 1) pad.missing += static_cast<uint64_t>(ahead - 1);
    if (std::memcmp(&pad.report, &packet.report, sizeof(pad.report)) != 0) {
        const uint64_t now = steadyMs();
        ++pad.changes;
        // Longer pauses are the controller being held still, not a delay.
        if (pad.changedAtMs && now - pad.changedAtMs < 500)
            pad.longestGapMs = std::max(pad.longestGapMs, now - pad.changedAtMs);
        pad.changedAtMs = now;
    }
    // The viewer repeats an idle controller's state as a heartbeat. Windows counts every
    // report as fresh input, and many games hide the mouse pointer while a controller
    // seems active, so only real changes go through.
    if (pad.submitted && std::memcmp(&pad.report, &packet.report, sizeof(pad.report)) == 0) return;
    pad.submitted = backend_->submit(packet.index, packet.report);
    pad.report = packet.report;
}

std::array<VirtualGamepads::Traffic, kMaxGamepads> VirtualGamepads::traffic() {
    std::array<Traffic, kMaxGamepads> out{};
    std::lock_guard lock(mutex_);
    for (unsigned i = 0; i < kMaxGamepads; ++i) {
        Pad& pad = pads_[i];
        out[i] = {pad.plugged, pad.received, pad.changes, pad.missing, pad.longestGapMs, pad.report};
        pad.longestGapMs = 0;
    }
    return out;
}

void VirtualGamepads::unplugAllLocked() {
    for (unsigned i = 0; i < kMaxGamepads; ++i) {
        if (pads_[i].plugged) {
            if (backend_) backend_->unplug(static_cast<uint8_t>(i));
            g_totalPlugged.fetch_sub(1, std::memory_order_relaxed);
        }
        pads_[i] = Pad{};
    }
}

void VirtualGamepads::close() {
    std::lock_guard lock(mutex_);
    closed_ = true;
    unplugAllLocked();
}

unsigned VirtualGamepads::pluggedCount() const {
    std::lock_guard lock(mutex_);
    unsigned count = 0;
    for (const auto& pad : pads_) count += pad.plugged ? 1u : 0u;
    return count;
}

} // namespace tv

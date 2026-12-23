#pragma once
// Virtual game controllers for streamed sessions.
//
// The viewer sends each controller's full state (opcode 0x0a, see
// web/gamepad.js). The host keeps one virtual Xbox 360 controller per viewer
// slot, so games see an ordinary XInput pad as if it were plugged in by USB.
// On Windows the virtual pads come from the ViGEmBus driver, which must be
// installed on the host; without it the viewer is told once (opcode 0x18).
#include <windows.h>
#include <array>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <mutex>

namespace tv {

constexpr uint8_t kGamepadOpcode = 0x0Au;
constexpr uint8_t kGamepadRumbleOpcode = 0x17u;
constexpr uint8_t kGamepadStatusOpcode = 0x18u;
constexpr size_t kGamepadPacketSize = 17;
constexpr unsigned kMaxGamepads = 4;

// Same layout as XINPUT_GAMEPAD / ViGEm's XUSB_REPORT.
struct GamepadReport {
    uint16_t buttons = 0;
    uint8_t leftTrigger = 0;
    uint8_t rightTrigger = 0;
    int16_t thumbLX = 0;
    int16_t thumbLY = 0;
    int16_t thumbRX = 0;
    int16_t thumbRY = 0;
};
static_assert(sizeof(GamepadReport) == 12, "GamepadReport must match XUSB_REPORT");

struct GamepadPacket {
    uint8_t index = 0;
    bool connected = false;
    uint16_t seq = 0;
    GamepadReport report{};
};

// Parses a 17-byte viewer packet; false for anything malformed.
bool parseGamepadPacket(const uint8_t* data, size_t len, GamepadPacket& out);

class GamepadBackend {
public:
    // Called from a backend thread when a game sets rumble on a slot.
    using RumbleFn = void (*)(void* ctx, uint8_t slot, uint8_t largeMotor, uint8_t smallMotor);
    virtual ~GamepadBackend() = default;
    virtual bool available() = 0;
    virtual bool plug(uint8_t slot) = 0;
    virtual bool submit(uint8_t slot, const GamepadReport& report) = 0;
    virtual void unplug(uint8_t slot) = 0;
};

// ViGEmBus backend (virtual Xbox 360 controllers).
std::unique_ptr<GamepadBackend> makeViGEmBackend(GamepadBackend::RumbleFn rumble, void* ctx);

class VirtualGamepads {
public:
    // What arrived for one controller, for the viewer's diagnostics.
    struct Traffic {
        bool plugged = false;
        uint64_t received = 0;    // packets
        uint64_t changes = 0;     // packets with new input
        uint64_t missing = 0;     // sent but not (or not yet) arrived, by sequence number
        uint64_t longestGapMs = 0; // longest pause within continuous movement since the last reading
        GamepadReport report{};
    };
    // Also starts a new longest-gap measurement.
    std::array<Traffic, kMaxGamepads> traffic();

    // Sends a host->viewer binary message (rumble or status).
    using NotifyFn = void (*)(void* ctx, const uint8_t* data, size_t len);

    VirtualGamepads(NotifyFn notify, void* ctx);
    // For tests: inject a backend instead of ViGEmBus.
    VirtualGamepads(std::unique_ptr<GamepadBackend> backend, NotifyFn notify, void* ctx);
    ~VirtualGamepads();
    VirtualGamepads(const VirtualGamepads&) = delete;
    VirtualGamepads& operator=(const VirtualGamepads&) = delete;

    void receive(const uint8_t* data, size_t len);
    // Unplugs every pad and ignores later packets.
    void close();
    unsigned pluggedCount() const;
    // Virtual controllers plugged by every viewer session on this PC.
    static unsigned totalPlugged();

    // What viewers have sent since the host started, for Games & settings.
    struct Diagnostics {
        uint64_t messages = 0;        // controller packets received
        int secondsSinceLast = -1;    // -1: none yet
        const char* problem = "";     // "", "driver" (can't open ViGEmBus) or "add" (plug failed)
        uint64_t rumbles = 0;         // vibration commands games have sent
    };
    static Diagnostics diagnostics();
    // Vibrates (or stops) every connected controller, for the test in Games & settings.
    // Returns how many were told.
    static unsigned testRumble(uint8_t strength);

private:
    static void onRumble(void* ctx, uint8_t slot, uint8_t largeMotor, uint8_t smallMotor);
    void unplugAllLocked();

    struct Pad {
        bool plugged = false;
        bool hasSeq = false;
        uint16_t seq = 0;
        uint64_t plugRetryAtMs = 0;
        bool submitted = false;
        GamepadReport report{};
        bool failReported = false;
        uint64_t received = 0, changes = 0, missing = 0, longestGapMs = 0, changedAtMs = 0;
    };

    NotifyFn notify_;
    void* ctx_;
    std::unique_ptr<GamepadBackend> backend_;
    mutable std::mutex mutex_;
    Pad pads_[kMaxGamepads]{};
    bool statusSent_ = false;
    bool available_ = false;
    bool closed_ = false;
};

} // namespace tv

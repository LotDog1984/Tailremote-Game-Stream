// Minimal ViGEmBus client: plugs virtual Xbox 360 controllers and forwards
// their reports and rumble. Talks to the bus driver directly with the IOCTLs
// and structures from ViGEmClient (MIT, (c) Benjamin Hoeglinger-Stelzer,
// include/ViGEm/km/BusShared.h), so no extra DLL ships with the host.
#include "Gamepad.h"
#include <setupapi.h>
#include <winioctl.h>
#include <vector>

namespace tv {
namespace {

// {96E42B22-F5E9-42F8-B043-ED0F932F014F}
constexpr GUID kViGEmBusInterface = {0x96E42B22, 0xF5E9, 0x42F8, {0xB0, 0x43, 0xED, 0x0F, 0x93, 0x2F, 0x01, 0x4F}};

constexpr ULONG kViGEmCommonVersion = 0x0001;
constexpr DWORD kIoctlBase = 0x801;
constexpr DWORD busIoctl(DWORD index, DWORD access) {
    return CTL_CODE(FILE_DEVICE_BUS_EXTENDER, index, METHOD_BUFFERED, access);
}
constexpr DWORD kIoctlPlugin = busIoctl(kIoctlBase + 0x000, FILE_WRITE_DATA);
constexpr DWORD kIoctlUnplug = busIoctl(kIoctlBase + 0x001, FILE_WRITE_DATA);
constexpr DWORD kIoctlCheckVersion = busIoctl(kIoctlBase + 0x002, FILE_WRITE_DATA);
constexpr DWORD kIoctlWaitReady = busIoctl(kIoctlBase + 0x003, FILE_WRITE_DATA);
constexpr DWORD kIoctlXusbNotification = busIoctl(kIoctlBase + 0x200, FILE_WRITE_DATA | FILE_READ_DATA);
constexpr DWORD kIoctlXusbSubmit = busIoctl(kIoctlBase + 0x201, FILE_WRITE_DATA);

constexpr ULONG kTargetXbox360Wired = 0;
constexpr USHORT kXbox360VendorId = 0x045E;
constexpr USHORT kXbox360ProductId = 0x028E;
constexpr ULONG kMaxSerial = 16;

struct PluginTarget { ULONG Size; ULONG SerialNo; ULONG TargetType; USHORT VendorId; USHORT ProductId; };
struct SerialRequest { ULONG Size; ULONG SerialNo; };
struct CheckVersion { ULONG Size; ULONG Version; };
struct XusbNotification { ULONG Size; ULONG SerialNo; UCHAR LargeMotor; UCHAR SmallMotor; UCHAR LedNumber; };
struct XusbSubmit { ULONG Size; ULONG SerialNo; GamepadReport Report; };
static_assert(sizeof(PluginTarget) == 16, "VIGEM_PLUGIN_TARGET layout");
static_assert(sizeof(XusbNotification) == 12, "XUSB_REQUEST_NOTIFICATION layout");
static_assert(sizeof(XusbSubmit) == 20, "XUSB_SUBMIT_REPORT layout");

bool busIo(HANDLE bus, DWORD code, void* in, DWORD inLen, void* out, DWORD outLen, DWORD timeoutMs = 2000) {
    OVERLAPPED ol{};
    ol.hEvent = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    if (!ol.hEvent) return false;
    DWORD transferred = 0;
    bool ok = false;
    if (DeviceIoControl(bus, code, in, inLen, out, outLen, &transferred, &ol) || GetLastError() == ERROR_IO_PENDING) {
        if (WaitForSingleObject(ol.hEvent, timeoutMs) != WAIT_OBJECT_0) CancelIoEx(bus, &ol);
        ok = GetOverlappedResult(bus, &ol, &transferred, TRUE) != FALSE;
    }
    CloseHandle(ol.hEvent);
    return ok;
}

HANDLE openBus() {
    HDEVINFO set = SetupDiGetClassDevsW(&kViGEmBusInterface, nullptr, nullptr, DIGCF_PRESENT | DIGCF_DEVICEINTERFACE);
    if (set == INVALID_HANDLE_VALUE) return INVALID_HANDLE_VALUE;
    HANDLE bus = INVALID_HANDLE_VALUE;
    SP_DEVICE_INTERFACE_DATA iface{};
    iface.cbSize = sizeof(iface);
    for (DWORD i = 0; bus == INVALID_HANDLE_VALUE && SetupDiEnumDeviceInterfaces(set, nullptr, &kViGEmBusInterface, i, &iface); ++i) {
        DWORD size = 0;
        SetupDiGetDeviceInterfaceDetailW(set, &iface, nullptr, 0, &size, nullptr);
        if (size < sizeof(SP_DEVICE_INTERFACE_DETAIL_DATA_W)) continue;
        std::vector<uint8_t> buf(size);
        auto* detail = reinterpret_cast<SP_DEVICE_INTERFACE_DETAIL_DATA_W*>(buf.data());
        detail->cbSize = sizeof(SP_DEVICE_INTERFACE_DETAIL_DATA_W);
        if (!SetupDiGetDeviceInterfaceDetailW(set, &iface, detail, size, &size, nullptr)) continue;
        HANDLE h = CreateFileW(detail->DevicePath, GENERIC_READ | GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE,
                               nullptr, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OVERLAPPED, nullptr);
        if (h == INVALID_HANDLE_VALUE) continue;
        CheckVersion version{sizeof(CheckVersion), kViGEmCommonVersion};
        if (busIo(h, kIoctlCheckVersion, &version, sizeof(version), nullptr, 0)) {
            bus = h;
        } else {
            CloseHandle(h);
        }
    }
    SetupDiDestroyDeviceInfoList(set);
    return bus;
}

class ViGEmBackend final : public GamepadBackend {
public:
    ViGEmBackend(RumbleFn rumble, void* ctx) : rumble_(rumble), ctx_(ctx) {}
    ~ViGEmBackend() override {
        for (uint8_t i = 0; i < kMaxGamepads; ++i) unplug(i);
        if (bus_ != INVALID_HANDLE_VALUE) CloseHandle(bus_);
    }

    bool available() override {
        if (!tried_) {
            tried_ = true;
            bus_ = openBus();
        }
        return bus_ != INVALID_HANDLE_VALUE;
    }

    bool plug(uint8_t slot) override {
        if (slot >= kMaxGamepads || !available()) return false;
        Slot& s = slots_[slot];
        if (s.serial) return true;
        // Serials are shared with every other ViGEm client on the machine; take the first free one.
        for (ULONG serial = 1; serial <= kMaxSerial; ++serial) {
            PluginTarget plugin{sizeof(PluginTarget), serial, kTargetXbox360Wired, kXbox360VendorId, kXbox360ProductId};
            if (!busIo(bus_, kIoctlPlugin, &plugin, sizeof(plugin), nullptr, 0)) continue;
            // Bus v1.17+: wait until the child device accepts reports. Older buses fail this; that is fine.
            SerialRequest ready{sizeof(SerialRequest), serial};
            busIo(bus_, kIoctlWaitReady, &ready, sizeof(ready), nullptr, 0, 3000);
            s.serial = serial;
            s.stop = CreateEventW(nullptr, TRUE, FALSE, nullptr);
            s.args = {this, slot, serial, s.stop};
            if (s.stop) s.thread = CreateThread(nullptr, 0, &ViGEmBackend::notificationThread, &s.args, 0, nullptr);
            return true;
        }
        return false;
    }

    bool submit(uint8_t slot, const GamepadReport& report) override {
        if (slot >= kMaxGamepads || !slots_[slot].serial) return false;
        XusbSubmit submit{sizeof(XusbSubmit), slots_[slot].serial, report};
        return busIo(bus_, kIoctlXusbSubmit, &submit, sizeof(submit), nullptr, 0);
    }

    void unplug(uint8_t slot) override {
        if (slot >= kMaxGamepads) return;
        Slot& s = slots_[slot];
        if (!s.serial) return;
        if (s.stop) SetEvent(s.stop);
        if (s.thread) {
            WaitForSingleObject(s.thread, 3000);
            CloseHandle(s.thread);
        }
        if (s.stop) CloseHandle(s.stop);
        SerialRequest unplug{sizeof(SerialRequest), s.serial};
        busIo(bus_, kIoctlUnplug, &unplug, sizeof(unplug), nullptr, 0);
        s = Slot{};
    }

private:
    struct ThreadArgs {
        ViGEmBackend* self;
        uint8_t slot;
        ULONG serial;
        HANDLE stop;
    };
    struct Slot {
        ULONG serial = 0;
        HANDLE thread = nullptr;
        HANDLE stop = nullptr;
        ThreadArgs args{};
    };

    // Keeps one rumble notification request pending per pad and forwards each completion.
    static DWORD WINAPI notificationThread(void* param) {
        const ThreadArgs args = *static_cast<ThreadArgs*>(param);
        ViGEmBackend* self = args.self;
        HANDLE done = CreateEventW(nullptr, TRUE, FALSE, nullptr);
        if (!done) return 0;
        for (;;) {
            XusbNotification note{sizeof(XusbNotification), args.serial, 0, 0, 0};
            OVERLAPPED ol{};
            ol.hEvent = done;
            ResetEvent(done);
            DWORD transferred = 0;
            if (!DeviceIoControl(self->bus_, kIoctlXusbNotification, &note, sizeof(note), &note, sizeof(note), &transferred, &ol) &&
                GetLastError() != ERROR_IO_PENDING) {
                break;
            }
            const HANDLE waits[2] = {done, args.stop};
            const DWORD w = WaitForMultipleObjects(2, waits, FALSE, INFINITE);
            if (w != WAIT_OBJECT_0) {
                CancelIoEx(self->bus_, &ol);
                GetOverlappedResult(self->bus_, &ol, &transferred, TRUE);
                break;
            }
            if (!GetOverlappedResult(self->bus_, &ol, &transferred, FALSE)) break;
            if (self->rumble_) self->rumble_(self->ctx_, args.slot, note.LargeMotor, note.SmallMotor);
        }
        CloseHandle(done);
        return 0;
    }

    RumbleFn rumble_;
    void* ctx_;
    HANDLE bus_ = INVALID_HANDLE_VALUE;
    bool tried_ = false;
    Slot slots_[kMaxGamepads]{};
};

} // namespace

std::unique_ptr<GamepadBackend> makeViGEmBackend(GamepadBackend::RumbleFn rumble, void* ctx) {
    return std::make_unique<ViGEmBackend>(rumble, ctx);
}

} // namespace tv

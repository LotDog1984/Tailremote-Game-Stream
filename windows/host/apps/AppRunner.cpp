#include "AppRunner.h"
#include "../I18n.h"
#include "../WinFs.h"
#include "../transfer/TransferInternal.h"
#include <shlobj.h>
#include <shellapi.h>
#include <tlhelp32.h>
#include <userenv.h>
#include <wincodec.h>
#include <wrl/client.h>
#include <algorithm>
#include <chrono>
#include <map>

namespace tv::apps {
namespace {
using Microsoft::WRL::ComPtr;
using Clock = std::chrono::steady_clock;

struct Handle {
    HANDLE h = nullptr;
    ~Handle() { if (h && h != INVALID_HANDLE_VALUE) CloseHandle(h); }
};

// Token of the signed-in user: the session user when this host runs as SYSTEM, else our own.
HANDLE userToken() {
    bool isSystem = false;
    if (transfer_detail::isLocalSystemProcess(isSystem) && isSystem) {
        return transfer_detail::querySessionUserToken();
    }
    HANDLE tok = nullptr;
    if (!OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY | TOKEN_DUPLICATE | TOKEN_ASSIGN_PRIMARY | TOKEN_IMPERSONATE, &tok)) return nullptr;
    return tok;
}

struct AsUser {
    bool active = false;
    explicit AsUser(HANDLE tok) {
        bool isSystem = false;
        if (tok && transfer_detail::isLocalSystemProcess(isSystem) && isSystem) active = ImpersonateLoggedOnUser(tok) != FALSE;
    }
    ~AsUser() { if (active) RevertToSelf(); }
};

bool endsWithI(const std::wstring& s, const wchar_t* suffix) {
    const size_t n = wcslen(suffix);
    return s.size() >= n && _wcsicmp(s.c_str() + s.size() - n, suffix) == 0;
}

std::string readSmall(const std::wstring& path) {
    Handle f{CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr, OPEN_EXISTING,
                         FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT, nullptr)};
    if (f.h == INVALID_HANDLE_VALUE) return {};
    BY_HANDLE_FILE_INFORMATION info{};
    if (!GetFileInformationByHandle(f.h, &info) ||
        (info.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT))) return {};
    if (info.nFileSizeHigh || info.nFileSizeLow > 1024 * 1024) return {};
    std::string out(info.nFileSizeLow, '\0');
    DWORD got = 0;
    if (!out.empty() && (!ReadFile(f.h, out.data(), DWORD(out.size()), &got, nullptr) || got != out.size())) return {};
    // Notepad may save with a UTF-8 BOM.
    if (out.size() >= 3 && static_cast<unsigned char>(out[0]) == 0xEF) out.erase(0, 3);
    return out;
}

std::string encodePng(IWICImagingFactory* factory, IWICBitmapSource* source, int size) {
    UINT w = 0, h = 0;
    if (FAILED(source->GetSize(&w, &h)) || !w || !h) return {};
    ComPtr<IWICFormatConverter> conv;
    if (FAILED(factory->CreateFormatConverter(&conv)) ||
        FAILED(conv->Initialize(source, GUID_WICPixelFormat32bppPBGRA, WICBitmapDitherTypeNone, nullptr, 0.0,
                                WICBitmapPaletteTypeCustom))) return {};
    // Fit inside size x size, keeping the aspect ratio.
    const double scale = std::min(double(size) / w, double(size) / h);
    const UINT sw = std::max(1u, UINT(w * scale)), sh = std::max(1u, UINT(h * scale));
    ComPtr<IWICBitmapScaler> scaler;
    if (FAILED(factory->CreateBitmapScaler(&scaler)) ||
        FAILED(scaler->Initialize(conv.Get(), sw, sh, WICBitmapInterpolationModeHighQualityCubic))) return {};
    ComPtr<IStream> stream;
    if (FAILED(CreateStreamOnHGlobal(nullptr, TRUE, &stream))) return {};
    ComPtr<IWICBitmapEncoder> enc;
    ComPtr<IWICBitmapFrameEncode> frame;
    WICPixelFormatGUID fmt = GUID_WICPixelFormat32bppPBGRA;
    if (FAILED(factory->CreateEncoder(GUID_ContainerFormatPng, nullptr, &enc)) ||
        FAILED(enc->Initialize(stream.Get(), WICBitmapEncoderNoCache)) ||
        FAILED(enc->CreateNewFrame(&frame, nullptr)) || FAILED(frame->Initialize(nullptr)) ||
        FAILED(frame->SetSize(sw, sh)) || FAILED(frame->SetPixelFormat(&fmt)) ||
        FAILED(frame->WriteSource(scaler.Get(), nullptr)) || FAILED(frame->Commit()) || FAILED(enc->Commit())) return {};
    STATSTG st{};
    HGLOBAL mem = nullptr;
    if (FAILED(stream->Stat(&st, STATFLAG_NONAME)) || FAILED(GetHGlobalFromStream(stream.Get(), &mem)) || !mem) return {};
    const auto* raw = static_cast<const char*>(GlobalLock(mem));
    if (!raw) return {};
    std::string png(raw, size_t(st.cbSize.QuadPart));
    GlobalUnlock(mem);
    return png;
}

std::wstring resolveProgram(const std::string& cmd) {
    std::wstring prog = i18n::toWide(commandProgram(cmd));
    if (prog.empty()) return {};
    wchar_t expanded[MAX_PATH * 2]{};
    if (ExpandEnvironmentStringsW(prog.c_str(), expanded, DWORD(std::size(expanded)))) prog = expanded;
    if (prog.find_first_of(L"\\/") != std::wstring::npos) return prog;
    wchar_t found[MAX_PATH]{};
    if (SearchPathW(nullptr, prog.c_str(), L".exe", DWORD(std::size(found)), found, nullptr)) return found;
    return {};
}

std::vector<DWORD> pidsNamed(const std::string& name, DWORD sessionId) {
    std::vector<DWORD> out;
    if (name.empty()) return out;
    Handle snap{CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0)};
    if (snap.h == INVALID_HANDLE_VALUE) return out;
    PROCESSENTRY32W pe{};
    pe.dwSize = sizeof(pe);
    for (BOOL ok = Process32FirstW(snap.h, &pe); ok; ok = Process32NextW(snap.h, &pe)) {
        DWORD sid = 0;
        if (processNameMatches(i18n::toUtf8(pe.szExeFile), name) && ProcessIdToSessionId(pe.th32ProcessID, &sid) &&
            sid == sessionId) {
            out.push_back(pe.th32ProcessID);
        }
    }
    return out;
}

// Processes in the session that run from dir (a game folder) or one of its subfolders.
std::vector<DWORD> pidsUnder(const std::string& dirUtf8, DWORD sessionId) {
    std::vector<DWORD> out;
    if (dirUtf8.size() < 4) return out;  // never "C:\"
    std::wstring dir = i18n::toWide(dirUtf8);
    for (auto& ch : dir) if (ch == L'/') ch = L'\\';
    while (!dir.empty() && dir.back() == L'\\') dir.pop_back();
    dir += L'\\';
    Handle snap{CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0)};
    if (snap.h == INVALID_HANDLE_VALUE) return out;
    PROCESSENTRY32W pe{};
    pe.dwSize = sizeof(pe);
    for (BOOL ok = Process32FirstW(snap.h, &pe); ok; ok = Process32NextW(snap.h, &pe)) {
        DWORD sid = 0;
        if (!ProcessIdToSessionId(pe.th32ProcessID, &sid) || sid != sessionId) continue;
        Handle p{OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pe.th32ProcessID)};
        if (!p.h) continue;
        wchar_t path[MAX_PATH * 2]{};
        DWORD n = DWORD(std::size(path));
        if (QueryFullProcessImageNameW(p.h, 0, path, &n) && n > dir.size() &&
            CompareStringOrdinal(path, int(dir.size()), dir.c_str(), int(dir.size()), TRUE) == CSTR_EQUAL) {
            out.push_back(pe.th32ProcessID);
        }
    }
    return out;
}

// The processes that mean "the game is running": its waitFor name, else
// anything running from its install folder.
std::vector<DWORD> followedPids(const AppEntry& e, DWORD sessionId) {
    if (!e.waitFor.empty()) return pidsNamed(e.waitFor, sessionId);
    if (!e.installDir.empty()) return pidsUnder(e.installDir, sessionId);
    return {};
}

BOOL CALLBACK closeWindowsOf(HWND hwnd, LPARAM lp) {
    const auto* pids = reinterpret_cast<const std::vector<DWORD>*>(lp);
    DWORD pid = 0;
    GetWindowThreadProcessId(hwnd, &pid);
    if (IsWindowVisible(hwnd) && GetWindow(hwnd, GW_OWNER) == nullptr &&
        std::find(pids->begin(), pids->end(), pid) != pids->end()) {
        PostMessageW(hwnd, WM_CLOSE, 0, 0);
    }
    return TRUE;
}
} // namespace

std::wstring appsJsonPath() {
    Handle tok{userToken()};
    PWSTR p = nullptr;
    if (FAILED(SHGetKnownFolderPath(FOLDERID_RoamingAppData, 0, tok.h, &p)) || !p) return {};
    std::wstring dir(p);
    CoTaskMemFree(p);
    return fs::join(fs::join(dir, L"TailremoteGameStream"), L"apps.json");
}

ParseResult loadApps() {
    Handle tok{userToken()};
    AsUser as(tok.h);
    const auto path = appsJsonPath();
    if (path.empty()) return {};
    const auto text = readSmall(path);
    if (text.empty()) return {};
    return parseApps(text);
}

std::wstring ensureAppsJson() {
    const auto path = appsJsonPath();
    if (path.empty()) return {};
    if (GetFileAttributesW(path.c_str()) != INVALID_FILE_ATTRIBUTES) return path;
    CreateDirectoryW(fs::parentPath(path).c_str(), nullptr);
    Handle f{CreateFileW(path.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_NEW, FILE_ATTRIBUTE_NORMAL, nullptr)};
    if (f.h == INVALID_HANDLE_VALUE) return GetLastError() == ERROR_FILE_EXISTS ? path : std::wstring{};
    const char* text = exampleAppsJson();
    DWORD wrote = 0;
    WriteFile(f.h, text, DWORD(strlen(text)), &wrote, nullptr);
    return path;
}

std::string appIconPng(const AppEntry& app, int size) {
    Handle tok{userToken()};
    AsUser as(tok.h);
    HRESULT hrInit = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    struct ComGuard { bool on; ~ComGuard() { if (on) CoUninitialize(); } } guard{SUCCEEDED(hrInit)};
    ComPtr<IWICImagingFactory> factory;
    if (FAILED(CoCreateInstance(CLSID_WICImagingFactory, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&factory)))) return {};

    std::wstring path;
    if (!app.image.empty()) {
        wchar_t expanded[MAX_PATH * 2]{};
        path = i18n::toWide(app.image);
        if (ExpandEnvironmentStringsW(path.c_str(), expanded, DWORD(std::size(expanded)))) path = expanded;
    } else if (!isUrlCommand(app.cmd)) {
        path = resolveProgram(app.cmd);
    }
    if (path.empty()) return {};
    DWORD attrs = GetFileAttributesW(path.c_str());
    if (attrs == INVALID_FILE_ATTRIBUTES || (attrs & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT))) return {};

    const bool picture = endsWithI(path, L".png") || endsWithI(path, L".jpg") || endsWithI(path, L".jpeg") ||
                         endsWithI(path, L".bmp") || endsWithI(path, L".gif");
    if (picture) {
        ComPtr<IWICBitmapDecoder> dec;
        ComPtr<IWICBitmapFrameDecode> frame;
        if (FAILED(factory->CreateDecoderFromFilename(path.c_str(), nullptr, GENERIC_READ, WICDecodeMetadataCacheOnDemand, &dec)) ||
            FAILED(dec->GetFrame(0, &frame))) return {};
        return encodePng(factory.Get(), frame.Get(), size);
    }
    // .exe, .ico, .lnk and anything else with a shell icon.
    HICON icon = nullptr;
    if (FAILED(SHDefExtractIconW(path.c_str(), 0, 0, &icon, nullptr, MAKELONG(size, 0))) || !icon) {
        SHFILEINFOW sfi{};
        if (!SHGetFileInfoW(path.c_str(), 0, &sfi, sizeof(sfi), SHGFI_ICON | SHGFI_LARGEICON) || !sfi.hIcon) return {};
        icon = sfi.hIcon;
    }
    ComPtr<IWICBitmap> bmp;
    HRESULT hr = factory->CreateBitmapFromHICON(icon, &bmp);
    DestroyIcon(icon);
    if (FAILED(hr)) return {};
    return encodePng(factory.Get(), bmp.Get(), size);
}

AppRunner::~AppRunner() {
    {
        std::lock_guard qlock(quitMu_);
        if (quitThread_.joinable()) quitThread_.join();
    }
    {
        std::lock_guard lock(mu_);
        stopping_ = true;
        ++generation_;
    }
    cv_.notify_all();
    if (thread_.joinable()) thread_.join();
    // The app keeps running if the host restarts; only our handles go.
    if (job_) CloseHandle(job_);
    if (port_) CloseHandle(port_);
}

void AppRunner::setOnExit(ExitFn fn) {
    std::lock_guard lock(mu_);
    onExit_ = std::move(fn);
}

RunningApp AppRunner::current() const {
    std::lock_guard lock(mu_);
    return cur_;
}

bool AppRunner::launch(const AppEntry& app, std::string& err, std::string* errCode) {
    std::unique_lock lock(mu_);
    if (cur_.running) {
        if (cur_.id == app.id) return true;
        err = cur_.name + " is already running. Quit it first.";
        if (errCode) *errCode = "app-running";
        return false;
    }
    Handle tok{userToken()};
    if (!tok.h) {
        err = "Sign in to Windows on the host first.";
        if (errCode) *errCode = "no-user";
        return false;
    }
    if (!ProcessIdToSessionId(GetCurrentProcessId(), &sessionId_)) sessionId_ = WTSGetActiveConsoleSessionId();

    // Every process the app starts stays in this job, so a launcher that starts
    // the real game is tracked until the game itself exits.
    Handle job{CreateJobObjectW(nullptr, nullptr)};
    Handle port{CreateIoCompletionPort(INVALID_HANDLE_VALUE, nullptr, 0, 1)};
    JOBOBJECT_ASSOCIATE_COMPLETION_PORT assoc{};
    assoc.CompletionKey = job.h;
    assoc.CompletionPort = port.h;
    if (!job.h || !port.h ||
        !SetInformationJobObject(job.h, JobObjectAssociateCompletionPortInformation, &assoc, sizeof(assoc))) {
        err = "Could not prepare the app.";
        return false;
    }

    std::wstring cmd = i18n::toWide(app.cmd);
    wchar_t expanded[4096]{};
    if (ExpandEnvironmentStringsW(cmd.c_str(), expanded, DWORD(std::size(expanded)))) cmd = expanded;
    std::wstring program = resolveProgram(app.cmd);
    const bool direct = !isUrlCommand(app.cmd) && endsWithI(program, L".exe");
    std::wstring dir = i18n::toWide(app.workingDir);
    if (!dir.empty()) {
        if (ExpandEnvironmentStringsW(dir.c_str(), expanded, DWORD(std::size(expanded)))) dir = expanded;
    } else if (direct && program.find_first_of(L"\\/") != std::wstring::npos) {
        dir = fs::parentPath(program);
    }
    wchar_t sysDir[MAX_PATH]{};
    GetSystemDirectoryW(sysDir, MAX_PATH);
    // Shortcuts, scripts, URLs (steam://...) and elevated programs go through the shell.
    auto viaShell = [&] {
        return L"\"" + fs::join(sysDir, L"cmd.exe") + L"\" /d /c start \"\" " + cmd;
    };

    void* env = nullptr;
    CreateEnvironmentBlock(&env, tok.h, FALSE);
    wchar_t desktop[] = L"winsta0\\default";
    STARTUPINFOW si{};
    si.cb = sizeof(si);
    si.lpDesktop = desktop;
    PROCESS_INFORMATION pi{};
    auto start = [&](std::wstring line, DWORD extraFlags) {
        return CreateProcessAsUserW(tok.h, nullptr, line.data(), nullptr, nullptr, FALSE,
                                    CREATE_SUSPENDED | CREATE_UNICODE_ENVIRONMENT | CREATE_NEW_PROCESS_GROUP | extraFlags,
                                    env, dir.empty() ? nullptr : dir.c_str(), &si, &pi) != FALSE;
    };
    bool ok = direct ? start(cmd, 0) : start(viaShell(), CREATE_NO_WINDOW);
    if (!ok && direct && GetLastError() == ERROR_ELEVATION_REQUIRED) ok = start(viaShell(), CREATE_NO_WINDOW);
    const DWORD startErr = GetLastError();
    if (env) DestroyEnvironmentBlock(env);
    if (!ok) {
        err = "Could not start " + app.name + " (error " + std::to_string(startErr) + "). Check its cmd in apps.json.";
        if (errCode) *errCode = "launch-failed";
        return false;
    }
    AssignProcessToJobObject(job.h, pi.hProcess);
    ResumeThread(pi.hThread);
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);

    // Hand the previous run's thread its stop signal, then join it outside the lock.
    std::thread old = std::move(thread_);
    ++generation_;
    lock.unlock();
    cv_.notify_all();
    if (old.joinable()) old.join();
    lock.lock();
    if (job_) CloseHandle(job_);
    if (port_) CloseHandle(port_);
    job_ = job.h;
    port_ = port.h;
    job.h = nullptr;
    port.h = nullptr;
    entry_ = app;
    cur_ = RunningApp{app.id, app.name, true, app.detached};
    const uint64_t gen = ++generation_;
    thread_ = std::thread([this, gen] { monitor(gen); });
    return true;
}

std::vector<DWORD> AppRunner::trackedPids() {
    std::vector<DWORD> pids;
    if (job_) {
        struct { JOBOBJECT_BASIC_PROCESS_ID_LIST list; ULONG_PTR more[255]; } buf{};
        if (QueryInformationJobObject(job_, JobObjectBasicProcessIdList, &buf, sizeof(buf), nullptr)) {
            for (DWORD i = 0; i < buf.list.NumberOfProcessIdsInList; ++i) pids.push_back(DWORD(buf.list.ProcessIdList[i]));
        }
    }
    for (DWORD pid : followedPids(entry_, sessionId_)) pids.push_back(pid);
    return pids;
}

void AppRunner::monitor(uint64_t gen) {
    const auto started = Clock::now();
    bool jobEmpty = false;
    bool sawWaitFor = false;
    for (;;) {
        HANDLE port = nullptr;
        AppEntry entry;
        bool detached = false;
        {
            std::lock_guard lock(mu_);
            if (stopping_ || generation_ != gen) return;
            port = port_;
            entry = entry_;
            detached = cur_.detached;
        }
        DWORD msg = 0;
        ULONG_PTR key = 0;
        LPOVERLAPPED ov = nullptr;
        if (GetQueuedCompletionStatus(port, &msg, &key, &ov, 1000) && msg == JOB_OBJECT_MSG_ACTIVE_PROCESS_ZERO) {
            jobEmpty = true;
        }
        if (detached) continue;
        const auto elapsed = Clock::now() - started;
        if (!entry.waitFor.empty() || !entry.installDir.empty()) {
            DWORD sessionId = 0;
            {
                std::lock_guard lock(mu_);
                sessionId = sessionId_;
            }
            const bool present = !followedPids(entry, sessionId).empty();
            sawWaitFor = sawWaitFor || present;
            // Wait up to two minutes for a launcher to start the game, then follow the game.
            if (sawWaitFor ? !present : (jobEmpty && elapsed > std::chrono::minutes(2))) return finish(gen);
            continue;
        }
        if (!jobEmpty) continue;
        if (elapsed < std::chrono::seconds(5)) {
            // The command handed off to a program that was already running (a store
            // launcher or a steam:// link). Nothing left to follow: keep streaming
            // until the user quits, like Desktop.
            std::lock_guard lock(mu_);
            if (generation_ == gen) cur_.detached = true;
            continue;
        }
        return finish(gen);
    }
}

void AppRunner::finish(uint64_t gen) {
    ExitFn fn;
    std::string id;
    {
        std::lock_guard lock(mu_);
        if (generation_ != gen || !cur_.running) return;
        id = cur_.id;
        cur_ = RunningApp{};
        fn = onExit_;
    }
    if (fn) fn(id);
}

void AppRunner::requestQuit() {
    std::lock_guard qlock(quitMu_);
    if (quitThread_.joinable()) quitThread_.join();
    quitThread_ = std::thread([this] { quit(); });
}

void AppRunner::quit() {
    std::vector<DWORD> pids;
    uint64_t gen = 0;
    {
        std::lock_guard lock(mu_);
        if (!cur_.running) return;
        pids = trackedPids();
        gen = generation_;
    }
    // Polite first: close the app's windows, give it a few seconds to save.
    if (!pids.empty()) EnumWindows(closeWindowsOf, reinterpret_cast<LPARAM>(&pids));
    for (int i = 0; i < 50; ++i) {
        Sleep(100);
        std::lock_guard lock(mu_);
        if (generation_ != gen || !cur_.running) return;
        bool alive = false;
        for (DWORD pid : pids) {
            Handle p{OpenProcess(SYNCHRONIZE, FALSE, pid)};
            alive = alive || (p.h && WaitForSingleObject(p.h, 0) == WAIT_TIMEOUT);
        }
        if (!alive) break;
    }
    {
        std::lock_guard lock(mu_);
        if (generation_ != gen || !cur_.running) return;
        if (job_) TerminateJobObject(job_, 0);
        for (DWORD pid : followedPids(entry_, sessionId_)) {
            Handle p{OpenProcess(PROCESS_TERMINATE, FALSE, pid)};
            if (p.h) TerminateProcess(p.h, 0);
        }
    }
    finish(gen);
}


namespace {
std::wstring knownFolder(REFKNOWNFOLDERID id, HANDLE tok) {
    PWSTR p = nullptr;
    if (FAILED(SHGetKnownFolderPath(id, 0, tok, &p)) || !p) return {};
    std::wstring out(p);
    CoTaskMemFree(p);
    return out;
}
bool fileExists(const std::wstring& path) {
    const DWORD a = GetFileAttributesW(path.c_str());
    return a != INVALID_FILE_ATTRIBUTES && !(a & FILE_ATTRIBUTE_DIRECTORY);
}
std::wstring regString(HKEY root, const wchar_t* key, const wchar_t* value) {
    wchar_t buf[1024]{};
    DWORD size = sizeof(buf);
    if (RegGetValueW(root, key, value, RRF_RT_REG_SZ | RRF_RT_REG_EXPAND_SZ, nullptr, buf, &size) != ERROR_SUCCESS)
        return {};
    return buf;
}
template <class Fn>
void forEachFile(const std::wstring& dir, const wchar_t* pattern, Fn&& fn) {
    WIN32_FIND_DATAW fd{};
    HANDLE h = FindFirstFileW(fs::join(dir, pattern).c_str(), &fd);
    if (h == INVALID_HANDLE_VALUE) return;
    do {
        if (!(fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY)) fn(fs::join(dir, fd.cFileName), std::wstring(fd.cFileName));
    } while (FindNextFileW(h, &fd));
    FindClose(h);
}
void walkShortcuts(const std::wstring& dir, int depth, std::vector<InstalledApp>& out) {
    if (dir.empty() || depth > 3 || out.size() > 600) return;
    WIN32_FIND_DATAW fd{};
    HANDLE h = FindFirstFileW(fs::join(dir, L"*").c_str(), &fd);
    if (h == INVALID_HANDLE_VALUE) return;
    do {
        const std::wstring name = fd.cFileName;
        if (name == L"." || name == L"..") continue;
        const std::wstring full = fs::join(dir, name);
        if (fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) {
            walkShortcuts(full, depth + 1, out);
            continue;
        }
        const bool lnk = endsWithI(name, L".lnk"), url = endsWithI(name, L".url");
        if (!lnk && !url) continue;
        std::string title = i18n::toUtf8(name.substr(0, name.size() - 4));
        if (!isUsefulShortcutName(title)) continue;
        InstalledApp a;
        a.source = "Start menu";
        a.name = title;
        a.cmd = i18n::toUtf8(full);
        a.image = a.cmd;
        out.push_back(std::move(a));
    } while (FindNextFileW(h, &fd));
    FindClose(h);
}
void findSteam(HANDLE tok, std::vector<InstalledApp>& out) {
    std::wstring steam = regString(HKEY_LOCAL_MACHINE, L"SOFTWARE\\WOW6432Node\\Valve\\Steam", L"InstallPath");
    if (steam.empty()) {
        AsUser as(tok);
        HKEY cu = nullptr;
        if (RegOpenCurrentUser(KEY_READ, &cu) == ERROR_SUCCESS) {
            steam = regString(cu, L"Software\\Valve\\Steam", L"SteamPath");
            RegCloseKey(cu);
        }
        for (auto& ch : steam) if (ch == L'/') ch = L'\\';
    }
    if (steam.empty()) return;
    std::vector<std::wstring> libs{steam};
    for (const auto& p : parseSteamLibraryFolders(readSmall(fs::join(steam, L"steamapps\\libraryfolders.vdf")))) {
        std::wstring w = i18n::toWide(p);
        bool dup = false;
        for (const auto& l : libs) dup = dup || CompareStringOrdinal(l.c_str(), -1, w.c_str(), -1, TRUE) == CSTR_EQUAL;
        if (!dup) libs.push_back(w);
    }
    const std::wstring cache = fs::join(steam, L"appcache\\librarycache");
    for (const auto& lib : libs) {
        const std::wstring apps = fs::join(lib, L"steamapps");
        forEachFile(apps, L"appmanifest_*.acf", [&](const std::wstring& path, const std::wstring&) {
            std::string id, name, dir;
            if (!parseSteamAppManifest(readSmall(path), id, name, dir) || isSteamTool(id, name)) return;
            InstalledApp a;
            a.source = "Steam";
            a.name = name;
            a.cmd = "steam://rungameid/" + id;
            a.installDir = i18n::toUtf8(fs::join(fs::join(apps, L"common"), i18n::toWide(dir)));
            const std::wstring wid = i18n::toWide(id);
            for (const auto& c : {fs::join(cache, wid + L"_library_600x900.jpg"),
                                  fs::join(fs::join(cache, wid), L"library_600x900.jpg"),
                                  fs::join(cache, wid + L"_icon.jpg")}) {
                if (fileExists(c)) { a.image = i18n::toUtf8(c); break; }
            }
            out.push_back(std::move(a));
        });
    }
}
void findEpic(std::vector<InstalledApp>& out) {
    const std::wstring data = knownFolder(FOLDERID_ProgramData, nullptr);
    if (data.empty()) return;
    forEachFile(fs::join(data, L"Epic\\EpicGamesLauncher\\Data\\Manifests"), L"*.item",
                [&](const std::wstring& path, const std::wstring&) {
                    InstalledApp a;
                    if (parseEpicManifest(readSmall(path), a)) out.push_back(std::move(a));
                });
}
void findGog(std::vector<InstalledApp>& out) {
    HKEY games = nullptr;
    if (RegOpenKeyExW(HKEY_LOCAL_MACHINE, L"SOFTWARE\\WOW6432Node\\GOG.com\\Games", 0, KEY_READ, &games) != ERROR_SUCCESS)
        return;
    wchar_t sub[256];
    for (DWORD i = 0;; ++i) {
        DWORD len = DWORD(std::size(sub));
        if (RegEnumKeyExW(games, i, sub, &len, nullptr, nullptr, nullptr, nullptr) != ERROR_SUCCESS) break;
        const std::wstring key = std::wstring(L"SOFTWARE\\WOW6432Node\\GOG.com\\Games\\") + sub;
        const std::wstring name = regString(HKEY_LOCAL_MACHINE, key.c_str(), L"gameName");
        const std::wstring exe = regString(HKEY_LOCAL_MACHINE, key.c_str(), L"exe");
        const std::wstring path = regString(HKEY_LOCAL_MACHINE, key.c_str(), L"path");
        if (name.empty() || exe.empty() || !fileExists(exe)) continue;
        InstalledApp a;
        a.source = "GOG";
        a.name = i18n::toUtf8(name);
        a.cmd = "\"" + i18n::toUtf8(exe) + "\"";
        a.installDir = i18n::toUtf8(path);
        a.image = i18n::toUtf8(exe);
        out.push_back(std::move(a));
    }
    RegCloseKey(games);
}
} // namespace

std::vector<InstalledApp> findInstalledApps() {
    std::vector<InstalledApp> out;
    Handle tok{userToken()};
    findSteam(tok.h, out);
    findEpic(out);
    findGog(out);
    std::vector<InstalledApp> shortcuts;
    walkShortcuts(knownFolder(FOLDERID_CommonPrograms, nullptr), 0, shortcuts);
    {
        AsUser as(tok.h);
        walkShortcuts(knownFolder(FOLDERID_Programs, tok.h), 0, shortcuts);
    }
    // A store game usually has a Start menu shortcut too: keep the store entry.
    for (auto& s : shortcuts) {
        bool dup = false;
        for (const auto& a : out) dup = dup || CompareStringOrdinal(i18n::toWide(a.name).c_str(), -1,
                                                                    i18n::toWide(s.name).c_str(), -1, TRUE) == CSTR_EQUAL;
        if (!dup) out.push_back(std::move(s));
    }
    return out;
}

bool userFileExists(const std::string& path) {
    if (path.empty()) return false;
    Handle tok{userToken()};
    AsUser as(tok.h);
    wchar_t expanded[MAX_PATH * 2]{};
    std::wstring w = i18n::toWide(path);
    if (ExpandEnvironmentStringsW(w.c_str(), expanded, DWORD(std::size(expanded)))) w = expanded;
    return fileExists(w);
}

bool saveApps(const std::vector<AppEntry>& apps, std::string& err) {
    Handle tok{userToken()};
    if (!tok.h) { err = "Sign in to Windows on this PC first."; return false; }
    AsUser as(tok.h);
    const auto path = appsJsonPath();
    if (path.empty()) { err = "Could not find your AppData folder."; return false; }
    CreateDirectoryW(fs::parentPath(path).c_str(), nullptr);
    const std::string text = appsToJson(apps);
    const std::wstring tmp = path + L".tmp";
    {
        Handle f{CreateFileW(tmp.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr)};
        DWORD wrote = 0;
        if (f.h == INVALID_HANDLE_VALUE || !WriteFile(f.h, text.data(), DWORD(text.size()), &wrote, nullptr) ||
            wrote != text.size()) {
            err = "Could not save the game list.";
            return false;
        }
    }
    if (!MoveFileExW(tmp.c_str(), path.c_str(), MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)) {
        DeleteFileW(tmp.c_str());
        err = "Could not save the game list.";
        return false;
    }
    return true;
}

bool runAsUserViaShell(const std::wstring& commandLine, std::string& err) {
    Handle tok{userToken()};
    if (!tok.h) { err = "Sign in to Windows on this PC first."; return false; }
    wchar_t sysDir[MAX_PATH]{};
    GetSystemDirectoryW(sysDir, MAX_PATH);
    std::wstring line = L"\"" + fs::join(sysDir, L"cmd.exe") + L"\" /d /c start \"\" " + commandLine;
    void* env = nullptr;
    CreateEnvironmentBlock(&env, tok.h, FALSE);
    wchar_t desktop[] = L"winsta0\\default";
    STARTUPINFOW si{};
    si.cb = sizeof(si);
    si.lpDesktop = desktop;
    PROCESS_INFORMATION pi{};
    const BOOL ok = CreateProcessAsUserW(tok.h, nullptr, line.data(), nullptr, nullptr, FALSE,
                                         CREATE_UNICODE_ENVIRONMENT | CREATE_NO_WINDOW, env, nullptr, &si, &pi);
    const DWORD e = GetLastError();
    if (env) DestroyEnvironmentBlock(env);
    if (!ok) { err = "Could not start it (error " + std::to_string(e) + ")."; return false; }
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    return true;
}

std::wstring userTempDir() {
    Handle tok{userToken()};
    if (!tok.h) return {};
    const std::wstring local = knownFolder(FOLDERID_LocalAppData, tok.h);
    if (local.empty()) return {};
    const std::wstring dir = fs::join(local, L"Temp");
    CreateDirectoryW(dir.c_str(), nullptr);
    return dir;
}

} // namespace tv::apps

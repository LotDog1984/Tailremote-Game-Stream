#pragma once
// Starts launcher apps as the signed-in user and reports when they exit.
#include "AppConfig.h"
#include <windows.h>
#include <atomic>
#include <condition_variable>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace tv::apps {

// %APPDATA%\TailRemote\apps.json of the signed-in user.
std::wstring appsJsonPath();
// Reads and parses apps.json with the signed-in user's rights. A missing file is an empty list.
ParseResult loadApps();
// Creates apps.json from the template if it does not exist; returns its path (empty on failure).
std::wstring ensureAppsJson();
// PNG icon (size x size) for an app: its image file, else the command's program icon. Empty if none.
std::string appIconPng(const AppEntry& app, int size = 256);

struct RunningApp {
    std::string id;
    std::string name;
    bool running = false;
    bool detached = false;  // the stream is not ended when this app exits
};

class AppRunner {
public:
    using ExitFn = std::function<void(const std::string& id)>;
    AppRunner() = default;
    ~AppRunner();
    AppRunner(const AppRunner&) = delete;
    AppRunner& operator=(const AppRunner&) = delete;

    void setOnExit(ExitFn fn);
    // Starts app unless it is already running. Fails if another app is running.
    bool launch(const AppEntry& app, std::string& err, std::string* errCode = nullptr);
    // Asks the app's windows to close, then ends its processes. Reports exit through onExit.
    void quit();
    // quit() on a background thread that the runner owns (joined on destruction).
    void requestQuit();
    RunningApp current() const;

private:
    void monitor(uint64_t generation);
    void finish(uint64_t generation);
    std::vector<DWORD> trackedPids();

    mutable std::mutex mu_;
    std::condition_variable cv_;
    ExitFn onExit_;
    RunningApp cur_;
    AppEntry entry_;
    HANDLE job_ = nullptr;
    HANDLE port_ = nullptr;
    DWORD sessionId_ = 0;
    uint64_t generation_ = 0;
    bool stopping_ = false;
    std::thread thread_;
    std::mutex quitMu_;
    std::thread quitThread_;
};

} // namespace tv::apps

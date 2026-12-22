// "Games & settings" page on the PC itself (http://127.0.0.1:<port>/manage/index.html).
//
// The page runs in a normal browser, which can't send the local key header the
// panel uses. The tray/panel asks for a one-time code with the local key
// (POST /api/manage/code), opens /manage?code=..., and that request trades the
// code for an HttpOnly, SameSite=Strict cookie. With the cookie, requests to
// 127.0.0.1 count as local, so the page can use the panel's own APIs.
#include "HostInternal.h"
#include "DirectNetwork.h"
#include "SettingsStore.h"
#include "apps/AppRunner.h"
#include "updater/Updater.h"
#include "WinFs.h"
#include "HttpClient.h"
#include "I18n.h"
#include "rtc/Gamepad.h"
#include <shlobj.h>
#include <bcrypt.h>
#include <algorithm>
#include <chrono>

namespace tv::host_detail {
namespace {
using Clock = std::chrono::steady_clock;
constexpr const char* kCookie = "tgs_manage";

// Pinned ViGEmBus installer (Nefarius, v1.22.0): the download is used only if
// it matches this SHA-256.
constexpr const wchar_t* kVigemUrl =
    L"https://github.com/nefarius/ViGEmBus/releases/download/v1.22.0/ViGEmBus_1.22.0_x64_x86_arm64.exe";
constexpr const char* kVigemSha256 = "89220a7865076b342892f98865f3499fb7c4cfd673159e89d352c360fd014c6a";

std::string cookieValue(const Req& r, const char* name) {
    if (!r.has_header("Cookie")) return {};
    const std::string header = r.get_header_value("Cookie");
    const std::string want = std::string(name) + "=";
    size_t pos = 0;
    while (pos < header.size()) {
        while (pos < header.size() && header[pos] == ' ') ++pos;
        const size_t semi = header.find(';', pos);
        const std::string part = header.substr(pos, semi == std::string::npos ? std::string::npos : semi - pos);
        if (part.rfind(want, 0) == 0) return part.substr(want.size());
        if (semi == std::string::npos) break;
        pos = semi + 1;
    }
    return {};
}

// 32 random bytes as 64 hex characters, for the one-time code and the session cookie.
std::string randomSecret() {
    unsigned char bytes[32]{};
    if (BCryptGenRandom(nullptr, bytes, sizeof(bytes), BCRYPT_USE_SYSTEM_PREFERRED_RNG) != 0) return {};
    static const char* hex = "0123456789abcdef";
    std::string out;
    out.reserve(64);
    for (unsigned char b : bytes) { out.push_back(hex[b >> 4]); out.push_back(hex[b & 15]); }
    return out;
}

bool onLocalHost(const HostState& state, const Req& r) {
    return !state.localHost.empty() && r.get_header_value("Host") == state.localHost && !r.has_header("X-Forwarded-For");
}

bool serviceExists(const wchar_t* name) {
    SC_HANDLE scm = OpenSCManagerW(nullptr, nullptr, SC_MANAGER_CONNECT);
    if (!scm) return false;
    SC_HANDLE svc = OpenServiceW(scm, name, SERVICE_QUERY_STATUS);
    const bool ok = svc != nullptr;
    if (svc) CloseServiceHandle(svc);
    CloseServiceHandle(scm);
    return ok;
}


bool validCodec(const std::string& c) { return c == "auto" || c == "AV1" || c == "H265" || c == "H264"; }
bool validResolution(const std::string& r) {
    static const char* ok[] = {"auto", "screen", "720p", "1080p", "1440p", "2160p", "native"};
    return std::any_of(std::begin(ok), std::end(ok), [&](const char* v) { return r == v; });
}
bool autoOrRange(const std::string& v, int lo, int hi) {
    if (v == "auto") return true;
    if (v.empty() || v.size() > 4 || !std::all_of(v.begin(), v.end(), [](char c) { return c >= '0' && c <= '9'; }))
        return false;
    const int n = std::stoi(v);
    return n >= lo && n <= hi;
}
} // namespace

bool manageCookieValid(HostState& state, const Req& r) {
    if (!onLocalHost(state, r)) return false;
    const std::string v = cookieValue(r, kCookie);
    if (v.size() < 32) return false;
    std::lock_guard lock(state.manage.mu);
    const auto now = Clock::now();
    for (const auto& [token, expiry] : state.manage.sessions) {
        if (expiry > now && constantTimeEqual(token, v)) return true;
    }
    return false;
}

bool manageBootstrapRequest(HostState& state, const Req& r) {
    if (r.method != "GET" || r.path != "/manage" || !onLocalHost(state, r)) return false;
    const std::string code = r.get_param_value("code");
    std::lock_guard lock(state.manage.mu);
    return !state.manage.code.empty() && Clock::now() < state.manage.codeExpiry &&
           constantTimeEqual(state.manage.code, code);
}

void addStreamDefaults(MutJsonVal payload) {
    auto settingsDoc = settings::read();
    auto d = settingsDoc.root()["streamDefaults"];
    if (!d.isObject()) return;
    auto out = payload.addObj("streamDefaults");
    if (auto c = d.str("codec"); validCodec(c)) out.set("codec", c);
    if (d["hdr"].isBool()) out.set("hdr", d.boolean("hdr"));
    if (d["gameMode"].isBool()) out.set("gameMode", d.boolean("gameMode"));
    if (auto r = d.str("resolution"); validResolution(r)) out.set("resolution", r);
    if (auto f = d.str("fpsCap"); autoOrRange(f, 24, 360)) {
        if (f == "auto") out.set("fpsCap", "auto"); else out.set("fpsCap", std::stoi(f));
    }
    if (auto b = d.str("bitrate"); autoOrRange(b, 1, 150)) {
        if (b == "auto") out.set("bitrate", "auto"); else out.set("bitrate", std::stoi(b));
    }
}

void registerManageRoutes(http::Server& srv, bool isDirect, HostState& state) {
    if (isDirect) return;  // LAN viewers never manage the PC

    // Panel/tray (with the local key header) asks for a one-time code.
    srv.Post("/api/manage/code", [&state](const Req& r, Res& res) {
        if (!state.keyLocal || !state.keyLocal(r)) return replyError(res, "Local access required.", 403);
        const std::string code = randomSecret();
        if (code.empty()) return replyError(res, "Could not create a code.", 500);
        {
            std::lock_guard lock(state.manage.mu);
            state.manage.code = code;
            state.manage.codeExpiry = Clock::now() + std::chrono::seconds(60);
        }
        auto doc = MutJsonDoc::object();
        doc.root().set("code", code).set("url", "http://" + state.localHost + "/manage?code=" + code);
        reply(res, doc);
    });

    srv.Get("/manage", [&state](const Req& r, Res& res) {
        if (!manageBootstrapRequest(state, r)) {
            res.status = 403;
            res.set_content("<p>This link has expired. Open <b>Games &amp; settings</b> again from the Tailremote Game Stream tray icon.</p>",
                            "text/html; charset=utf-8");
            return;
        }
        const std::string token = randomSecret();
        if (token.empty()) return replyError(res, "Could not start the settings session.", 500);
        {
            std::lock_guard lock(state.manage.mu);
            state.manage.code.clear();
            const auto now = Clock::now();
            auto& s = state.manage.sessions;
            s.erase(std::remove_if(s.begin(), s.end(), [&](const auto& e) { return e.second <= now; }), s.end());
            if (s.size() >= 8) s.erase(s.begin());
            s.emplace_back(token, now + std::chrono::hours(12));
        }
        res.set_header("Set-Cookie", std::string(kCookie) + "=" + token + "; Path=/; HttpOnly; SameSite=Strict");
        res.set_header("Cache-Control", "no-store");
        res.set_header("Location", "/manage/index.html");
        res.status = 302;
    });

    auto local = [&state](const Req& r) { return state.local && state.local(r); };

    srv.Get("/api/manage/apps", [local](const Req& r, Res& res) {
        if (!local(r)) return replyError(res, "Local access required.", 403);
        const auto parsed = apps::loadApps();
        auto doc = MutJsonDoc::object();
        auto list = doc.root().addArr("apps");
        for (const auto& a : parsed.apps) {
            auto row = list.pushObj();
            row.set("id", a.id).set("name", a.name).set("cmd", a.cmd).set("workingDir", a.workingDir)
               .set("image", a.image).set("waitFor", a.waitFor).set("installDir", a.installDir)
               .set("detached", a.detached);
        }
        auto w = doc.root().addArr("warnings");
        for (const auto& s : parsed.warnings) w.push(s);
        doc.root().set("path", i18n::toUtf8(apps::appsJsonPath()));
        reply(res, doc);
    });

    srv.Post("/api/manage/apps", [local, &state](const Req& r, Res& res) {
        if (!local(r)) return replyError(res, "Local access required.", 403);
        auto body = parseBody(r.body);
        if (!body || !body.root()["apps"].isArray()) return replyError(res, "Expected {\"apps\": [...]}.", 400);
        // Run the list through the same parser the launcher uses.
        auto parsed = apps::parseApps(r.body);
        if (!parsed.warnings.empty()) return replyError(res, parsed.warnings.front(), 400);
        std::string err;
        if (!apps::saveApps(parsed.apps, err)) return replyError(res, err, 500);
        (void)state;
        replyEmpty(res);
    });

    srv.Get("/api/manage/installed", [local](const Req& r, Res& res) {
        if (!local(r)) return replyError(res, "Local access required.", 403);
        const auto found = apps::findInstalledApps();
        auto doc = MutJsonDoc::object();
        auto list = doc.root().addArr("apps");
        for (const auto& a : found) {
            list.pushObj().set("source", a.source).set("name", a.name).set("cmd", a.cmd)
                .set("installDir", a.installDir).set("waitFor", a.waitFor).set("image", a.image);
        }
        reply(res, doc);
    });

    // Icon preview for a path (an exe, shortcut or picture) before it is saved.
    srv.Get("/api/manage/icon", [local](const Req& r, Res& res) {
        if (!local(r)) return replyError(res, "Local access required.", 403);
        apps::AppEntry e;
        e.image = r.get_param_value("path");
        e.cmd = e.image;
        if (e.image.empty() || e.image.size() > 1024) { res.status = 404; return; }
        auto png = apps::appIconPng(e, 128);
        if (png.empty()) { res.status = 404; return; }
        res.set_header("Cache-Control", "private, max-age=300");
        res.set_content(std::move(png), "image/png");
    });

    srv.Get("/api/manage/check", [local](const Req& r, Res& res) {
        if (!local(r)) return replyError(res, "Local access required.", 403);
        std::string p = r.get_param_value("path");
        if (p.size() >= 2 && p.front() == '"' && p.back() == '"') p = p.substr(1, p.size() - 2);
        auto doc = MutJsonDoc::object();
        doc.root().set("exists", apps::isUrlCommand(p) || apps::userFileExists(p)).set("path", p);
        reply(res, doc);
    });

    srv.Get("/api/manage/drivers", [local](const Req& r, Res& res) {
        if (!local(r)) return replyError(res, "Local access required.", 403);
        auto doc = MutJsonDoc::object();
        doc.root().addObj("vigem").set("installed", serviceExists(L"ViGEmBus"));
        doc.root().set("controllers", static_cast<int>(VirtualGamepads::totalPlugged()));
        const auto pads = VirtualGamepads::diagnostics();
        doc.root()
            .set("padMessages", static_cast<int>(std::min<uint64_t>(pads.messages, 1000000000)))
            .set("padSecondsAgo", pads.secondsSinceLast)
            .set("padProblem", pads.problem)
            .set("padRumbles", static_cast<int>(std::min<uint64_t>(pads.rumbles, 1000000000)));
        reply(res, doc);
    });

    srv.Post("/api/manage/rumble", [local](const Req& r, Res& res) {
        if (!local(r)) return replyError(res, "Local access required.", 403);
        const unsigned told = VirtualGamepads::testRumble(200);
        if (told) {
            Sleep(700);
            VirtualGamepads::testRumble(0);
        }
        auto doc = MutJsonDoc::object();
        doc.root().set("controllers", static_cast<int>(told));
        reply(res, doc);
    });

    srv.Post("/api/manage/drivers/vigem", [local](const Req& r, Res& res) {
        if (!local(r)) return replyError(res, "Local access required.", 403);
        if (serviceExists(L"ViGEmBus")) return replyEmpty(res);
        const std::wstring dir = apps::userTempDir();
        if (dir.empty()) return replyError(res, "Sign in to Windows on this PC first.", 409);
        const std::wstring dest = fs::join(dir, L"ViGEmBus_1.22.0_setup.exe");
        std::string err;
        if (!http::downloadFile(kVigemUrl, dest, err, L"TailremoteGameStream/1.0", 32ULL * 1024 * 1024))
            return replyError(res, "Download failed: " + err, 502);
        if (updater::computeFileSha256(dest) != kVigemSha256) {
            DeleteFileW(dest.c_str());
            return replyError(res, "The download did not match its checksum, so it was not run.", 502);
        }
        if (!apps::runAsUserViaShell(L"\"" + dest + L"\"", err)) return replyError(res, err, 500);
        auto doc = MutJsonDoc::object();
        doc.root().set("started", true);
        reply(res, doc);
    });

    srv.Get("/api/manage/defaults", [local](const Req& r, Res& res) {
        if (!local(r)) return replyError(res, "Local access required.", 403);
        auto doc = MutJsonDoc::object();
        addStreamDefaults(doc.root());
        reply(res, doc);
    });

    srv.Post("/api/manage/defaults", [local](const Req& r, Res& res) {
        if (!local(r)) return replyError(res, "Local access required.", 403);
        auto body = parseBody(r.body);
        if (!body || !body.root().isObject()) return replyError(res, "Invalid JSON body", 400);
        auto b = body.root();
        const std::string codec = b.str("codec", "auto"), resolution = b.str("resolution", "auto");
        const std::string fps = b["fpsCap"].isInt() ? std::to_string(b.i32("fpsCap")) : b.str("fpsCap", "auto");
        const std::string bitrate = b["bitrate"].isInt() ? std::to_string(b.i32("bitrate")) : b.str("bitrate", "auto");
        if (!validCodec(codec) || !validResolution(resolution) || !autoOrRange(fps, 24, 360) || !autoOrRange(bitrate, 1, 150))
            return replyError(res, "Invalid stream defaults.", 400);
        std::string err;
        const bool ok = settings::update([&](MutJsonVal root) {
            root.erase("streamDefaults");
            root.addObj("streamDefaults")
                .set("codec", codec).set("resolution", resolution).set("fpsCap", fps).set("bitrate", bitrate)
                .set("hdr", b.boolean("hdr", false)).set("gameMode", b.boolean("gameMode", true));
        }, &err);
        if (!ok) return replyError(res, err.empty() ? "Could not save." : err, 500);
        replyEmpty(res);
    });
}
} // namespace tv::host_detail

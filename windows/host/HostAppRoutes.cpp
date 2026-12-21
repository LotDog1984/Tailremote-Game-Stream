// Apollo-style app launcher: the viewer lists Desktop plus the apps in the
// signed-in user's apps.json, starts one, and streams it until it exits.
#include "HostInternal.h"
#include "apps/AppRunner.h"
#include <map>

namespace tv::host_detail {
namespace {
struct IconCache {
    std::mutex mu;
    std::map<std::string, std::string> pngByKey;  // key = id + image + cmd
};
IconCache& iconCache() {
    static IconCache cache;
    return cache;
}
const apps::AppEntry* findApp(const std::vector<apps::AppEntry>& list, const std::string& id) {
    for (const auto& a : list) if (a.id == id) return &a;
    return nullptr;
}
} // namespace

void endAppSessions(HostState& state, const std::string& id) {
    std::vector<std::shared_ptr<Session>> ended;
    {
        std::lock_guard lock(state.mutex);
        for (auto it = state.sessions.begin(); it != state.sessions.end(); ) {
            if (!id.empty() && it->second.appId == id) {
                recordSessionDiagLocked(state, it->second.session->diagnostics());
                ended.push_back(std::move(it->second.session));
                it = state.sessions.erase(it);
            } else {
                ++it;
            }
        }
    }
    if (ended.empty()) return;
    const std::string msg = "app-exited";
    for (const auto& s : ended) s->sendMessage(msg);
    // Let the notice leave before the transports close.
    Sleep(300);
    ended.clear();
}

void registerAppRoutes(http::Server& srv, bool isDirect, HostState& state) {
    (void)isDirect;
    srv.Get("/api/apps", [&state](const Req&, Res& res) {
        const auto parsed = apps::loadApps();
        const auto running = state.appRunner.current();
        auto doc = MutJsonDoc::object();
        auto root = doc.root();
        auto list = root.addArr("apps");
        list.pushObj().set("id", apps::kDesktopId).set("name", "Desktop").set("desktop", true);
        for (const auto& a : parsed.apps) {
            auto row = list.pushObj();
            row.set("id", a.id).set("name", a.name);
            if (a.detached) row.set("detached", true);
        }
        if (running.running) {
            root.addObj("running").set("id", running.id).set("name", running.name).set("detached", running.detached);
        }
        auto warnings = root.addArr("warnings");
        for (const auto& w : parsed.warnings) warnings.push(w);
        reply(res, doc);
    });
    srv.Get("/api/apps/{id}/icon", [](const Req& r, Res& res) {
        const auto parsed = apps::loadApps();
        const auto* app = findApp(parsed.apps, r.segment);
        if (!app) { res.status = 404; return; }
        const std::string key = app->id + '\n' + app->image + '\n' + app->cmd;
        std::string png;
        {
            std::lock_guard lock(iconCache().mu);
            auto it = iconCache().pngByKey.find(key);
            if (it != iconCache().pngByKey.end()) png = it->second;
        }
        if (png.empty()) {
            png = apps::appIconPng(*app);
            if (png.empty()) { res.status = 404; return; }
            std::lock_guard lock(iconCache().mu);
            if (iconCache().pngByKey.size() > 128) iconCache().pngByKey.clear();
            iconCache().pngByKey[key] = png;
        }
        res.set_header("Cache-Control", "private, max-age=300");
        res.set_content(std::move(png), "image/png");
    });
    srv.Post("/api/apps/{id}/launch", [&state](const Req& r, Res& res) {
        const std::string id = r.segment;
        if (id == apps::kDesktopId) return replyEmpty(res);
        const auto parsed = apps::loadApps();
        const auto* app = findApp(parsed.apps, id);
        if (!app) return replyError(res, "That app is not in apps.json any more.", 404);
        std::string err, code;
        if (!state.appRunner.launch(*app, err, &code)) {
            auto doc = MutJsonDoc::object();
            doc.root().set("code", code).set("error", err);
            const auto running = state.appRunner.current();
            if (running.running) doc.root().set("running", running.id);
            return reply(res, doc, code == "app-running" ? 409 : 500);
        }
        replyEmpty(res);
    });
    srv.Post("/api/apps/quit", [&state](const Req&, Res& res) {
        // Closing can take a few seconds while the app saves; do not hold the request.
        state.appRunner.requestQuit();
        replyEmpty(res, 202);
    });
}
} // namespace tv::host_detail

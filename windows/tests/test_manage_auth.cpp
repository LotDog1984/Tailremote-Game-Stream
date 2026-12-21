// Games & settings window: one-time code -> cookie -> page and API calls.
#include <winsock2.h>
#include <ws2tcpip.h>
#include "HostInternal.h"
#include "SettingsStore.h"
#include <atomic>
#include <cstdio>
#include <cstring>
#include <string>
#include <thread>
#include <vector>

using namespace tv;
using namespace tv::host_detail;

#define CHECK(cond)                                                              \
    do {                                                                         \
        if (!(cond)) {                                                           \
            std::fprintf(stderr, "FAIL: %s (%s:%d)\n", #cond, __FILE__, __LINE__); \
            return 1;                                                            \
        }                                                                        \
    } while (0)

namespace {

struct HttpReply {
    int status = 0;
    std::string headers;
    std::string body;
};

HttpReply rawRequest(int port, const std::string& method, const std::string& path,
                     const std::string& hostHeader,
                     const std::vector<std::pair<std::string, std::string>>& extraHeaders = {},
                     const std::string& body = {}) {
    HttpReply out;
    SOCKET fd = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (fd == INVALID_SOCKET) return out;

    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(static_cast<uint16_t>(port));
    inet_pton(AF_INET, "127.0.0.1", &addr.sin_addr);
    if (connect(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) {
        closesocket(fd);
        return out;
    }

    std::string req = method + " " + path + " HTTP/1.1\r\n"
                      "Host: " + hostHeader + "\r\n"
                      "Connection: close\r\n";
    for (const auto& [k, v] : extraHeaders) {
        req += k + ": " + v + "\r\n";
    }
    if (!body.empty()) {
        req += "Content-Length: " + std::to_string(body.size()) + "\r\n";
    }
    req += "\r\n" + body;

    size_t sent = 0;
    while (sent < req.size()) {
        int n = send(fd, req.data() + sent, static_cast<int>(req.size() - sent), 0);
        if (n <= 0) break;
        sent += static_cast<size_t>(n);
    }

    std::string raw;
    char buf[4096];
    for (;;) {
        int n = recv(fd, buf, sizeof(buf), 0);
        if (n <= 0) break;
        raw.append(buf, static_cast<size_t>(n));
    }
    closesocket(fd);

    const size_t sep = raw.find("\r\n\r\n");
    if (sep == std::string::npos) return out;
    out.headers = raw.substr(0, sep);
    out.body = raw.substr(sep + 4);
    const size_t sp1 = out.headers.find(' ');
    if (sp1 != std::string::npos) {
        out.status = std::atoi(out.headers.c_str() + sp1 + 1);
    }
    return out;
}


std::string headerValue(const std::string& headers, const std::string& name) {
    const std::string want = "\r\n" + name + ": ";
    const size_t at = headers.find(want);
    if (at == std::string::npos) return {};
    const size_t start = at + want.size();
    const size_t end = headers.find("\r\n", start);
    return headers.substr(start, end == std::string::npos ? std::string::npos : end - start);
}

std::string jsonString(const std::string& body, const std::string& key) {
    const std::string want = "\"" + key + "\":\"";
    const size_t at = body.find(want);
    if (at == std::string::npos) return {};
    const size_t start = at + want.size();
    return body.substr(start, body.find('"', start) - start);
}

} // namespace

int main() {
    HostState state;
    state.test = false;
    state.localKey = settings::generateLocalKey();
    state.net.authority = "win.ts.net:7453";
    state.tailscaleProxyVerifier = [](int, int) { return false; };

    http::Server srv;
    CHECK(srv.wsaOk());
    const int port = srv.bind_to_any_port("127.0.0.1");
    CHECK(port > 0);
    state.port = port;
    state.localHost = "127.0.0.1:" + std::to_string(port);
    state.keyLocal = [&](const Req& r) {
        return r.get_header_value("Host") == state.localHost && !r.has_header("X-Forwarded-For") &&
               constantTimeEqual(r.get_header_value("X-TailRemote-Local"), state.localKey);
    };
    state.local = [&](const Req& r) { return state.keyLocal(r) || manageCookieValid(state, r); };

    registerTailnetAuth(srv, state);
    registerManageRoutes(srv, false, state);
    srv.Get("/manage/index.html", [](const Req&, Res& res) { res.set_content("page", "text/html"); });
    srv.Post("/api/test-local", [&](const Req& r, Res& res) {
        if (!state.local(r)) return replyError(res, "Local access required.", 403);
        res.set_content("{\"ok\":true}", "application/json");
    });
    std::thread thread([&] { srv.listen_after_bind(); });

    const std::string origin = "http://" + state.localHost;
    int rc = 0;
    do {
        // The tray asks for a one-time code with the local key.
        auto codeRes = rawRequest(port, "POST", "/api/manage/code", state.localHost,
                                  {{"X-TailRemote-Local", state.localKey}, {"Origin", origin},
                                   {"Content-Type", "application/json"}}, "{}");
        if (codeRes.status != 200) { std::fprintf(stderr, "FAIL: code status=%d %s\n", codeRes.status, codeRes.body.c_str()); rc = 1; break; }
        const std::string code = jsonString(codeRes.body, "code");
        if (code.size() < 32) { std::fprintf(stderr, "FAIL: short code '%s'\n", code.c_str()); rc = 1; break; }

        // Without the key no code is handed out.
        auto noKey = rawRequest(port, "POST", "/api/manage/code", state.localHost,
                                {{"Origin", origin}, {"Content-Type", "application/json"}}, "{}");
        if (noKey.status != 403) { std::fprintf(stderr, "FAIL: code without key status=%d\n", noKey.status); rc = 1; break; }

        // The browser opens the link: cookie plus redirect.
        auto boot = rawRequest(port, "GET", "/manage?code=" + code, state.localHost);
        if (boot.status != 302) { std::fprintf(stderr, "FAIL: bootstrap status=%d %s\n", boot.status, boot.body.c_str()); rc = 1; break; }
        const std::string setCookie = headerValue(boot.headers, "Set-Cookie");
        const size_t semi = setCookie.find(';');
        const std::string cookie = setCookie.substr(0, semi);
        if (cookie.rfind("tgs_manage=", 0) != 0) { std::fprintf(stderr, "FAIL: cookie '%s'\n", setCookie.c_str()); rc = 1; break; }

        // The redirected page load carries the cookie and must be allowed.
        auto page = rawRequest(port, "GET", "/manage/index.html", state.localHost, {{"Cookie", "other=1; " + cookie}});
        if (page.status != 200 || page.body != "page") { std::fprintf(stderr, "FAIL: page with cookie status=%d %s\n", page.status, page.body.c_str()); rc = 1; break; }

        // API calls from the page (POST with Origin) work with the cookie.
        auto api = rawRequest(port, "POST", "/api/test-local", state.localHost,
                              {{"Cookie", cookie}, {"Origin", origin}, {"Content-Type", "application/json"}}, "{}");
        if (api.status != 200) { std::fprintf(stderr, "FAIL: api with cookie status=%d %s\n", api.status, api.body.c_str()); rc = 1; break; }

        // Not without the cookie, not with a wrong Origin, not through another Host.
        auto noCookie = rawRequest(port, "GET", "/manage/index.html", state.localHost);
        if (noCookie.status != 403) { std::fprintf(stderr, "FAIL: page without cookie status=%d\n", noCookie.status); rc = 1; break; }
        auto badOrigin = rawRequest(port, "POST", "/api/test-local", state.localHost,
                                    {{"Cookie", cookie}, {"Origin", "http://evil.example"}, {"Content-Type", "application/json"}}, "{}");
        if (badOrigin.status != 403) { std::fprintf(stderr, "FAIL: bad origin status=%d\n", badOrigin.status); rc = 1; break; }
        auto otherHost = rawRequest(port, "GET", "/manage/index.html", "win.ts.net:7453", {{"Cookie", cookie}});
        if (otherHost.status != 403) { std::fprintf(stderr, "FAIL: other host status=%d\n", otherHost.status); rc = 1; break; }
        auto wrongCookie = rawRequest(port, "GET", "/manage/index.html", state.localHost,
                                      {{"Cookie", "tgs_manage=" + std::string(64, 'a')}});
        if (wrongCookie.status != 403) { std::fprintf(stderr, "FAIL: wrong cookie status=%d\n", wrongCookie.status); rc = 1; break; }

        // The code works once.
        auto again = rawRequest(port, "GET", "/manage?code=" + code, state.localHost);
        if (again.status != 403) { std::fprintf(stderr, "FAIL: reused code status=%d\n", again.status); rc = 1; break; }
    } while (false);

    srv.stop();
    thread.join();
    if (rc == 0) std::puts("test_manage_auth: PASS");
    return rc;
}

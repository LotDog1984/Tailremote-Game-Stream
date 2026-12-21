#include "AppConfig.h"
#include "../json/Json.h"
#include <cctype>

namespace tv::apps {
namespace {
std::string trim(std::string_view s) {
    size_t a = 0, b = s.size();
    while (a < b && std::isspace(static_cast<unsigned char>(s[a]))) ++a;
    while (b > a && std::isspace(static_cast<unsigned char>(s[b - 1]))) --b;
    return std::string(s.substr(a, b - a));
}
bool validId(std::string_view id) {
    if (id.empty() || id.size() > 48) return false;
    for (char c : id) {
        if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-')) return false;
    }
    return true;
}
char lower(char c) { return static_cast<char>(std::tolower(static_cast<unsigned char>(c))); }
} // namespace

std::string slugify(std::string_view name) {
    std::string out;
    bool dash = false;
    for (char c : name) {
        const char l = lower(c);
        if ((l >= 'a' && l <= 'z') || (l >= '0' && l <= '9')) {
            if (dash && !out.empty()) out += '-';
            out += l;
            dash = false;
        } else {
            dash = true;
        }
        if (out.size() >= 40) break;
    }
    return out;
}

bool isUrlCommand(std::string_view cmd) {
    const auto colon = cmd.find("://");
    if (colon == std::string_view::npos || colon < 2) return false;
    for (size_t i = 0; i < colon; ++i) {
        const char c = cmd[i];
        if (!(std::isalnum(static_cast<unsigned char>(c)) || c == '+' || c == '-' || c == '.')) return false;
    }
    return std::isalpha(static_cast<unsigned char>(cmd[0])) != 0;
}

std::string commandProgram(std::string_view cmd) {
    std::string s = trim(cmd);
    if (s.empty()) return {};
    if (s[0] == '"') {
        const auto end = s.find('"', 1);
        return end == std::string::npos ? s.substr(1) : s.substr(1, end - 1);
    }
    const auto sp = s.find_first_of(" \t");
    return sp == std::string::npos ? s : s.substr(0, sp);
}

bool processNameMatches(std::string_view exePathOrName, std::string_view wanted) {
    const auto slash = exePathOrName.find_last_of("\\/");
    const auto base = slash == std::string_view::npos ? exePathOrName : exePathOrName.substr(slash + 1);
    if (base.size() != wanted.size() || wanted.empty()) return false;
    for (size_t i = 0; i < base.size(); ++i) {
        if (lower(base[i]) != lower(wanted[i])) return false;
    }
    return true;
}

ParseResult parseApps(std::string_view json) {
    ParseResult out;
    auto doc = JsonDoc::parse(std::string(json));
    if (!doc) {
        out.warnings.push_back("apps.json is not valid JSON");
        return out;
    }
    JsonVal list = doc.root().isArray() ? doc.root() : doc.root()["apps"];
    if (!list.isArray()) {
        out.warnings.push_back("apps.json needs an \"apps\" list");
        return out;
    }
    size_t index = 0;
    list.forEachArray([&](JsonVal v) {
        ++index;
        const std::string where = "App " + std::to_string(index);
        if (out.apps.size() >= kMaxApps) {
            out.warnings.push_back(where + ": skipped, at most " + std::to_string(kMaxApps) + " apps");
            return;
        }
        if (!v.isObject()) {
            out.warnings.push_back(where + ": skipped, not an object");
            return;
        }
        AppEntry e;
        e.name = trim(v.str("name"));
        e.cmd = trim(v.str("cmd"));
        e.workingDir = trim(v.str("workingDir"));
        e.image = trim(v.str("image"));
        e.waitFor = trim(v.str("waitFor"));
        e.installDir = trim(v.str("installDir"));
        e.detached = v.boolean("detached", false);
        if (e.name.empty() || e.name.size() > 80) {
            out.warnings.push_back(where + ": skipped, needs a name of 1-80 characters");
            return;
        }
        if (e.cmd.empty()) {
            out.warnings.push_back(where + " (" + e.name + "): skipped, needs a cmd");
            return;
        }
        if (e.waitFor.find_first_of("\\/") != std::string::npos) {
            out.warnings.push_back(where + " (" + e.name + "): waitFor must be a file name such as game.exe");
            e.waitFor.clear();
        }
        std::string id = v["id"].isString() ? trim(v.str("id")) : slugify(e.name);
        if (!validId(id)) id = "app";
        if (id == kDesktopId) id = "desktop-app";
        // Keep ids unique so links and the running-app marker stay unambiguous.
        std::string unique = id;
        for (int n = 2;; ++n) {
            bool taken = false;
            for (const auto& other : out.apps) taken = taken || other.id == unique;
            if (!taken) break;
            unique = id + "-" + std::to_string(n);
        }
        e.id = std::move(unique);
        out.apps.push_back(std::move(e));
    });
    return out;
}

std::string appsToJson(const std::vector<AppEntry>& apps) {
    auto doc = MutJsonDoc::object();
    doc.root().set("_help", "Edit this list in Tailremote Game Stream: tray icon > Games & settings.");
    auto list = doc.root().addArr("apps");
    for (const auto& a : apps) {
        auto row = list.pushObj();
        row.set("id", a.id).set("name", a.name).set("cmd", a.cmd);
        if (!a.workingDir.empty()) row.set("workingDir", a.workingDir);
        if (!a.image.empty()) row.set("image", a.image);
        if (!a.waitFor.empty()) row.set("waitFor", a.waitFor);
        if (!a.installDir.empty()) row.set("installDir", a.installDir);
        if (a.detached) row.set("detached", true);
    }
    return doc.dump(true) + "\n";
}

namespace {
// Reads the quoted tokens of a Valve KeyValues (VDF/ACF) file in order.
std::vector<std::string> vdfTokens(std::string_view text) {
    std::vector<std::string> out;
    for (size_t i = 0; i < text.size(); ++i) {
        if (text[i] != '"') continue;
        std::string tok;
        for (++i; i < text.size() && text[i] != '"'; ++i) {
            if (text[i] == '\\' && i + 1 < text.size()) {
                ++i;
                tok += text[i] == 'n' ? '\n' : text[i];
            } else {
                tok += text[i];
            }
        }
        out.push_back(std::move(tok));
    }
    return out;
}
bool ieq(std::string_view a, std::string_view b) {
    if (a.size() != b.size()) return false;
    for (size_t i = 0; i < a.size(); ++i) if (lower(a[i]) != lower(b[i])) return false;
    return true;
}
bool icontains(std::string_view hay, std::string_view needle) {
    if (needle.size() > hay.size()) return false;
    for (size_t i = 0; i + needle.size() <= hay.size(); ++i) {
        if (ieq(hay.substr(i, needle.size()), needle)) return true;
    }
    return false;
}
} // namespace

std::vector<std::string> parseSteamLibraryFolders(std::string_view vdf) {
    std::vector<std::string> out;
    const auto t = vdfTokens(vdf);
    for (size_t i = 0; i + 1 < t.size(); ++i) {
        if (ieq(t[i], "path") && !t[i + 1].empty()) {
            out.push_back(t[i + 1]);
            ++i;
        }
    }
    return out;
}

bool parseSteamAppManifest(std::string_view acf, std::string& appid, std::string& name, std::string& installdir) {
    appid.clear(); name.clear(); installdir.clear();
    const auto t = vdfTokens(acf);
    for (size_t i = 0; i + 1 < t.size(); ++i) {
        // Only the top-level values; nested blocks repeat some keys.
        if (appid.empty() && ieq(t[i], "appid")) appid = t[i + 1];
        else if (name.empty() && ieq(t[i], "name")) name = t[i + 1];
        else if (installdir.empty() && ieq(t[i], "installdir")) installdir = t[i + 1];
    }
    for (char ch : appid) if (ch < '0' || ch > '9') return false;
    return !appid.empty() && !name.empty() && !installdir.empty();
}

bool isSteamTool(std::string_view appid, std::string_view name) {
    if (appid == "228980" || appid == "250820" || appid == "1070560" || appid == "1391110" || appid == "1628350")
        return true;  // Steamworks redistributables, SteamVR, Linux runtimes
    return icontains(name, "Redistributable") || icontains(name, "Proton ") || ieq(name, "Proton") ||
           icontains(name, "Steam Linux Runtime") || icontains(name, "Steamworks");
}

bool parseEpicManifest(std::string_view json, InstalledApp& out) {
    auto doc = JsonDoc::parse(std::string(json));
    if (!doc || !doc.root().isObject()) return false;
    auto r = doc.root();
    if (r.boolean("bIsIncompleteInstall", false)) return false;
    const std::string name = trim(r.str("DisplayName"));
    const std::string dir = trim(r.str("InstallLocation"));
    const std::string ns = r.str("CatalogNamespace");
    const std::string item = r.str("CatalogItemId");
    const std::string appName = r.str("AppName");
    const std::string exe = r.str("LaunchExecutable");
    if (name.empty() || dir.empty() || ns.empty() || item.empty() || appName.empty()) return false;
    bool isApp = false;
    r["AppCategories"].forEachArray([&](JsonVal c) { isApp = isApp || c.str() == "games" || c.str() == "applications"; });
    if (r["AppCategories"].isArray() && !isApp) return false;  // add-ons and DLC
    out = InstalledApp{};
    out.source = "Epic";
    out.name = name;
    out.cmd = "com.epicgames.launcher://apps/" + ns + "%3A" + item + "%3A" + appName + "?action=launch&silent=true";
    out.installDir = dir;
    if (!exe.empty()) {
        std::string full = dir;
        if (full.back() != '\\' && full.back() != '/') full += '\\';
        full += exe;
        for (auto& ch : full) if (ch == '/') ch = '\\';
        out.image = full;
    }
    return true;
}

bool isUsefulShortcutName(std::string_view name) {
    static constexpr std::string_view skip[] = {
        "uninstall", "readme", "read me", "help", "manual", "documentation", "website", "web site",
        "support", "license", "release notes", "changelog", "what's new", "faq", "report a bug",
        "safe mode", "debug", "repair", "setup", "configure", "settings", "tailremote"};
    if (name.empty()) return false;
    for (auto s : skip) if (icontains(name, s)) return false;
    return true;
}

const char* exampleAppsJson() {
    return R"({
  "_help": "Easier: tray icon > Games & settings. Apps shown in the viewer after Desktop. cmd: a program, shortcut or URL. image: optional .png/.jpg/.ico/.exe for the icon. installDir: the game folder (the stream ends when nothing from it runs). waitFor: the game's process name. detached: true keeps the stream open when the app closes.",
  "apps": [
    {
      "name": "Steam Big Picture",
      "cmd": "steam://open/bigpicture",
      "detached": true
    },
    {
      "name": "Notepad",
      "cmd": "C:\\Windows\\System32\\notepad.exe"
    }
  ]
}
)";
}

} // namespace tv::apps

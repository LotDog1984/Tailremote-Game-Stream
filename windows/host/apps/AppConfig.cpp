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

const char* exampleAppsJson() {
    return R"({
  "_help": "Apps shown in the TailRemote viewer after Desktop. cmd: a program, shortcut or URL. image: optional .png/.jpg/.ico/.exe for the icon. waitFor: the game's process name when cmd is a launcher or a steam:// link. detached: true keeps the stream open when the app closes. Save, then reopen the app list in the viewer.",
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

#pragma once
// Game/app launcher configuration (Apollo-style app list).
//
// The list lives in %APPDATA%\TailRemote\apps.json of the signed-in Windows
// user, so it is edited with that user's rights and every app runs as that
// user. "Desktop" is not stored: it is always the first entry the viewer shows.
#include <string>
#include <string_view>
#include <vector>

namespace tv::apps {

inline constexpr const char* kDesktopId = "desktop";
inline constexpr size_t kMaxApps = 64;

struct AppEntry {
    std::string id;          // stable, URL-safe: [a-z0-9-], unique, never "desktop"
    std::string name;        // shown under the icon
    std::string cmd;         // command line, a path to an .exe/.lnk/.bat, or a URL such as steam://rungameid/570
    std::string workingDir;  // optional
    std::string image;       // optional .png/.jpg/.ico/.exe; empty = the command's own icon
    std::string waitFor;     // optional process name (e.g. "eldenring.exe") that marks the app as running
    bool detached = false;   // true = never end the stream on exit (launchers, stores)
};

struct ParseResult {
    std::vector<AppEntry> apps;
    std::vector<std::string> warnings;  // one line per skipped entry
};

// Parses apps.json: {"apps":[{name, cmd, workingDir?, image?, waitFor?, detached?, id?}, ...]}.
// A top-level array is accepted too. Invalid entries are skipped with a warning.
ParseResult parseApps(std::string_view json);

// "Elden Ring: Nightreign" -> "elden-ring-nightreign"; empty if nothing usable is left.
std::string slugify(std::string_view name);

// True for "steam://...", "com.epicgames.launcher://..." and other URL commands.
bool isUrlCommand(std::string_view cmd);

// The program part of a command line: "\"C:\\a b\\x.exe\" -w" -> "C:\\a b\\x.exe", "x.exe -w" -> "x.exe".
std::string commandProgram(std::string_view cmd);

// Case-insensitive file-name match: "C:\\Games\\Game.EXE" matches "game.exe".
bool processNameMatches(std::string_view exePathOrName, std::string_view wanted);

// Template written when the user opens apps.json for the first time.
const char* exampleAppsJson();

} // namespace tv::apps

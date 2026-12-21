#include "../host/apps/AppConfig.h"
#include "../host/json/Json.h"
#include <cstdio>
#include <cstdlib>
#include <string>

using namespace tv::apps;

static int g_checks = 0;
#define CHECK(cond)                                                              \
    do {                                                                         \
        ++g_checks;                                                              \
        if (!(cond)) {                                                           \
            std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
            std::exit(1);                                                        \
        }                                                                        \
    } while (0)

static void testParse() {
    auto r = parseApps(R"({"apps":[
      {"name":"Elden Ring: Nightreign","cmd":"steam://rungameid/2622380","waitFor":"nightreign.exe"},
      {"name":"Notepad","cmd":"C:\\Windows\\notepad.exe","workingDir":"C:\\Temp","image":"C:\\i.png"},
      {"name":"Notepad","cmd":"notepad.exe"},
      {"name":"Desktop","id":"desktop","cmd":"explorer.exe","detached":true},
      {"name":"","cmd":"x.exe"},
      {"name":"No command"},
      {"name":"Bad wait","cmd":"x.exe","waitFor":"C:\\x.exe"},
      7
    ]})");
    CHECK(r.apps.size() == 5);
    CHECK(r.apps[0].id == "elden-ring-nightreign");
    CHECK(r.apps[0].waitFor == "nightreign.exe");
    CHECK(r.apps[1].id == "notepad" && r.apps[1].workingDir == "C:\\Temp" && r.apps[1].image == "C:\\i.png");
    CHECK(r.apps[2].id == "notepad-2");
    CHECK(r.apps[3].id == "desktop-app" && r.apps[3].detached);
    CHECK(r.apps[4].waitFor.empty());
    CHECK(r.warnings.size() == 4);
}

static void testTopLevelArrayAndErrors() {
    auto r = parseApps(R"([{"name":"A","cmd":"a.exe"}])");
    CHECK(r.apps.size() == 1 && r.apps[0].id == "a");
    CHECK(parseApps("{nope").apps.empty());
    CHECK(parseApps("{nope").warnings.size() == 1);
    CHECK(parseApps(R"({"x":1})").warnings.size() == 1);
    auto ex = parseApps(exampleAppsJson());
    CHECK(ex.apps.size() == 2 && ex.warnings.empty());
    CHECK(ex.apps[0].detached);
}

static void testHelpers() {
    CHECK(slugify("Half-Life 2!") == "half-life-2");
    CHECK(slugify("  ***  ").empty());
    CHECK(isUrlCommand("steam://rungameid/570"));
    CHECK(isUrlCommand("com.epicgames.launcher://apps/x?action=launch"));
    CHECK(!isUrlCommand("C:\\Games\\x.exe"));
    CHECK(!isUrlCommand("x://"));
    CHECK(commandProgram("\"C:\\Program Files\\G\\g.exe\" -windowed") == "C:\\Program Files\\G\\g.exe");
    CHECK(commandProgram("  notepad.exe file.txt") == "notepad.exe");
    CHECK(processNameMatches("C:\\Games\\Game.EXE", "game.exe"));
    CHECK(processNameMatches("game.exe", "GAME.exe"));
    CHECK(!processNameMatches("mygame.exe", "game.exe"));
}

static void testInstalledParsers() {
    const char* vdf = R"("libraryfolders"
{
	"0"
	{
		"path"		"C:\\Program Files (x86)\\Steam"
		"apps" { "570" "123" }
	}
	"1"
	{
		"path"		"D:\\SteamLibrary"
	}
})";
    auto libs = parseSteamLibraryFolders(vdf);
    CHECK(libs.size() == 2 && libs[0] == "C:\\Program Files (x86)\\Steam" && libs[1] == "D:\\SteamLibrary");
    const char* acf = R"("AppState"
{
	"appid"		"1245620"
	"name"		"ELDEN RING"
	"installdir"		"ELDEN RING"
	"InstalledDepots" { "1245621" { "manifest" "1" } }
})";
    std::string id, name, dir;
    CHECK(parseSteamAppManifest(acf, id, name, dir) && id == "1245620" && name == "ELDEN RING" && dir == "ELDEN RING");
    CHECK(!parseSteamAppManifest(R"("AppState" { "name" "x" })", id, name, dir));
    CHECK(isSteamTool("228980", "Steamworks Common Redistributables"));
    CHECK(isSteamTool("1", "Proton 9.0"));
    CHECK(!isSteamTool("1245620", "ELDEN RING"));
    InstalledApp epic;
    CHECK(parseEpicManifest(R"({"DisplayName":"Fortnite","InstallLocation":"C:/Epic/Fortnite","LaunchExecutable":"FortniteGame/Binaries/Win64/FortniteLauncher.exe","CatalogNamespace":"fn","CatalogItemId":"4fe7","AppName":"Fortnite","AppCategories":["public","games","applications"]})", epic));
    CHECK(epic.cmd == "com.epicgames.launcher://apps/fn%3A4fe7%3AFortnite?action=launch&silent=true");
    CHECK(epic.image == "C:\\Epic\\Fortnite\\FortniteGame\\Binaries\\Win64\\FortniteLauncher.exe");
    CHECK(epic.installDir == "C:/Epic/Fortnite" && epic.source == "Epic");
    CHECK(!parseEpicManifest(R"({"DisplayName":"DLC","InstallLocation":"C:/x","CatalogNamespace":"a","CatalogItemId":"b","AppName":"c","AppCategories":["addons"]})", epic));
    CHECK(!parseEpicManifest(R"({"DisplayName":"X","InstallLocation":"C:/x","CatalogNamespace":"a","CatalogItemId":"b","AppName":"c","bIsIncompleteInstall":true})", epic));
    CHECK(isUsefulShortcutName("Cyberpunk 2077"));
    CHECK(!isUsefulShortcutName("Uninstall Cyberpunk 2077"));
    CHECK(!isUsefulShortcutName("Game Website"));
}

static void testRoundTrip() {
    auto r = parseApps(R"({"apps":[{"name":"A b","cmd":"steam://rungameid/1","installDir":"D:\\G\\A"},{"name":"N","cmd":"notepad.exe","detached":true}]})");
    auto again = parseApps(appsToJson(r.apps));
    CHECK(again.warnings.empty() && again.apps.size() == 2);
    CHECK(again.apps[0].id == "a-b" && again.apps[0].installDir == "D:\\G\\A" && again.apps[1].detached);
}

int main() {
    testParse();
    testInstalledParsers();
    testRoundTrip();
    testTopLevelArrayAndErrors();
    testHelpers();
    std::printf("test_app_config: PASS (%d checks)\n", g_checks);
    return 0;
}

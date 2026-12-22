// Tailremote Game Stream: controller reader for macOS.
//
// Chromium inside the Mac app does not see some Bluetooth controllers (Switch
// Pro, GameSir in Switch mode...), so the app reads them with Apple's
// GameController framework here and passes their state to the viewer.
//
// Prints one JSON line about every 4 ms while something changes (and once a
// second otherwise): an array of pads in the W3C "standard" layout:
//   [{"index":0,"id":"Pro Controller","buttons":[17 values],"axes":[lx,ly,rx,ry]}]
// Buttons are matched by position (bottom face button = A), down = +Y.
import AppKit
import Foundation
import GameController

setvbuf(stdout, nil, _IOLBF, 0)
if #available(macOS 11.3, *) {
    // The reader is a background helper, never the frontmost app.
    GCController.shouldMonitorBackgroundEvents = true
}

var slots: [ObjectIdentifier: Int] = [:]

func slot(for controller: GCController) -> Int? {
    let key = ObjectIdentifier(controller)
    if let s = slots[key] { return s }
    let used = Set(slots.values)
    guard let free = (0..<4).first(where: { !used.contains($0) }) else { return nil }
    slots[key] = free
    return free
}

func value(_ b: GCControllerButtonInput?) -> Double {
    guard let b = b else { return 0 }
    return Double(b.value)
}

func round3(_ v: Double) -> Double { (v * 1000).rounded() / 1000 }

func snapshot() -> String {
    var pads: [[String: Any]] = []
    let live = GCController.controllers()
    let liveKeys = Set(live.map { ObjectIdentifier($0) })
    slots = slots.filter { liveKeys.contains($0.key) }
    for c in live {
        guard let g = c.extendedGamepad, let index = slot(for: c) else { continue }
        var buttons = [Double](repeating: 0, count: 17)
        buttons[0] = value(g.buttonA)
        buttons[1] = value(g.buttonB)
        buttons[2] = value(g.buttonX)
        buttons[3] = value(g.buttonY)
        buttons[4] = value(g.leftShoulder)
        buttons[5] = value(g.rightShoulder)
        buttons[6] = value(g.leftTrigger)
        buttons[7] = value(g.rightTrigger)
        buttons[8] = value(g.buttonOptions)
        buttons[9] = value(g.buttonMenu)
        buttons[10] = value(g.leftThumbstickButton)
        buttons[11] = value(g.rightThumbstickButton)
        buttons[12] = value(g.dpad.up)
        buttons[13] = value(g.dpad.down)
        buttons[14] = value(g.dpad.left)
        buttons[15] = value(g.dpad.right)
        if #available(macOS 11.0, *) { buttons[16] = value(g.buttonHome) }
        let axes = [
            Double(g.leftThumbstick.xAxis.value),
            -Double(g.leftThumbstick.yAxis.value),
            Double(g.rightThumbstick.xAxis.value),
            -Double(g.rightThumbstick.yAxis.value),
        ]
        pads.append([
            "index": index,
            "id": c.vendorName ?? "Controller",
            "buttons": buttons.map(round3),
            "axes": axes.map(round3),
        ])
    }
    pads.sort { ($0["index"] as? Int ?? 0) < ($1["index"] as? Int ?? 0) }
    guard let data = try? JSONSerialization.data(withJSONObject: pads),
          let text = String(data: data, encoding: .utf8) else { return "[]" }
    return text
}

var last = ""
var lastSent = Date.distantPast
let timer = Timer(timeInterval: 0.004, repeats: true) { _ in
    let now = snapshot()
    if now != last || Date().timeIntervalSince(lastSent) > 1 {
        print(now)
        last = now
        lastSent = Date()
    }
}
RunLoop.main.add(timer, forMode: .common)

// Quit with the app: stdin closes when the parent goes away.
FileHandle.standardInput.readabilityHandler = { handle in
    if handle.availableData.isEmpty { exit(0) }
}
// Run as a windowless app: GameController delivers input through the app's event loop.
let application = NSApplication.shared
application.setActivationPolicy(.prohibited)
application.run()

// Tailremote Game Stream: controller reader for macOS.
//
// Chromium inside the Mac app does not see some Bluetooth controllers (Switch
// Pro, GameSir in Switch mode...), so the app reads them with Apple's
// GameController framework here and passes their state to the viewer.
//
// Prints one JSON line as soon as something changes (and once a second
// otherwise): an array of pads in the W3C "standard" layout:
//   [{"index":0,"id":"Pro Controller","rumble":true,"buttons":[17 values],"axes":[lx,ly,rx,ry]}]
// Reads "rumble <index> <strong 0-1> <weak 0-1>" lines to vibrate a pad.
// Buttons are matched by position (bottom face button = A), down = +Y.
import AppKit
import CoreHaptics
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

// Vibration through Core Haptics: the strong motor sits in the left handle, the
// weak one in the right. Pads with a single motor play the stronger of the two.
@available(macOS 11.0, *)
final class Rumbler {
    private struct Motor {
        let locality: GCHapticsLocality
        let sharpness: Float
        var engine: CHHapticEngine?
        var player: CHHapticPatternPlayer?
        var level: Float = 0
    }
    private let haptics: GCDeviceHaptics
    private var motors: [Motor]

    init(_ haptics: GCDeviceHaptics) {
        self.haptics = haptics
        let places = haptics.supportedLocalities
        if places.contains(.leftHandle) && places.contains(.rightHandle) {
            motors = [Motor(locality: .leftHandle, sharpness: 0.2), Motor(locality: .rightHandle, sharpness: 0.8)]
        } else {
            motors = [Motor(locality: .default, sharpness: 0.4)]
        }
    }

    func play(strong: Float, weak: Float) {
        let levels = motors.count == 2 ? [strong, weak] : [max(strong, weak)]
        for i in motors.indices where motors[i].level != levels[i] { set(i, levels[i]) }
    }

    private func set(_ i: Int, _ level: Float) {
        try? motors[i].player?.stop(atTime: CHHapticTimeImmediate)
        motors[i].player = nil
        motors[i].level = level
        guard level > 0 else { return }
        do {
            if motors[i].engine == nil {
                let engine = haptics.createEngine(withLocality: motors[i].locality)
                // macOS may stop an engine at any time; the next command makes a new one.
                engine?.stoppedHandler = { [weak self] _ in DispatchQueue.main.async { self?.forget(i) } }
                engine?.resetHandler = { [weak self] in DispatchQueue.main.async { self?.forget(i) } }
                try engine?.start()
                motors[i].engine = engine
            }
            let event = CHHapticEvent(
                eventType: .hapticContinuous,
                parameters: [
                    CHHapticEventParameter(parameterID: .hapticIntensity, value: level),
                    CHHapticEventParameter(parameterID: .hapticSharpness, value: motors[i].sharpness),
                ],
                relativeTime: 0,
                duration: 30)
            let player = try motors[i].engine?.makePlayer(with: CHHapticPattern(events: [event], parameters: []))
            try player?.start(atTime: CHHapticTimeImmediate)
            motors[i].player = player
        } catch {
            forget(i)
        }
    }

    private func forget(_ i: Int) {
        motors[i].engine = nil
        motors[i].player = nil
        motors[i].level = 0
    }
}

var rumblers: [ObjectIdentifier: Any] = [:]

func hasRumble(_ c: GCController) -> Bool {
    if #available(macOS 11.0, *) { return c.haptics != nil }
    return false
}

func rumble(index: Int, strong: Float, weak: Float) {
    guard #available(macOS 11.0, *) else { return }
    for c in GCController.controllers() {
        let key = ObjectIdentifier(c)
        guard slots[key] == index, let haptics = c.haptics else { continue }
        let rumbler = rumblers[key] as? Rumbler ?? Rumbler(haptics)
        rumblers[key] = rumbler
        rumbler.play(strong: min(1, max(0, strong)), weak: min(1, max(0, weak)))
    }
}

func snapshot() -> String {
    var pads: [[String: Any]] = []
    let live = GCController.controllers()
    let liveKeys = Set(live.map { ObjectIdentifier($0) })
    slots = slots.filter { liveKeys.contains($0.key) }
    rumblers = rumblers.filter { liveKeys.contains($0.key) }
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
            "rumble": hasRumble(c),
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
func emit() {
    let now = snapshot()
    if now != last || Date().timeIntervalSince(lastSent) > 1 {
        print(now)
        last = now
        lastSent = Date()
    }
}

// Each movement goes out as macOS reports it. The timer covers connecting,
// disconnecting and the once-a-second repeat.
func watch(_ controller: GCController) {
    controller.extendedGamepad?.valueChangedHandler = { _, _ in emit() }
}
NotificationCenter.default.addObserver(forName: .GCControllerDidConnect, object: nil, queue: .main) { note in
    if let controller = note.object as? GCController { watch(controller) }
    emit()
}
GCController.controllers().forEach(watch)
let timer = Timer(timeInterval: 0.004, repeats: true) { _ in emit() }
RunLoop.main.add(timer, forMode: .common)

// Without this macOS puts a windowless app to sleep between events ("App Nap")
// and delivers controller input late and in clumps.
let awake = ProcessInfo.processInfo.beginActivity(
    options: [.userInitiatedAllowingIdleSystemSleep, .latencyCritical],
    reason: "Forwarding game controllers")

// Quit with the app: stdin closes when the parent goes away.
var pendingInput = ""
FileHandle.standardInput.readabilityHandler = { handle in
    let data = handle.availableData
    if data.isEmpty { exit(0) }
    let text = String(decoding: data, as: UTF8.self)
    DispatchQueue.main.async {
        pendingInput += text
        while let end = pendingInput.firstIndex(of: "\n") {
            let words = pendingInput[..<end].split(separator: " ")
            pendingInput.removeSubrange(...end)
            if words.count == 4, words[0] == "rumble",
               let index = Int(words[1]), let strong = Float(words[2]), let weak = Float(words[3]) {
                rumble(index: index, strong: strong, weak: weak)
            }
        }
    }
}
// Run as a windowless app: GameController delivers input through the app's event loop.
let application = NSApplication.shared
application.setActivationPolicy(.prohibited)
application.run()

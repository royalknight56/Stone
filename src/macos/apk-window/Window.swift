import AppKit

private func fail(_ message: String) -> Never {
    FileHandle.standardError.write(Data("Stone APK window: \(message)\n".utf8))
    exit(EXIT_FAILURE)
}

private final class AndroidSurface: NSView, NSTextInputClient {
    private var marked = NSAttributedString()
    private var markedSelection = NSRange(location: 0, length: 0)
    private var inputAnchor = NSPoint(x: 16, y: 20)
    private var pendingCopy: (request: Int32, changeCount: Int)?
    var imagePixels: NSSize = .zero
    var image: NSImage? {
        didSet { needsDisplay = true }
    }

    override var isFlipped: Bool { true }
    override var acceptsFirstResponder: Bool { true }
    override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }

    override func draw(_ dirtyRect: NSRect) {
        image?.draw(in: bounds, from: .zero, operation: .copy, fraction: 1, respectFlipped: true, hints: nil)
    }

    override func mouseDown(with event: NSEvent) {
        if hasMarkedText() { inputContext?.discardMarkedText(); unmarkText() }
        inputAnchor = convert(event.locationInWindow, from: nil)
        inputContext?.invalidateCharacterCoordinates()
        send(0, event)
    }
    override func mouseUp(with event: NSEvent) { send(1, event) }
    override func mouseDragged(with event: NSEvent) { send(2, event) }

    override func keyDown(with event: NSEvent) { interpretKeyEvents([event]) }

    override func resignFirstResponder() -> Bool {
        if hasMarkedText() { inputContext?.discardMarkedText(); unmarkText() }
        pendingCopy = nil
        return super.resignFirstResponder()
    }

    func insertText(_ string: Any, replacementRange: NSRange) {
        unmarkText()
        if let text = string as? NSAttributedString { sendText(text.string) }
        else if let text = string as? String { sendText(text) }
    }

    func setMarkedText(_ string: Any, selectedRange: NSRange, replacementRange: NSRange) {
        let replacement = string as? NSAttributedString ?? NSAttributedString(string: string as? String ?? "")
        if replacementRange.location != NSNotFound, NSMaxRange(replacementRange) <= marked.length {
            let updated = NSMutableAttributedString(attributedString: marked)
            updated.replaceCharacters(in: replacementRange, with: replacement)
            marked = updated
            markedSelection = NSRange(location: replacementRange.location + selectedRange.location,
                                      length: selectedRange.length)
        } else {
            marked = replacement
            markedSelection = selectedRange
        }
    }

    func hasMarkedText() -> Bool { marked.length > 0 }
    func markedRange() -> NSRange { NSRange(location: hasMarkedText() ? 0 : NSNotFound, length: marked.length) }
    func selectedRange() -> NSRange { markedSelection }
    func validAttributesForMarkedText() -> [NSAttributedString.Key] { [] }

    func unmarkText() {
        marked = NSAttributedString()
        markedSelection = NSRange(location: 0, length: 0)
    }

    func attributedSubstring(forProposedRange range: NSRange, actualRange: NSRangePointer?) -> NSAttributedString? {
        guard range.location != NSNotFound, NSMaxRange(range) <= marked.length, range.length > 0 else { return nil }
        actualRange?.pointee = range
        return marked.attributedSubstring(from: range)
    }

    func firstRect(forCharacterRange range: NSRange, actualRange: NSRangePointer?) -> NSRect {
        actualRange?.pointee = NSRange(location: 0, length: 0)
        let anchor = NSRect(origin: inputAnchor, size: NSSize(width: 1, height: 20))
        return window?.convertToScreen(convert(anchor, to: nil)) ?? .zero
    }

    func characterIndex(for point: NSPoint) -> Int { NSNotFound }

    override func doCommand(by selector: Selector) {
        switch NSStringFromSelector(selector) {
        case "deleteBackward:": if !hasMarkedText() { writeInput(-2, 0) }
        case "deleteForward:": if !hasMarkedText() { writeInput(-2, 1) }
        case "insertNewline:": if !hasMarkedText() { writeInput(-4, 0) }
        case "cancelOperation:": unmarkText()
        default: break
        }
    }

    @objc func pasteIntoAndroid(_ sender: Any?) {
        if let text = NSPasteboard.general.string(forType: .string) { insertText(text, replacementRange: markedRange()) }
    }

    @objc func copyFromAndroid(_ sender: Any?) {
        guard window?.isKeyWindow == true, !hasMarkedText() else { return }
        let request = Int32.random(in: 1...Int32.max)
        pendingCopy = (request, NSPasteboard.general.changeCount)
        writeInput(-5, request)
        DispatchQueue.main.asyncAfter(deadline: .now() + 2) {
            if self.pendingCopy?.request == request { self.pendingCopy = nil }
        }
    }

    func finishCopy(_ request: Int32, text: String?) {
        guard let pending = pendingCopy, pending.request == request else { return }
        pendingCopy = nil
        let pasteboard = NSPasteboard.general
        guard window?.isKeyWindow == true, pasteboard.changeCount == pending.changeCount, let text, !text.isEmpty else { return }
        pasteboard.clearContents()
        pasteboard.setString(text, forType: .string)
    }

    func sendThermalStatus(_ status: ProcessInfo.ThermalState) {
        guard (0...3).contains(status.rawValue) else { return }
        writeInput(-6, Int32(status.rawValue))
    }

    @objc func selectAllInAndroid(_ sender: Any?) {
        if hasMarkedText() { inputContext?.discardMarkedText(); unmarkText() }
        writeInput(-3, 0)
    }

    private func sendText(_ text: String) {
        let bytes = Data(text.utf8)
        guard !bytes.isEmpty else { return }
        guard bytes.count <= 65536 else { NSSound.beep(); return }
        writeInput(-1, Int32(bytes.count), payload: bytes)
    }

    private func send(_ action: Int32, _ event: NSEvent) {
        guard bounds.width > 0, bounds.height > 0 else { return }
        let point = convert(event.locationInWindow, from: nil)
        let x = point.x * imagePixels.width / bounds.width
        let y = point.y * imagePixels.height / bounds.height
        writeInput(action, Int32(x.rounded(.down)), Int32(y.rounded(.down)))
    }

    // Three big-endian words. Text puts its UTF-8 length in the second word
    // and appends those bytes. Other events have no following payload.
    private func writeInput(_ action: Int32, _ first: Int32, _ second: Int32 = 0, payload: Data = Data()) {
        let words = [action.bigEndian, first.bigEndian, second.bigEndian]
        var packet = words.withUnsafeBytes { Data($0) }
        packet.append(payload)
        do {
            try FileHandle.standardOutput.write(contentsOf: packet)
        } catch {
            fail("could not send window input: \(error.localizedDescription)")
        }
    }
}

private final class WindowApp: NSObject, NSApplicationDelegate {
    private let window = NSWindow(
        contentRect: .zero,
        styleMask: [.titled, .closable, .miniaturizable],
        backing: .buffered,
        defer: false)
    private let surface = AndroidSurface()
    private var thermalObserver: NSObjectProtocol?

    func applicationDidFinishLaunching(_ notification: Notification) {
        window.title = CommandLine.arguments.dropFirst().first ?? "Stone APK"
        window.isReleasedWhenClosed = false
        window.contentView = surface

        let quit = NSMenuItem(title: "Quit", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        let menu = NSMenu()
        let appItem = NSMenuItem()
        appItem.submenu = NSMenu()
        appItem.submenu?.addItem(quit)
        menu.addItem(appItem)
        let editItem = NSMenuItem()
        let editMenu = NSMenu(title: "Edit")
        editMenu.addItem(withTitle: "Copy", action: #selector(AndroidSurface.copyFromAndroid(_:)), keyEquivalent: "c")
        editMenu.addItem(withTitle: "Paste", action: #selector(AndroidSurface.pasteIntoAndroid(_:)), keyEquivalent: "v")
        editMenu.addItem(withTitle: "Select All", action: #selector(AndroidSurface.selectAllInAndroid(_:)), keyEquivalent: "a")
        editItem.submenu = editMenu
        menu.addItem(editItem)
        NSApp.mainMenu = menu

        let process = ProcessInfo.processInfo
        // ProcessInfo enables thermal notifications after the first read.
        _ = process.thermalState
        thermalObserver = NotificationCenter.default.addObserver(
            forName: ProcessInfo.thermalStateDidChangeNotification, object: process, queue: .main
        ) { [weak self] _ in self?.surface.sendThermalStatus(process.thermalState) }
        surface.sendThermalStatus(process.thermalState)

        DispatchQueue.global(qos: .userInitiated).async {
            self.receiveFrames()
        }
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { true }

    func applicationWillTerminate(_ notification: Notification) {
        if let thermalObserver { NotificationCenter.default.removeObserver(thermalObserver) }
    }

    private func receiveFrames() {
        do {
            while true {
                let header = try readExactly(4)
                let length = header.withUnsafeBytes { Int(Int32(bigEndian: $0.loadUnaligned(as: Int32.self))) }
                if length == -1 {
                    let reply = try readExactly(8)
                    let (request, byteCount) = reply.withUnsafeBytes {
                        (Int32(bigEndian: $0.loadUnaligned(as: Int32.self)),
                         Int(Int32(bigEndian: $0.loadUnaligned(fromByteOffset: 4, as: Int32.self))))
                    }
                    guard request > 0, (0...65536).contains(byteCount) else { fail("invalid clipboard reply") }
                    let text = String(data: try readExactly(byteCount), encoding: .utf8)
                    DispatchQueue.main.async { self.surface.finishCopy(request, text: text) }
                    continue
                }
                guard (1...2_000_000).contains(length) else { fail("invalid frame length \(length)") }
                let frame = try readExactly(length)
                DispatchQueue.main.async {
                    guard let image = NSImage(data: frame), let pixels = image.representations.first else {
                        fail("could not decode Android frame")
                    }
                    let size = NSSize(width: pixels.pixelsWide, height: pixels.pixelsHigh)
                    if size != self.surface.imagePixels {
                        self.surface.imagePixels = size
                        self.fitWindow(to: size)
                    }
                    self.surface.image = image
                    if !self.window.isVisible {
                        self.window.makeFirstResponder(self.surface)
                        self.window.makeKeyAndOrderFront(nil)
                        NSApp.activate()
                    }
                }
            }
        } catch {
            fail(error.localizedDescription)
        }
    }

    private func fitWindow(to size: NSSize) {
        let visible = window.screen?.visibleFrame ?? NSScreen.main?.visibleFrame
        let available = visible.map { window.contentRect(forFrameRect: $0).size } ?? size
        let scale = min(1, available.width / size.width, available.height / size.height)
        window.setContentSize(NSSize(width: size.width * scale, height: size.height * scale))
        window.center()
    }

    private func readExactly(_ length: Int) throws -> Data {
        var buffer = Data()
        while buffer.count < length {
            let chunk = try FileHandle.standardInput.read(upToCount: length - buffer.count) ?? Data()
            guard !chunk.isEmpty else { fail("Android process closed the frame stream") }
            buffer.append(chunk)
        }
        return buffer
    }
}

signal(SIGPIPE, SIG_IGN)
private let app = NSApplication.shared
private let delegate = WindowApp()
app.setActivationPolicy(.regular)
app.delegate = delegate
app.run()

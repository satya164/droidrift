import AppKit
import CoreImage.CIFilterBuiltins
import CryptoKit
import Network
import Observation
import Security
import SystemConfiguration

struct ProtocolError: Error {}

enum ClipboardError: LocalizedError {
    case empty
    case tooLarge

    var errorDescription: String? {
        switch self {
        case .empty:
            String(localized: "The clipboard is empty.")

        case .tooLarge:
            String(localized: "The clipboard is larger than 20 MB.")
        }
    }
}

@Observable @MainActor
final class SyncServer {
    private static let macToPhone: UInt8 = 0
    private static let phoneToMac: UInt8 = 1

    private static let clipLimit = 20 * 1024 * 1024
    private static let nonceSize = 12
    private static let tagSize = 16
    private static let timestampSize = 8
    private static let typeSize = 1
    private static let headerSize = timestampSize + typeSize
    private static let lengthSize = 4
    private static let nameMessage: UInt8 = 0
    private static let clipMessage: UInt8 = 1
    private static let frameLimit = clipLimit + timestampSize + headerSize + 3 * lengthSize + nonceSize + tagSize

    private static let untrustedFrameLimit = 1024
    private static let untrustedConnectionLimit = 8
    private static let clockWindow = 30_000.0
    private static let minimumFrameSize = nonceSize + tagSize + headerSize
    private static let encryptionKeySize = 16
    private static let keyLength = 20
    private static let keyAlphabet = Array("ABCDEFGHIJKLMNOPQRSTUVWXYZ234567")
    private static let pollInterval = 0.5
    private static let pollTolerance = 0.1
    private static let keepaliveIdle = 20 * 60
    private static let handshakeTimeout = 10

    static let port: NWEndpoint.Port = 47100

    struct NetworkAddress: Equatable {
        let name: String
        let address: String
    }

    private struct Device {
        let connection: NWConnection
        var name: String?
    }

    private var listener: NWListener?
    private let pathMonitor = NWPathMonitor()
    private var devices: [Device] = []
    private var trustedConnections: [NWConnection] {
        devices.filter { $0.name != nil }.map(\.connection)
    }

    private var changeCount = NSPasteboard.general.changeCount

    private var lastChange: UInt64 = 0

    private(set) var networks: [NetworkAddress] = []
    var selectedAddress = UserDefaults.standard.string(forKey: "address") {
        didSet {
            guard selectedAddress != oldValue else {
                return
            }

            UserDefaults.standard.set(selectedAddress, forKey: "address")

            stopListening()
            listen()
        }
    }

    private(set) var address: String?
    var deviceNames: [String] { devices.compactMap(\.name) }

    private var key: String?

    private var encryptionKey: SymmetricKey? {
        guard let key else {
            return nil
        }

        // We derive a 128-bit AES key from the shorter
        // pairing key, which is easier to type.
        return SymmetricKey(data: Data(SHA256.hash(data: Data(key.utf8))).prefix(Self.encryptionKeySize))
    }

    private static var newKey: String {
        String((0..<keyLength).map { _ in keyAlphabet[Int.random(in: 0..<keyAlphabet.count)] })
    }

    var groupedKey: String {
        (key ?? "").enumerated().map { index, character in
            (index > 0 && index % 4 == 0 ? "-" : "") + String(character)
        }.joined()
    }

    private static let keyQuery: [String: Any] = [
        kSecClass as String: kSecClassGenericPassword,
        kSecAttrService as String: "org.satya164.droidrift",
        kSecAttrAccount as String: "key"
    ]

    var keychainAccessDenied: Bool { key == nil }

    private func storeKey(_ replacement: String) throws {
        let attributes = [kSecValueData as String: Data(replacement.utf8)]
        var status = SecItemUpdate(Self.keyQuery as CFDictionary, attributes as CFDictionary)

        if status == errSecItemNotFound {
            let insertion = Self.keyQuery.merging(attributes) { _, value in value }

            status = SecItemAdd(insertion as CFDictionary, nil)
        }

        guard status == errSecSuccess else {
            throw NSError(domain: NSOSStatusErrorDomain, code: Int(status))
        }

        key = replacement
    }

    func resetPairing() throws {
        try storeKey(Self.newKey)

        disconnectAll()
    }

    var qrCode: CGImage? {
        guard let address, let key else {
            return nil
        }

        let filter = CIFilter.qrCodeGenerator()

        filter.message = Data("droidrift://\(address):\(Self.port.rawValue)?key=\(key)".utf8)

        guard let output = filter.outputImage else {
            return nil
        }

        return CIContext().createCGImage(output, from: output.extent)
    }

    init() {
        loadKey()

        // Reading the network list is slow, so we only do it when a network changes.
        pathMonitor.pathUpdateHandler = { _ in
            MainActor.assumeIsolated {
                self.updateNetworks()
            }
        }

        pathMonitor.start(queue: .main)

        let timer = Timer(timeInterval: Self.pollInterval, repeats: true) { _ in
            MainActor.assumeIsolated {
                self.poll()
            }
        }

        timer.tolerance = Self.pollTolerance

        RunLoop.main.add(timer, forMode: .common)

        // Phones may close connections while the Mac sleeps, and we don't see that until we write.
        // So we send our name on wake, and the phones reset the connections they have closed.
        NSWorkspace.shared.notificationCenter.addObserver(
            forName: NSWorkspace.didWakeNotification, object: nil, queue: .main
        ) { _ in
            MainActor.assumeIsolated {
                self.send(type: Self.nameMessage, payload: self.namePayload, to: self.devices.map(\.connection))
            }
        }
    }

    func loadKey() {
        var item: CFTypeRef?
        var lookup = Self.keyQuery

        lookup[kSecReturnData as String] = true

        let status = SecItemCopyMatching(lookup as CFDictionary, &item)

        if status == errSecSuccess, let data = item as? Data, data.count == Self.keyLength {
            key = String(decoding: data, as: UTF8.self)
        } else if status == errSecItemNotFound || status == errSecSuccess {
            try? storeKey(Self.newKey)
        }

        listen()
    }

    private func updateNetworks() {
        var interfaces: UnsafeMutablePointer<ifaddrs>?

        guard getifaddrs(&interfaces) == 0 else {
            return
        }

        defer {
            freeifaddrs(interfaces)
        }

        var displayNames: [String: String] = [:]

        for interface in SCNetworkInterfaceCopyAll() as? [SCNetworkInterface] ?? [] {
            if let name = SCNetworkInterfaceGetBSDName(interface),
               let displayName = SCNetworkInterfaceGetLocalizedDisplayName(interface) {
                displayNames[name as String] = displayName as String
            }
        }

        var values: [NetworkAddress] = []
        var current = interfaces

        while let entry = current {
            defer {
                current = entry.pointee.ifa_next
            }

            guard let socketAddress = entry.pointee.ifa_addr,
                  socketAddress.pointee.sa_family == UInt8(AF_INET),
                  entry.pointee.ifa_flags & UInt32(IFF_LOOPBACK) == 0 else {
                continue
            }

            let ipv4 = UnsafeRawPointer(socketAddress).load(as: sockaddr_in.self)
            let bits = UInt32(bigEndian: ipv4.sin_addr.s_addr)

            let value = String(cString: inet_ntoa(ipv4.sin_addr))
            let bsdName = String(cString: entry.pointee.ifa_name)

            // Tailscale uses the carrier-grade NAT range (100.64.0.0/10), so we label it
            // as Tailscale. Other networks in that range get the same label.
            let name = bits & 0xffc00000 == 0x64400000 ? "Tailscale" : displayNames[bsdName] ?? bsdName

            values.append(NetworkAddress(name: name, address: value))
        }

        networks = values

        listen()
    }

    private func listen() {
        guard !keychainAccessDenied, let value = selectedAddress,
              networks.contains(where: { $0.address == value }) else {
            // We call this on every poll, so we only stop when there is a listener.
            // Rewriting observed state would rebuild the open menu.
            if listener != nil {
                stopListening()
            }

            return
        }

        guard listener == nil else {
            return
        }

        let tcp = NWProtocolTCP.Options()

        tcp.enableKeepalive = true
        tcp.keepaliveIdle = Self.keepaliveIdle

        let parameters = NWParameters(tls: nil, tcp: tcp)

        parameters.allowLocalEndpointReuse = true
        parameters.requiredLocalEndpoint = .hostPort(host: NWEndpoint.Host(value), port: Self.port)

        guard let server = try? NWListener(using: parameters) else {
            return
        }

        listener = server

        server.stateUpdateHandler = { state in
            MainActor.assumeIsolated {
                guard self.listener === server else {
                    return
                }

                switch state {
                case .ready:
                    self.address = value

                case .waiting, .failed:
                    self.stopListening()

                default:
                    break
                }
            }
        }

        server.newConnectionHandler = { incoming in
            MainActor.assumeIsolated {
                guard self.listener === server else {
                    incoming.cancel()
                    return
                }

                guard self.devices.filter({ $0.name == nil }).count < Self.untrustedConnectionLimit else {
                    incoming.cancel()
                    return
                }

                self.devices.append(Device(connection: incoming))

                Task {
                    try? await Task.sleep(for: .seconds(Self.handshakeTimeout))

                    if self.devices.contains(where: { $0.connection === incoming && $0.name == nil }) {
                        incoming.cancel()
                    }
                }

                incoming.stateUpdateHandler = { state in
                    MainActor.assumeIsolated {
                        guard self.listener === server else {
                            incoming.cancel()
                            return
                        }

                        switch state {
                        case .ready:
                            self.send(type: Self.nameMessage, payload: self.namePayload, to: [incoming])
                            self.receive(incoming)

                        case .failed, .cancelled:
                            incoming.cancel()

                            self.devices.removeAll { $0.connection === incoming }

                        default:
                            break
                        }
                    }
                }

                incoming.start(queue: .main)
            }
        }

        server.start(queue: .main)
    }

    private func stopListening() {
        listener?.cancel()
        listener = nil
        address = nil

        disconnectAll()
    }

    private func disconnectAll() {
        for incoming in devices.map(\.connection) {
            incoming.cancel()
        }

        // We avoid rebuilding the open menu while we retry a failing listener on every poll.
        if !devices.isEmpty {
            devices.removeAll()
        }
    }

    private func read(_ incoming: NWConnection, count: Int) async throws -> Data {
        try await withCheckedThrowingContinuation { continuation in
            incoming.receive(minimumIncompleteLength: count, maximumLength: count) { data, _, _, error in
                if let error {
                    continuation.resume(throwing: error)
                } else if let data, data.count == count {
                    continuation.resume(returning: data)
                } else {
                    continuation.resume(throwing: ProtocolError())
                }
            }
        }
    }

    private func receive(_ incoming: NWConnection) {
        guard let connectionKey = encryptionKey else {
            return
        }

        Task {
            do {
                while let device = devices.first(where: { $0.connection === incoming }) {
                    let trusted = device.name != nil

                    let header = try await read(incoming, count: Self.lengthSize)
                    let length = header.reduce(0) { ($0 << 8) | Int($1) }

                    guard length >= Self.minimumFrameSize, length <= Self.frameLimit,
                          trusted || length <= Self.untrustedFrameLimit else {
                        throw ProtocolError()
                    }

                    let combined = try await read(incoming, count: length)
                    let plaintext = try AES.GCM.open(
                        AES.GCM.SealedBox(combined: combined),
                        using: connectionKey,
                        authenticating: Data([Self.phoneToMac])
                    )

                    guard plaintext.count >= Self.headerSize + Self.timestampSize else {
                        throw ProtocolError()
                    }

                    let timestamp = plaintext.prefix(Self.timestampSize).reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }

                    if abs(Double(timestamp) - Date().timeIntervalSince1970 * 1000) > Self.clockWindow {
                        continue
                    }

                    let type = plaintext[Self.timestampSize]

                    guard type == Self.nameMessage || type == Self.clipMessage else {
                        throw ProtocolError()
                    }

                    // We capture local copies before comparing changes or resyncing.
                    poll()

                    guard let index = devices.firstIndex(where: { $0.connection === incoming }) else {
                        return
                    }

                    let changedAt = plaintext.dropFirst(Self.headerSize).prefix(Self.timestampSize)
                        .reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }

                    if type == Self.nameMessage {
                        let name = String(
                            decoding: plaintext.dropFirst(Self.headerSize + Self.timestampSize), as: UTF8.self
                        )

                        if devices[index].name != name {
                            devices[index].name = name
                        }

                        send(type: Self.nameMessage, payload: namePayload, to: [incoming])

                        if !trusted {
                            // A phone that reconnects may leave its old connection open on our side.
                            // So we send our name to the others, and the phone resets the one it closed.
                            send(
                                type: Self.nameMessage,
                                payload: namePayload,
                                to: trustedConnections.filter { $0 !== incoming }
                            )

                            if lastChange > changedAt, let payload = try? clipboardPayload() {
                                send(type: Self.clipMessage, payload: payload, to: [incoming])
                            }
                        }

                        continue
                    }

                    guard trusted else {
                        throw ProtocolError()
                    }

                    guard changedAt > lastChange else {
                        continue
                    }

                    var offset = Self.headerSize + Self.timestampSize
                    var fields: [(data: Data, type: NSPasteboard.PasteboardType)] = []

                    for type in [NSPasteboard.PasteboardType.string, .html, .png] {
                        guard plaintext.count - offset >= Self.lengthSize else {
                            throw ProtocolError()
                        }

                        let size = plaintext[offset..<offset + Self.lengthSize].reduce(0) { ($0 << 8) | Int($1) }

                        offset += Self.lengthSize

                        guard size <= plaintext.count - offset else {
                            throw ProtocolError()
                        }

                        fields.append((plaintext.subdata(in: offset..<offset + size), type))
                        offset += size
                    }

                    if fields.contains(where: { !$0.data.isEmpty }) {
                        let pasteboard = NSPasteboard.general

                        pasteboard.clearContents()

                        for field in fields where !field.data.isEmpty {
                            pasteboard.setData(field.data, forType: field.type)
                        }

                        changeCount = pasteboard.changeCount
                        lastChange = changedAt

                        send(
                            type: Self.clipMessage,
                            payload: Data(plaintext.dropFirst(Self.headerSize)),
                            to: trustedConnections.filter { $0 !== incoming }
                        )
                    }
                }
            } catch {
                incoming.cancel()
            }
        }
    }

    private func poll() {
        // We also check on every poll, so we retry a listener that failed
        // (e.g. while another app uses the port).
        listen()

        let pasteboard = NSPasteboard.general

        guard pasteboard.changeCount != changeCount else {
            return
        }

        changeCount = pasteboard.changeCount

        lastChange = UInt64(Date().timeIntervalSince1970 * 1000)

        let recipients = trustedConnections

        if !recipients.isEmpty, let payload = try? clipboardPayload() {
            send(type: Self.clipMessage, payload: payload, to: recipients)
        }
    }

    private var namePayload: Data {
        let timestamp = lastChange.bigEndian
        var payload = withUnsafeBytes(of: timestamp) { Data($0) }

        let computerName = SCDynamicStoreCopyComputerName(nil, nil) as String? ?? ""

        payload.append(contentsOf: computerName.utf8)

        return payload
    }

    func sendClipboard() throws {
        let copiedAt = UInt64(Date().timeIntervalSince1970 * 1000)

        if let payload = try clipboardPayload(manualCopiedAt: copiedAt) {
            changeCount = NSPasteboard.general.changeCount
            lastChange = copiedAt

            send(type: Self.clipMessage, payload: payload, to: trustedConnections)
        }
    }

    private func clipboardPayload(manualCopiedAt: UInt64? = nil) throws -> Data? {
        let manual = manualCopiedAt != nil
        let pasteboard = NSPasteboard.general
        let types = pasteboard.types ?? []

        guard manual || (!types.contains(NSPasteboard.PasteboardType("org.nspasteboard.ConcealedType")) &&
              !types.contains(NSPasteboard.PasteboardType("org.nspasteboard.TransientType"))) else {
            return nil
        }

        let text = Data((pasteboard.string(forType: .string) ?? "").utf8)
        let html = Data((pasteboard.string(forType: .html) ?? "").utf8)
        var png = pasteboard.data(forType: .png) ?? Data()

        if png.isEmpty, let tiff = pasteboard.data(forType: .tiff),
           let converted = NSBitmapImageRep(data: tiff)?.representation(using: .png, properties: [:]) {
            png = converted
        }

        let fields = [text, html, png]

        guard fields.contains(where: { !$0.isEmpty }) else {
            throw ClipboardError.empty
        }

        guard fields.reduce(0, { $0 + $1.count }) <= Self.clipLimit else {
            throw ClipboardError.tooLarge
        }

        let timestamp = (manualCopiedAt ?? lastChange).bigEndian
        var payload = withUnsafeBytes(of: timestamp) { Data($0) }

        for field in fields {
            let length = UInt32(field.count).bigEndian

            withUnsafeBytes(of: length) { payload.append(contentsOf: $0) }
            payload.append(field)
        }

        return payload
    }

    private func send(type: UInt8, payload: Data, to recipients: [NWConnection]) {
        let timestamp = UInt64(Date().timeIntervalSince1970 * 1000).bigEndian
        var data = withUnsafeBytes(of: timestamp) { Data($0) }

        data.append(type)
        data.append(payload)

        guard let encryptionKey else {
            return
        }

        // We bind the direction so a peer cannot echo our own frames back to us.
        let sealed = try? AES.GCM.seal(
            data, using: encryptionKey, authenticating: Data([Self.macToPhone])
        )

        guard let combined = sealed?.combined else {
            return
        }

        let length = UInt32(combined.count).bigEndian
        var frame = withUnsafeBytes(of: length) { Data($0) }

        frame.append(combined)

        for connection in recipients {
            connection.send(content: frame, completion: .contentProcessed { error in
                if error != nil {
                    connection.cancel()
                }
            })
        }
    }
}

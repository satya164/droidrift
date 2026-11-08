import ServiceManagement
import SwiftUI

@main
struct DroidRiftApp: App {
    @State private var openAtLogin = SMAppService.mainApp.status == .enabled
    @State private var server = SyncServer()
    @Environment(\.openWindow) private var openWindow

    var body: some Scene {
        MenuBarExtra("DroidRift", image: server.address == nil ? "MenuBarIconOff" : "MenuBarIcon") {
            if server.keychainAccessDenied {
                Text("Keychain Access Denied")

                Button("Try Again") {
                    server.loadKey()
                }
            } else if server.address == nil {
                Text("Not Listening")
            }

            if server.deviceNames.isEmpty {
                Text("No Devices Connected")
            } else {
                Section("Connected Devices") {
                    ForEach(Array(server.deviceNames.enumerated()), id: \.offset) { device in
                        Text(verbatim: device.element)
                    }
                }
            }

            Divider()

            Button("Send Clipboard") {
                do {
                    try server.sendClipboard()
                } catch {
                    let alert = NSAlert()

                    alert.messageText = String(localized: "Couldn’t Send Clipboard")
                    alert.informativeText = error.localizedDescription

                    NSApplication.shared.activate()
                    alert.runModal()
                }
            }
            .disabled(server.deviceNames.isEmpty)

            Divider()

            Picker("Network", selection: $server.selectedAddress) {
                Text("None").tag(String?.none)

                if let saved = server.selectedAddress,
                   !server.networks.contains(where: { $0.address == saved }) {
                    Text("\(saved) (Unavailable)")
                        .tag(Optional(saved))
                        .disabled(true)
                }

                ForEach(server.networks, id: \.address) { network in
                    Text(verbatim: "\(network.name) \(network.address)").tag(Optional(network.address))
                }
            }

            Toggle("Open at Login", isOn: Binding(
                get: { openAtLogin },
                set: { enabled in
                    do {
                        if enabled {
                            try SMAppService.mainApp.register()
                        } else {
                            try SMAppService.mainApp.unregister()
                        }
                    } catch {
                        NSApplication.shared.activate()
                        NSAlert(error: error).runModal()
                    }

                    openAtLogin = SMAppService.mainApp.status == .enabled
                }
            ))
            .onAppear {
                openAtLogin = SMAppService.mainApp.status == .enabled
            }

            Divider()

            Button("Show Pairing Info") {
                openWindow(id: "qr")

                // We bring the window to the front because the app has no Dock icon.
                NSApplication.shared.activate()
            }
            .disabled(server.address == nil)

            Button("Reset Pairing…") {
                let alert = NSAlert()

                alert.messageText = String(localized: "Reset Pairing?")
                alert.informativeText = String(localized: "Connected devices will disconnect and need the new key to pair again.")
                alert.alertStyle = .warning

                let reset = alert.addButton(withTitle: String(localized: "Reset"))

                reset.hasDestructiveAction = true
                reset.keyEquivalent = ""
                alert.addButton(withTitle: String(localized: "Cancel"))

                NSApplication.shared.activate()

                if alert.runModal() == .alertFirstButtonReturn {
                    do {
                        try server.resetPairing()
                    } catch {
                        NSAlert(error: error).runModal()
                    }
                }
            }
            .disabled(server.keychainAccessDenied)

            Divider()

            Button("Quit DroidRift") {
                NSApplication.shared.terminate(nil)
            }
            .keyboardShortcut("q")
        }

        Window("Pairing Info", id: "qr") {
            if let address = server.address, let qrCode = server.qrCode {
                VStack(spacing: 0) {
                    Image(decorative: qrCode, scale: 1)
                        .interpolation(.none)
                        .resizable()
                        .frame(width: 256, height: 256)
                        .padding(.top, 20)

                    Text("Scan with the DroidRift Android app, or type the address and key.")
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding([.top, .horizontal], 20)

                    Form {
                        LabeledContent("Address") {
                            Text(verbatim: "\(address):\(SyncServer.port.rawValue)")
                                .textSelection(.enabled)
                        }

                        LabeledContent("Key") {
                            Text(verbatim: server.groupedKey)
                                .font(.system(.body, design: .monospaced))
                                .textSelection(.enabled)
                        }
                    }
                    .formStyle(.grouped)
                    .scrollDisabled(true)
                }
                .frame(width: 380)
                .fixedSize()
            } else {
                ContentUnavailableView(
                    "Not Listening",
                    systemImage: "network.slash",
                    description: Text("Choose a network in the DroidRift menu.")
                )
                .padding(20)
            }
        }
        .windowResizability(.contentSize)
    }
}

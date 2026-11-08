# DroidRift

Automatically sync clipboard content between Android and macOS.

## Features

- Support for text, rich text, and images.
- Direct encrypted connection between Android and Mac without third-party servers.
- Quick settings tile and share sheet integration.

## Setup

On macOS, the app runs in the menu bar. You'll need to choose a network to listen on before setting up the connection with the Android app.

To pair the devices, choose "Show Pairing Info" in the menu bar app, then scan the QR code from the Android app or type the address and key shown there.

On Android, the app cannot directly access the clipboard, so it reads system logs to watch for changes and opens an invisible window to read the clipboard. Reading logs requires granting the `READ_LOGS` permission to the Android app via ADB on a computer. To do this, run the following after installing the app:

```sh
adb shell pm grant org.satya164.droidrift android.permission.READ_LOGS
```

Note that both devices' clocks need to be within 30 seconds of each other.

## Requirements

- macOS 14 or later
- Android 13 or later

## Development workflow

### Android

The project requires JDK 17 and Android SDK platform 37.

To build and install the Android app on a connected device or emulator, run:

```sh
cd android
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n org.satya164.droidrift/.MainActivity
```

### macOS

The project requires Xcode 27.

To build and run the Mac app, run:

```sh
xcodebuild -project macos/DroidRift.xcodeproj -scheme DroidRift -configuration Debug -derivedDataPath /tmp/droidrift-derived-data build
open /tmp/droidrift-derived-data/Build/Products/Debug/DroidRift.app
```

The app will appear in the menu bar.

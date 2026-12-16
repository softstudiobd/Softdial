# SoftDial Basic Lite

Basic SIP voice-calling Android app by **Soft Studio BD**.

Current version: **1.0.18** (`versionCode 18`)  
Package: `com.softstudio.softdialbasiclite`  
Android: **10 or newer** (`minSdk 29`, `targetSdk 36`)  
CPU: **arm64-v8a**

## Features

- Two SIP server accounts, configured by the user in Settings
- UDP, TCP or TLS transport selection for each account
- Outgoing server selection
- Incoming-call screen
- Optional background incoming registration
- Boot receiver for restoring the background option after restart
- Recent calls
- Contacts access for choosing numbers
- Speaker and call controls during a call

## Privacy

- No SIP server, username or password is built into the app
- Account settings are stored locally on the device
- Android backup is disabled for the app
- No advertising or analytics library is included

## Engines

The app uses two basic SIP engine libraries in `app/libs/`:

- `sdkone-basic.aar`
- `servertwo-jain-basic.aar`

The engine libraries include BareSIP-based components with modifications by
Soft Studio BD. Their binary source code is not included in this repository.

## Build

Open the project in Android Studio or Android IDE and build the `app` module.
The two AAR files in `app/libs/` are required.

Release signing values are not stored in this repository. Provide them from
`~/.gradle/gradle.properties` or the command line:

```properties
SOFTDIAL_STORE_FILE=/path/to/your-keystore.jks
SOFTDIAL_STORE_PASSWORD=...
SOFTDIAL_KEY_ALIAS=...
SOFTDIAL_KEY_PASSWORD=...
```

Without those values, the release build is unsigned.

## License

The SoftDial Basic Lite application source code is MIT licensed. Binary engine
libraries include third-party components under their own licenses, including
BareSIP under BSD 3-Clause. See `LICENSE` and `THIRD_PARTY_NOTICES.md`.

# SoftDial Basic Lite

Basic SIP voice-calling Android app by Soft Studio BD.

- Two SIP server accounts, configured by the user in Settings
- Outgoing server selection
- Incoming-call screen and background incoming option
- Recents and contacts access
- No account, server, username or password is built into the app

## Build

Open the project in Android Studio or Android IDE and build the `app` module.
The two basic engine AAR files in `app/libs/` are required.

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

Application source code is MIT licensed. Binary engine libraries include third-party components under their own licenses; see `THIRD_PARTY_NOTICES.md`.

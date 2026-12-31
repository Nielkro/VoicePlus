# Voice Plus (PV2SVC)

A **client-side bidirectional bridge** between **Simple Voice Chat (SVC)** and **Plasmo Voice (PV)** — play with SVC on PV servers, or with PV on SVC servers, with no server-side changes.

![Fabric](https://img.shields.io/badge/modloader-Fabric-1976d2) ![Minecraft](https://img.shields.io/badge/minecraft-1.21.4%20--%2026.4.1-4caf50) ![Client](https://img.shields.io/badge/side-Client-9c27b0)

---

## What does it do?

- **SVC Client ⟷ PV Server:** connects to the server as a Plasmo Voice client and exposes a local UDP proxy for your Simple Voice Chat client.
- **PV Client ⟷ SVC Server:** connects to the server as a Simple Voice Chat client and exposes a local virtual Plasmo Voice server for your Plasmo Voice client.
- **Automatic mode detection (`AUTO`):** detects your installed client mod and the server's voice channel, and stays idle (pass-through) when no bridge is needed.
- Keeps the familiar voice chat UI (player list, icons, per-player volume adjustment).

It's **fully client-side** — install it on your client and you're done. The server doesn't need this mod.

---

## Requirements

- **Fabric API**
- **Fabric Language Kotlin**
- **Simple Voice Chat** on your client **and** **Plasmo Voice** on the server — *or* vice versa

---

## How it works

1. Your installed voice chat mod connects to a local virtual server that Voice Plus spins up on `127.0.0.1`.
2. Voice Plus connects to the remote server using the opposite voice protocol.
3. Voice audio is translated between SVC and PV in real time in both directions.

---

## Telemetry & Privacy

VoicePlus collects **100% anonymous, stateless telemetry data** solely to understand mod usage and prioritize Minecraft version support. 

- **Collected Data:** Minecraft version, Mod version, Java version, OS family (Linux/Windows/macOS), voice session duration bucket (`<5m`, `5-15m`, `15m-1h`, `1-3h`, `>3h`), and SOCKS5 bypass usage flag.
- **Privacy Guarantee:** No player usernames, UUIDs, session tokens, IP addresses, server addresses, hardware IDs, or audio data are ever collected or logged. No persistent device identifiers are stored.
- **Opt-Out:** You can disable telemetry at any time by setting `enableMetrics=false` in `config/voiceplus.properties` or via the in-game settings screen.

---

## Limitations

- Requires both SVC (client) and Plasmo Voice (server) to be installed — it bridges the two, it doesn't replace them.
- Voice features that exist only in one protocol (e.g. server-side add-ons for Simple Voice Chat) are limited to what SVC supports.

---

## Building from source

```sh
./gradlew chiseledBuild
```

The built jars for all supported versions (1.21.4, 1.21.11, 26.1, 26.2, 26.3, 26.4.1) are placed in `versions/<version>/build/libs/`.

---

## License

This project is licensed under the [Apache License 2.0](LICENSE).

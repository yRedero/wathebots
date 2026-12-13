# Wathe Bots

Fabric `1.21.1` mod adding human-like AI bots (backed by Carpet fake players) for **WATHE** (*The Last Voyage of the Harpy Express*) — featuring 3D train navigation, role-aware deduction & social etiquette, roof/ambush tactics, and an optional **zero-server-GPU distributed voice loop** (local LLM + 16-voice 3D Kokoro TTS + Push-to-Talk Whisper STT + `[ACTION:...]` voice-driven bot actions).

## Documentation

- **[Server Setup Guide](docs/SERVER-GUIDE.md)** — for server hosts (CPU-only, zero GPU/audio bandwidth, admin commands, `config/wathebots.json`).
- **[Client Setup Guide](docs/CLIENT-GUIDE.md)** — for players (optional 16-voice 3D TTS, `V` Push-to-Talk mic STT, and distributed Ollama LLM).

## Building

```bash
./gradlew build
# Output: build/libs/wathebots-0.1.0.jar
```

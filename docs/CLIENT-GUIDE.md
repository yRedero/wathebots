# Wathe Bots — Client Setup Guide (Voice, LLM & Mic)

This guide is for **players** joining a Wathe Bots server (or playing Single-Player).

> [!TIP]
> **Zero Config Editing Needed!** As of the latest build, `wathebots` **automatically detects** which local voice services are running on your PC (even if you start them while Minecraft is already open!).

---

## Choose What You Want to Run

You only need `wathebots-0.1.0.jar` in your client `mods/` folder. Beyond that, every piece is optional:

| Feature | Who needs it? | Size | What you get |
| --- | --- | --- | --- |
| **1. Local TTS** (Kokoro-82M) | Anyone who wants to **hear** bot voices | ~340 MB | **16+ distinct ultra-natural male & female voices** (American & British) in 3D positional audio (works with **Sound Physics Remastered**) + subtitles. |
| **2. Local STT** (Whisper) | Anyone who wants to **talk** to bots | ~145 MB | Hold **`V`** in-game to speak; nearby bots turn, reply, and **physically act on what you say** (investigate another wagon, follow you, suspect/vouch for players)! |
| **3. Local LLM** (`gemma3:4b`) | **Only 1 player** in the whole lobby! | ~3.3 GB | Generates natural in-character lines + `[ACTION:...]` gameplay decisions. *(Players on low-VRAM laptops can use `qwen2.5:1.5b` at ~1 GB instead.)* |

---

## Everyday Quick Start (Already Installed on Your Machine)

Before (or even **during**) Minecraft, run **one single command** in a terminal:

```bash
~/.local/bin/wathebots-voice start
```

Check status or stop everything anytime with:
```bash
~/.local/bin/wathebots-voice status
~/.local/bin/wathebots-voice stop
```

Then in Minecraft:
1. Join your Single-Player world or server (make sure you restarted Minecraft once after updating `wathebots-0.1.0.jar`).
2. Run `/wathebots speech status` — within 1–10 seconds you will see **`llmWorkers=1`**.
3. Test immediately with: `/wathebots say <botName> Did you hear something near the bar?`
4. Hold **`V`** (configurable under *Options → Controls → Key Binds → Wathe Bots*) and talk naturally to nearby bots:
   - *"There's a dead body in the bar wagon!"* → bots reply and **physically walk to the bar car** to inspect the scene.
   - *"Follow me, I'll show you!"* → trusted bots **follow you** along the train (unless they suspect you're the killer!).
   - *"Watch out, Benjamin has been acting sketchy near the cabins"* → bots update their suspicion & trust memory on `Benjamin`.
   - *"Aiden was with me in the lounge"* → trusted bots record an alibi vouch for `Aiden`.

---

## One-Time Installation (For Friends / Other Players)

### Step A — Install Local Multi-Voice TTS (Kokoro-82M, ~340 MB — Recommended for Everyone)
Gives every bot its own distinct, realistic male or female voice (16+ American & British voices):

**Linux / macOS / Windows (Python 3.10+):**
```bash
mkdir -p ~/.local/share/wathebots-voice/kokoro
python3 -m venv ~/.local/share/wathebots-voice/kokoro/venv
~/.local/share/wathebots-voice/kokoro/venv/bin/pip install kokoro-onnx soundfile
curl -fsSL https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0/kokoro-v1.0.onnx \
  -o ~/.local/share/wathebots-voice/kokoro/kokoro-v1.0.onnx
curl -fsSL https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0/voices-v1.0.bin \
  -o ~/.local/share/wathebots-voice/kokoro/voices-v1.0.bin
```
*(Or run Docker `ghcr.io/remsky/kokoro-fastapi-cpu:latest` on port `8880` — any OpenAI-compatible `/v1/audio/speech` server works!)*

### Step B — Install Local LLM (Ollama — Needed by at Least 1 Player)
- **Linux / macOS:**
  ```bash
  curl -fsSL https://ollama.com/install.sh | sh
  ollama pull gemma3:4b      # recommended for >= 6 GB VRAM (~3.3 GB); or qwen2.5:1.5b (~1 GB) for laptops
  ```
- **Windows:** Install from [ollama.com/download](https://ollama.com/download), then open PowerShell and run:
  ```powershell
  ollama pull gemma3:4b
  ```

### Step C — Install Local Mic STT (`whisper.cpp`, ~145 MB — Optional)
- **Windows:** Download `whisper-bin-x64.zip` from [whisper.cpp Releases](https://github.com/ggml-org/whisper.cpp/releases) and `ggml-base.en.bin` from [HuggingFace](https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base.en.bin), then run:
  ```powershell
  whisper-server.exe -m ggml-base.en.bin --host 127.0.0.1 --port 8178
  ```
- **Linux / macOS:** Build `whisper-server` with CMake (`cmake -B build -DWHISPER_BUILD_SERVER=ON && cmake --build build --target whisper-server -j`) and run:
  ```bash
  ./build/bin/whisper-server -m ggml-base.en.bin --host 127.0.0.1 --port 8178
  ```

---

## Optional Client Config (`config/wathebots-client.json`)

Everything is **enabled by default** and auto-detected, so you only need to touch this file if you want to change volume, hide subtitles, or pick a different Ollama model:

```json
{
  "enableLlmWorker": true,
  "llmEndpoint": "http://localhost:11434/v1/chat/completions",
  "llmModel": "gemma3:4b",
  "enableTts": true,
  "ttsEndpoint": "http://localhost:8880/v1/audio/speech",
  "ttsVoices": [
    "af_heart", "af_bella", "af_nicole", "af_sarah", "af_sky",
    "am_adam", "am_fenrir", "am_michael", "am_puck", "am_eric",
    "bf_emma", "bf_isabella", "bf_alice", "bm_george", "bm_fable", "bm_lewis"
  ],
  "ttsVolume": 0.9,
  "enableStt": true,
  "sttEndpoint": "http://localhost:8178/inference",
  "showSubtitles": true
}
```
*(Edits to `wathebots-client.json` reload automatically whenever you join a world — no Minecraft restart needed!)*

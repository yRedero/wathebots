# Wathe Bots — Server Setup Guide

This guide is for **server hosts** (or single-player world hosts).

> [!NOTE]
> **Zero GPU & Zero Audio Bandwidth on the Server:** The server never runs an LLM, TTS, or STT model. It only manages bot AI, navigation, clues, and tiny text packets (~150 bytes). Even a cheap CPU-only VPS can host 20+ bots effortlessly.

---

## 1. Requirements (Server `mods/` folder)

Place `wathebots-0.1.0.jar` into your server's `mods/` folder alongside:
- **Minecraft** `1.21.1` + **Fabric Loader** `>= 0.16.0`
- **Fabric API**
- **WATHE** (`wathe-1.4.1-1.21.1.jar` + its dependencies `ratatouille`, `cardinal-components-api`, etc.)
- **Carpet** (`fabric-carpet-1.21-*`) — used for real server-side fake players

*(Optional: Simple Voice Chat can remain installed as usual; Wathe Bots does not require any voice-chat server plugin.)*

---

## 2. How Voice & AI Work on a Server

- **If NO player runs a local LLM:** Bots still play the full game silently (stalking, mood tasks, sitting, peace-sign greetings, revolver pickups, crowbar roof routes, witness deduction). No fake template chat is spammed.
- **If AT LEAST 1 player runs a local LLM:** That player's client automatically advertises `llm=true` to the server. The server dispatches short dialogue jobs to capable clients (load-balanced round-robin if multiple players have an LLM), validates any `[ACTION:...]` gameplay decision returned by the LLM (`GOTO_CAR=bar|dining|cabins|outside|front|back`, `FOLLOW`, `SUSPECT=<Player>`, `VOUCH=<Player>`, `BACK_AWAY`) against the bot's trust and role fairness rules, and broadcasts the spoken line to nearby players for local 3D multi-voice TTS playback.

---

## 3. Server Commands (Op Level 2)

### Spawning & Lobby
| Command | What it does |
| --- | --- |
| `/wathebots fill <count>` | Spawn `<count>` bots with vintage passenger names in the ready area. |
| `/wathebots fillreal <count>` | Spawn `<count>` bots with real Mojang skins (throttled safely). |
| `/wathebots spawn <name>` | Spawn one specific bot. |
| `/wathebots remove <name\|all>` | Remove one bot or all bots. |
| `/wathebots list` | List all bots, their phase (`LOBBY`/`IN_GAME`), role, and coordinates. |

### Voice, AI & Debugging
| Command | What it does |
| --- | --- |
| `/wathebots speech status` | Check how many connected players are serving as `llmWorkers` + job stats. |
| `/wathebots say <bot> <prompt>` | Force `<bot>` to generate and speak a live AI voice line right now. |
| `/wathebots hear <player> <text>` | Simulate `<player>` saying `<text>` aloud to nearby bots (tests NLU without a mic). |
| `/wathebots debugclues on\|off` | Print live `[clue]`, `[talk]`, `[sound]`, `[task]`, `[stt]`, and `[llm]` logs to ops. |
| `/wathebots memory <bot>` | Inspect `<bot>`'s sightings, suspicions, credibility, and 6 latest clues. |
| `/wathebots personality <bot>` | Show `<bot>`'s personality traits, gait style, and quirk. |
| `/wathebots roof <bot> [ambush]` | Command a killer bot (with crowbar / >= 25 coins) to climb the roof or ambush on the outside ledge. |
| `/wathebots nav [rebuild]` | Show 3D train navigation grid & async pathfinder performance stats. |
| `/wathebots reload` | Reload `config/wathebots.json` from disk. |

---

## 4. Server Config (`config/wathebots.json`)

Created automatically on first boot. Key options:
```json
{
  "defaultFillCount": 8,
  "doorMode": "event",
  "autoReboardLobby": true,
  "enableChatReports": false,
  "debugClues": false,
  "speechLanguage": "en",
  "speechLlmTimeoutTicks": 80,
  "speechMaxConcurrentJobs": 4,
  "speechRequireLlm": true
}
```
- **`speechLanguage`**: `"en"` (English), `"de"` (German), `"fr"`, `"es"`, etc. — tells client LLMs which language bots should speak.
- **`doorMode`**: `"event"` (bots open doors normally) or `"keys"` (bots must use real cabin keys, door-side exit buttons, or killer lockpicks).

> [!TIP]
> On *The Harpy Express*, enable WATHE's built-in anti-repeat role weights once so the same players/bots aren't picked as killer every round:
> `/wathe:gameSettings set weights true`

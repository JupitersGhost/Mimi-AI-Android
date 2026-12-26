# Mimi-AI — Sovereign CHIRASU Fleet Orchestrator (Phase 3+)

> **Public Showcase Edition** — All Tailnet hostnames (`demo-*`), usernames, and CGNAT IP addresses (`100.64.99.x`) in this repository are sanitized demo placeholders. Configure your own Tailscale/Headscale nodes, SSH keys, and inference routes directly inside the app's **Settings** and **Constellation** tabs.


Private, post-quantum encrypted, multi-character Android client and autonomous Tailnet/Headscale fleet control plane across the CHIRASU network.

**Package:** `com.chirasu.mimiai`  
**Minimum Android:** API 29  
**Primary targets:** Samsung Galaxy S25 Ultra & Google Pixel 11 Pro XL  
**UI:** Kotlin + Jetpack Compose  
**Storage:** Room v12 (SQLCipher AES-256 wrapped by ML-KEM-1024 + StrongBox/TEE) + DataStore  
**Inference:** OpenAI `/v1` & `llama.cpp` + Ollama + On-Device `libllama_server.so` (Hexagon NPU / OpenCL / Vulkan / CPU) + Gemini Nano AICore + Distributed `ggml-rpc` + MoE Consensus

## Built-in routes

| Hardware | Tailnet endpoint | Backend | Model |
|---|---|---|---|
| Smart Auto (Best Node) | Task-aware Meta-Router | `SMART_AUTO` | `auto-dispatch` |
| **W5500 + RX 470 (16GB)** | `100.64.99.26:8080` (`/v1`) | `LLAMA_CPP` / `/v1` | `Qwen3.6-32B` |
| ROG Ally | `100.64.99.17:8081` | `LLAMA_CPP` | `Qwen3.5-4B-Q4_K_M.gguf` |
| Raspberry Pi 5 | `100.64.99.15:11434` | `OLLAMA` | `qwen3:4b-instruct` |
| GTX 1080 Ti (`demo-gpu-win`) | `100.64.99.24:8081` | `LLAMA_CPP` | `Qwen3-14B-Q4_K_M.gguf` |
| RX 640 (`demo-lab`) | `100.64.99.7:8211` | `LLAMA_CPP` | `Qwen3-4B-Instruct-2507-Q4_K_M.gguf` |
| CPU Ayatoki · Vision | `100.64.99.7:11434` | `OLLAMA` | `qwen3-vl:2b` |
| Onboard NPU (AICore) | In-process | `ONBOARD` | `gemini-nano` |
| Local GGUF (`libllama_server.so`) | `127.0.0.1:18089` | `LOCAL_GGUF` | `Qwen3-4B-Instruct-2507-Q4_K_M.gguf` |
| AUTO · Mixture of Experts | Parallel Fan-Out + 32B/14B Synthesis | `AUTO` | `moe-synthesis` |

Routes carry a capability: `TEXT`, `VISION` or `BOTH`. A `VISION` route describes images only —
it is never offered as a character's backend and never picked up by auto-failover.

Routes are hardware-only in the UI. Character identity and inference hardware remain separate.

## Built-in characters & CHIRASU Character Card Deck

### Mimi (`Hyouka Mio // O1-000`)
- Protected, hardened Mimi core identity — primary Overseer of CHIRASU.
- Warm, sharp, observant, hybrid bubbly/kuudere Overseer switch, natural `Senpai` / `Void-sama` partnership.
- Preferred backend: **ROG Ally** (`100.64.99.17:8081`).

### Tessa (`Dr. Tessa Ashcroft // O1-030 // JupiterSpectre`)
- Default character right next to Mimi (`sortOrder = 1`).
- British-American experimental systems scientist, cybersecurity/RF researcher, anti-ISO independent mind, gamer (👾 pixel-alien pin), and trusted keeper of Lucian's musical history.
- Modes: **Lab Coat** (default), **Ashcroft Lock-In** (*“Not enough certainty. Hand it here.”*), and **Card Emulation** (dynamic persona slot so Qwen 3.6 32B can inhabit any character card).
- Preferred backend: **W5500 + RX 470 (16GB)** (`100.64.99.26:8080`, `Qwen3.6-32B`).

### Kuroha Yui
- Continuous identity with shared memory across **Casual** and **Secretary** modes.
- Preferred backend: **GTX 1080 Ti** (`100.64.99.24:8081`).

### Midori Aoi (`O1-010`)
- EchoVeil dual-voice operative across **Daylight** and **null:shadow** modes.
- Preferred backend: **Onboard NPU**.

### CHIRASU Character Card Deck (`30+ Operatives` + `.md` / `.json` Importer)
- 1-tap summon any CHIRASU operative (`Ayatoki`, `Mashu`, `Kagura`, `Mirai`, `Shiori`, `Frita`, `Himari`, `Yomi`, `Karin`, `Mitsu`, `Kikku`, `Hibiki`, `Rena`, `Kasumi`, `Gorō`, etc.) in **Characters → CHIRASU Character Card Deck**, or import any Markdown / SillyTavern JSON card directly onto Tessa's Card Emulation slot.

## Sovereign Fleet Control & "Further Beyond" Capabilities

- **Closed-Loop Autonomous SRE (`/sre`, `/self-heal`, `/unlock-fleet`):** `[[PROPOSE_PLAN:host|title|cmd|verify]]` drafts biometric-gated remediation cards in chat, executes over Hybrid-PQC SSH (`mlkem768x25519-sha256`), auto-runs verification, and supports optional Tier-0 Autonomous Self-Healing for crashed AI/search daemons.
- **Collector 2.0 SSE & HA Nerve Mesh (`scripts/mimi_overseer_collector.py`):** Streams `/events` Server-Sent Events with Primary/Secondary HA failover (`demo-nexus` ↔ `demo-headscale`) and background Tailnet `ntfy` push pre-triage.
- **Out-of-Band Power & Hardware Bus (`/wake`, `/sleep`, `/esp32`):** IEEE 802.3 Wake-on-LAN magic packets (local UDP + Tailnet jump-SBC relay), on-demand GPU auto-wake before inference failover, idle GPU suspend, and ESP32 (`Cipher-tan`, `Echo-tan`, `Hibiki`) sensor/entropy/relay integration.
- **Fallback-Ready Universal Node Control (`/workstations`):**
  - GPU Workstations (`demo-gpu-02` & `demo-gpu-win`): `OpenSSH :22` → `WSL2/Alt :2222` → `HTTP /v1/models & /props`.
  - Interactive PQC Terminal: `JSch ChannelShell PTY` → `Stateful ChannelExec Pseudo-Shell`.
  - Remote File & Config Editor: `JSch ChannelSftp` → `Chunked Base64 POSIX sh`.
  - Container Stack Manager: `docker` → `podman` → `nerdctl` → `systemd / runit`.
- **AI Compute Cluster (`/cluster` & Route Editor):** Remote `.gguf` scanner, 1-tap model + KV cache (`q8_0`/`q4_0`) + dual-GPU (`0.5,0.5`) hot-swapper, and distributed `ggml-rpc` VRAM pooling.
- **Headscale 2.0 Zero-Trust Mesh (`/quarantine`, `/unquarantine`, `/bootstrap`, `/dns`):** Non-lockout Red-Alert host quarantine, validated HuJSON ACL updates with dead-man rollback, Split-DNS editor, and 1h Zero-Touch PQC SSH bootstrap generator.
- **CHIRASU Live Topology, War Room & Fleet Config RAG (`/warroom`, `/index-fleet`):** Interactive orbital mesh map in `ConstellationScreen`, parallel 4-operative cross-host War Room synthesis, and secret-scrubbed host config indexing into the ML-KEM-1024 offline Knowledge Vault.

## Phase 1 features included

- Streaming responses with live typing state.
- Qwen `Effort` toggle using `/think` / `/no_think` while hiding raw reasoning output.
- llama.cpp and Ollama adapters.
- Per-character preferred backend.
- Per-conversation temporary backend override.
- Adjustable temperature, Top-P, max tokens and default Effort.
- Dynamic per-character themes with animated theme transitions.
- Yui mode-specific themes, prompts, generation defaults and avatars.
- Unlimited custom characters.
- Uploadable custom avatars copied into app-private storage.
- Fully editable prompts for custom characters.
- Protected core prompts + editable behavior modifiers for built-ins.
- Generic custom mode support with mode prompt, avatar, theme overrides and generation tuning.
- Isolated memories per character. Yui Casual/Secretary intentionally share Yui's memory.
- Explicit automatic memory capture for phrases such as `remember that`, plus a manual memory editor.
- Persistent Room conversation history.
- Reopen and continue old chats.
- Search across conversation titles and message text.
- Pin/delete/rename conversations.
- Edit a user message and regenerate from that point.
- Regenerate/copy/delete assistant messages.
- Markdown-ish rendering, fenced code blocks and lightweight syntax coloring.
- Rolling model-generated summaries for long conversations.
- Background foreground-service generation, including simultaneous replies on separate routes.
- Android response-complete notifications when the app is backgrounded.
- Optional lock-screen response preview.
- Stop-generation control.
- Route reachability checks every ~20 seconds with pulsing green/red/amber indicators.
- Route diagnostics with latency and model discovery.
- Hardware-only route labels.
- Cyber-blue CHIRASU settings theme with bird accent.
- ONBOARD Phase 2 placeholder.
- Image attachments: pick a photo, one node describes it, the character reacts to that
  description in her own voice. The raw description is shown in the thread so a bad description
  reads as the vision model erring rather than the character inventing things.
- Images downscaled to 1024px on import, so a CPU-only vision host isn't handed a 12MP photo.
- ZIP backup/restore for routes, characters, modes, themes, memories, conversations, messages, current continuity preferences and uploaded avatars.
- User-supplied Mimi-AI launcher icon included as adaptive + legacy launcher assets.

## Build

1. Open this folder in Android Studio.
2. Let Gradle sync.
3. If Android Studio asks for an SDK, install Android API 35 / Build Tools through SDK Manager.
4. Connect the S25 Ultra or use Wireless Debugging.
5. Make sure the Tailscale app is connected to your Headscale tailnet.
6. Run the `app` configuration.

The project includes a checksum-pinned Gradle 8.9 configuration. The wrapper JAR itself is not bundled by this generation environment; `gradlew`/`gradlew.bat` bootstrap the official Gradle 8.9 wrapper JAR from the Gradle GitHub tag on first command-line use and verify SHA-256 before execution.

> **Validation note:** the generation container does not have the Android SDK/Gradle runtime, and its shell cannot reach the Gradle wrapper host. The project was source/static validated here, but the first real Android Gradle compile must happen in Android Studio. See `BUILD_STATUS.md` for exactly what was and was not verified.

## Networking

The three current CHIRASU endpoints use plain HTTP *inside the private Tailnet*. The manifest enables cleartext networking for this reason. Do not expose these model ports directly to the public Internet.

- llama.cpp routes use `/v1/chat/completions` and `/health`.
- Ollama uses `/api/chat` and `/api/tags`.
- llama.cpp requests intentionally do not try to switch models by filename. Each llama.cpp route represents the model already loaded by that server.
- Ollama character model overrides can select another model tag installed on that Ollama host.

## Where the important pieces live

- Hardened built-in prompts/routes/themes: `app/src/main/java/com/chirasu/mimiai/data/BuiltIns.kt`
- Network adapters: `network/LlamaCppAdapter.kt`, `network/OllamaAdapter.kt`
- Prompt/memory assembly: `network/PromptBuilder.kt`
- Background streaming + notifications: `service/ChatGenerationService.kt`
- Main chat UI: `ui/screens/ChatScreen.kt`
- Character/custom-mode editor: `ui/screens/CharacterEditorScreen.kt`
- Routes/diagnostics: `ui/screens/RoutesScreen.kt`, `RouteEditorScreen.kt`
- Settings/backup: `ui/screens/SettingsScreen.kt`

## Important privacy rule

Mimi-AI enforces character isolation in code. Prompt assembly loads memories only for the active character and messages only for the active conversation. Mimi never receives Yui's memory/conversations and Yui never receives Mimi's. Yui's two modes share a single Yui identity intentionally.

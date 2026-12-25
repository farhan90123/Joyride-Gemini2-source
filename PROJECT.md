# PROJECT — Joyride Gemini Edition

## Overview
Joyride Gemini Edition is a complete AI-agent architecture migration of the open-source [fundotinc/joyride](https://github.com/fundotinc/joyride) Android application from OpenAI ChatGPT/Skydive to Google's official Gemini API.

No ChatGPT account or OpenAI subscription is required. Users provide one or more Gemini API keys from [Google AI Studio](https://aistudio.google.com/apikey), encrypted on-device via AndroidKeyStore AES-256-GCM.

## Core Principles
1. **Preserve the Joyride experience**: 3D foil pouch welcome screen, Joy artwork, Home screen widget, Quick Settings tile, floating pointer, ink/banner overlays, and Android Accessibility integration (`Joyride Controls`) are preserved.
2. **Modular Gemini provider architecture**: Models are configurable and never hardcoded into business logic.
3. **Adaptive multi-API processing**: Unlimited dynamic API keys with an intelligent scheduler that dispatches independent subtasks concurrently when multiple healthy keys are available.
4. **Honest capabilities & safety**: Every declared tool is genuinely implemented. Sensitive external actions (`prepare_message`) require explicit user confirmation. Password fields are never typed into or read. API keys are never logged or displayed in full.
5. **Graceful fallbacks**: Real-time voice uses Gemini Live API (`BidiGenerateContent` WebSocket) when supported and falls back seamlessly to modular Android STT + Gemini + TTS.

## Module Structure
- `app/src/main/java/inc/fun/joyride/gemini/` — Gemini models, encrypted multi-key store, error classifier, HTTP client, adaptive scheduler, preferences, runtime, agent coordinator, Live API voice client & modular fallback.
- `app/src/main/java/inc/fun/joyride/gemini/ui/` — First-launch Gemini onboarding view, multi-API key manager, and adaptive performance dashboard (`GeminiSettingsActivity`).
- `app/src/main/java/inc/fun/joyride/tools/` — Modular `AgentTool` interface, `ToolRegistry`, `AdaptiveScreenCapturer` (with 64-bit dHash change detection), and 40 working Android control tools.
- `kernel/service/src/inc/fun/joyride/skydive/` — Preserved Accessibility service (`SkydiveWindows`), gesture injector (`SkydiveGesture`), editor (`SkydiveEditor`), visual overlays (`SkydiveOverlays`, `SkydivePointer`, `SkydiveInk`, `SkydiveAnnouncement`), microphone controller (`SessionMicrophone`), and rewired `SkydiveForeground`.

## Feature Inventory (OpenAI → Gemini Migration)
| Original Feature | Original Implementation | Gemini Replacement |
|---|---|---|
| Account Auth | ChatGPT OAuth PKCE (`ChatLogin.kt`) | Gemini API Key Onboarding + Encrypted Multi-Key Store |
| Signaling | `SkydiveSignaling.java` (`chatgpt.com/realtime/sd`) | `GeminiHttpClient.kt` + `GeminiLiveVoiceClient.kt` |
| Continuous Screen | WebRTC H.264 stream (`SkydiveVideo.kt` / `SkydivePeer.kt`) | `AdaptiveScreenCapturer.kt` (ImageReader + dHash + JPEG) |
| Live Voice | WebRTC audio track | `GeminiLiveVoiceClient` (`BidiGenerateContent`) + `ModularVoicePipeline` |
| Tool Execution | QuickJS desktop wire commands (`commands.mjs`) | Native Kotlin `ToolRegistry` + Gemini `functionDeclarations` (40 tools) |
| UI Control | `SkydiveGesture` + `SkydiveEditor` + `SkydiveWindows` | Preserved & expanded with semantic `ACTION_CLICK` / `ACTION_SCROLL` |
| Visual Feedback | `SkydiveOverlays` (pointer, ink, banner, end pill) | Preserved & driven directly by `GeminiAgentCoordinator` |

## Development Progress
- [x] Clone and analyze original `fundotinc/joyride` repository
- [x] Install Android SDK 37 & Build-Tools 37.0.0
- [x] Replace OpenAI/WebRTC/QuickJS dependencies with OkHttp
- [x] Implement encrypted unlimited multi-key store (`GeminiKeyStore`)
- [x] Implement adaptive multi-key scheduler with parallel execution & telemetry
- [x] Implement 40 working Android tools across 6 categories
- [x] Implement `GeminiAgentCoordinator` autonomous loop
- [x] Implement `GeminiLiveVoiceClient` + `ModularVoicePipeline`
- [x] Build onboarding, key manager, and performance dashboard UI
- [x] Write unit tests for key store, scheduler, dHash, and tool schemas
- [ ] Run unit tests and produce a signed APK for the next public release

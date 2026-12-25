# Changelog

## 1.0.2-gemini (2026-12-25)

### Reliability
- Stop forcing a non-default generation temperature that Gemini models may reject.
- Show Gemini's sanitized HTTP 400 explanation so invalid request causes are actionable.

## 1.0.1-gemini (2026-12-25)

### Reliability
- Retry Gemini requests across all eligible API keys, honor rate-limit backoff periods, and retry the key pool with bounded attempts when every key is temporarily unavailable.
- Interpret structured HTTP 400 statuses and retry only explicitly transient errors; return permanent invalid-request errors immediately.

## 1.0.0-gemini (2026-12-25)

### Major Architecture Migration (OpenAI Skydive → Google Gemini)
- Removed ChatGPT OAuth PKCE (`ChatLogin.kt`, `ChatCredentials.kt`, `SignInService.kt`).
- Removed OpenAI WebRTC/QuickJS runtime dependencies (`SkydiveSignaling.java`, `SkydivePeer.kt`, `SkydiveCalls.kt`, `SkydiveVideo.kt`, `webrtc-sdk`, `quickjs-kt-android`, `androidx.browser`).
- Added `OkHttp 4.12.0` for Gemini REST and `BidiGenerateContent` Live API WebSockets.
- Added modular Gemini provider registry (`GeminiModels.kt`) with 2026 verified models (`gemini-helium`, `gemini-4-neon`, `gemini-4-carbon`, `gemini-3.8-flash`, `gemini-3.5-flash-lite`, `gemini-live-1`, `gemini-4-live`).
- Added AndroidKeyStore AES-256-GCM encrypted unlimited multi-API key store (`GeminiKeyStore.kt`).
- Added `AdaptiveApiScheduler.kt` with dynamic worker scaling, concurrent parallel subtask execution, key health/latency scoring, in-flight deduplication, HTTP 429 backoff/failover, shared-quota warnings, and speedup telemetry.
- Added `GeminiErrorClassifier.kt` with detailed error taxonomy and automatic API key redaction.
- Added `AdaptiveScreenCapturer.kt` (`MediaProjection` + `ImageReader` + 64-bit perceptual dHash change detection + rolling history buffer).
- Added `GeminiAgentCoordinator.kt` implementing `Understand -> Plan -> Observe -> Act -> Verify -> Continue` with parallel pre-analysis, steering, action history, and bounded retry recovery.
- Added `GeminiLiveVoiceClient.kt` (WebSocket `BidiGenerateContent`, PCM 16kHz/24kHz, RMS VAD, barge-in) and `ModularVoicePipeline.kt` (Android STT + TTS fallback).
- Added `DefaultToolRegistry.kt` with 40 working Android tools across Screen Observation, UI Interaction, App Management, Device Controls, Communication/Content, and Files/Media.
- Added `GeminiOnboardingView.kt` (first-launch dynamic multi-key setup + Google AI Studio link + live validation) and `GeminiSettingsActivity.kt` (key management, model/voice settings, live performance dashboard, permission diagnostics).
- Preserved original Joyride welcome foil-pouch animation, Joy artwork, Home widget, Quick Settings tile, Accessibility service, gesture engine, editor safety checks, and floating visual overlays.
- Added unit tests: `GeminiKeyStoreTest`, `AdaptiveApiSchedulerTest`, `FrameHasherAndToolsTest`.
- Added documentation: `PROJECT.md`, `GEMINI_ARCHITECTURE.md`, `TOOLS.md`.

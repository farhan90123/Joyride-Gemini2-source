# GEMINI_ARCHITECTURE — Gemini Integration & Multi-API Scheduler

## 1. Provider & Model Architecture
`GeminiModels.kt` decouples model selection from agent logic. Current verified defaults (configurable in Onboarding & Settings):
- **Agent Reasoning Model**: `gemini-helium` (default; also supports `gemini-4-neon`, `gemini-4-carbon`, `gemini-3.8-flash`)
- **Fast Parallel Subtask Model**: `gemini-3.5-flash-lite`
- **Real-Time Live Voice Model**: `gemini-live-1` (also supports `gemini-4-live` on `BidiGenerateContent`)

Dynamic model discovery merges live results from `GET /v1beta/models` (authenticated via `x-goog-api-key` header).

## 2. Adaptive Multi-API Key Store & Encryption
`GeminiKeyStore.kt` supports an **unlimited** number of dynamically added Gemini API keys:
- Stored encrypted at rest using **AndroidKeyStore AES-256-GCM** (`joyride.gemini.keys.v1`).
- Raw keys are never exposed in logs, `toString()`, or UI (`AIza••••abcd` masking).
- Each `ApiKeyEntry` tracks: `enabled`, `projectGroup`, `validationStatus`, `connectionStatus`, `lastError`, `compatibleModels`, `totalRequests`, `successfulRequests`, `failedRequests`, `rateLimitHits`, `activeRequests`, `avgLatencyMs`, `backoffUntilMs`, and `lastValidatedAtMs`.

## 3. Adaptive API Scheduler & Parallel Worker Pool
`AdaptiveApiScheduler.kt` dynamically scales concurrency to the number of healthy eligible API keys:
- **1 key**: `SINGLE_KEY` mode — normal sequential operation.
- **2+ keys**: `MULTI_KEY_PARALLEL` mode — up to `min(subtasks.size, usableKeys.size)` concurrent workers via coroutine `Semaphore`.
- **Key Scoring Formula**: Balances `activeRequests * 1000` (utilization) + `avgLatencyMs` (EMA latency) + `failRate * 800` + `projectGroup` diversity penalty (500ms) + round-robin tie-break.
- **Shared Quota Transparency**: Keys marked with the same `projectGroup` trigger a warning in the dashboard noting they may share Google Cloud project quotas.
- **Deduplication**: Identical in-flight requests sharing a `dedupKey` coalesce onto a single API call.
- **Rate-Limit Handling**: Parses HTTP 429 `Retry-After` and Google `RetryInfo.retryDelay`, places the affected key in backoff, and fails over to other eligible keys. When the pool is exhausted by retryable errors, waits for the earliest key backoff to expire and retries the pool with bounded attempts.
- **Speedup Telemetry**: Records real measured wall-clock time vs sum of subtask latencies (`measuredSpeedup`).

## 4. Autonomous Agent Loop
`GeminiAgentCoordinator.kt` runs:
`Understand -> Plan -> Observe -> Act -> Verify -> Continue`
- Preserves bounded short-term conversation history (24 turns) and action history (60 records).
- When 2+ healthy keys are active and a screenshot is available, runs **parallel pre-analysis** (visual layout summary + task decomposition) concurrently using the fast model.
- Supports live user steering while a task is running.
- Distinguishes definite tool failures from `UNKNOWN_OUTCOME` and bounds iterations (`maxIterations = 18`) and consecutive errors (`maxConsecutiveErrors = 3`).

## 5. Voice & Multimodal Pipeline
- **Primary**: `GeminiLiveVoiceClient.kt` connects to `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent` with 16kHz PCM mic capture, RMS VAD, 24kHz PCM playback, barge-in flush, and live `toolCall`/`toolResponse` bridging.
- **Fallback**: `ModularVoicePipeline.kt` uses Android `SpeechRecognizer` (STT) + `GeminiAgentCoordinator` + Android `TextToSpeech` (TTS) whenever Live API is unavailable or unselected.

## 6. Adaptive Screen Observation
`AdaptiveScreenCapturer.kt` replaces continuous H.264 WebRTC streaming with:
- `MediaProjection` + `VirtualDisplay` + `ImageReader` (capped at 960px long edge, JPEG 72%).
- Local 64-bit perceptual difference hash (`FrameHasher.dHashFrom9x8`) to skip redundant uploads when the screen hasn't changed meaningfully.
- Rolling history ring buffer (6 snapshots) for before/after verification.

## 7. Error Handling & Recovery
`GeminiErrorClassifier.kt` classifies: `INVALID_API_KEY`, `UNAVAILABLE_CREDENTIALS`, `RATE_LIMITED`, `QUOTA_EXHAUSTED`, `TIMEOUT`, `NETWORK_DISCONNECTED`, `SERVER_ERROR`, `UNSUPPORTED_MODEL`, `INVALID_REQUEST`, `MALFORMED_RESPONSE`, `TOOL_EXECUTION_FAILED`, `ACCESSIBILITY_DISCONNECTED`, `PERMISSION_DENIED`, `CANCELLED`.
HTTP 400 responses are classified from Google's structured status and retry metadata: transient statuses retry with bounded backoff, key-specific failures can fail over, and ordinary `INVALID_ARGUMENT` requests are not retried. The API's sanitized error explanation is shown for invalid requests. Agent generation leaves temperature at the model default for compatibility. All potential API keys are scrubbed from error strings via `redactKey`.

# Architecture

The backend thinks and the phone acts. The backend understands language, plans, and *asks* for an action. Only the Android app can perform one, after checking permissions and getting the user's approval, and it reports back what really happened. The backend never says "done" until it has that result.

```mermaid
flowchart LR
  subgraph Phone["Android app (device authority)"]
    UI["feature:assistant / settings / permissions"]
    DOM["domain: models + repository interfaces"]
    DATA["core:data: repositories, tokens, settings"]
    NET["core:network: protocol, WebSocket, auth"]
    TOOLS["Tool executor + approval UI (P3)"]:::later
    MEM["Encrypted memory (P4)"]:::later
    UI --> DOM
    DATA --> DOM
    DATA --> NET
    TOOLS -.-> DATA
    MEM -.-> DATA
  end
  subgraph Server["FastAPI backend (reasoning only)"]
    API["api: REST + /v1/ws"]
    AUTH["auth: pairing + JWT"]
    CONV["agents: conversation turns"]
    LLM["llm: LLMClient interface; Claude, xAI, Gemini, OpenRouter clients"]
    SAFE["tools registry + risk policy (P3)"]:::later
    API --> AUTH
    API --> CONV --> LLM
    SAFE -.-> CONV
  end
  NET <-->|"REST + WebSocket, TLS outside debug builds"| API
  LLM -->|"HTTPS, one provider chosen by SANTA_LLM_PROVIDER"| Provider["Claude, xAI, Gemini or OpenRouter API"]
  classDef later stroke-dasharray: 5 5
```

Dashed parts do not exist yet.

## Android modules

| Module | Type | Holds |
|---|---|---|
| `:app` | app | `Application`, activity, navigation, build-type settings |
| `:domain` | pure Kotlin | Models, repository interfaces, URL validation. No Android, no libraries beyond coroutines |
| `:core:network` | pure Kotlin | Protocol models, `SantaConnection` (reconnect, ping), `AuthApi` |
| `:core:data` | Android | Repository implementations, DataStore, connectivity, Hilt bindings |
| `:core:ui` | Android | Theme, icons, shared screen layout |
| `:feature:assistant` | Android | Chat screen and ViewModel |
| `:feature:settings` | Android | Pairing, server URL, reply language |
| `:feature:permissions` | Android | About and permissions explained |

Features depend on `:domain` and `:core:ui`, never on `:core:data` or on each other. Later: `:feature:tools` (P3), `:feature:memory` (P4), `:feature:notifications` and `:feature:screen` (P5).

## Backend packages

| Package | Holds |
|---|---|
| `santa.api` | REST and WebSocket routes |
| `santa.auth` | Pairing, JWTs, throttling |
| `santa.core` | Settings from the environment, structured logs |
| `santa.llm` | `LLMClient` interface and four implementations chosen by `SANTA_LLM_PROVIDER`: Claude (Anthropic SDK), and over `httpx`: Grok (xAI Responses API), Gemini (Interactions API) and OpenRouter (Responses API) |
| `santa.agents` | Session store and single-turn orchestration |
| `santa.protocol` | Wire models, the source of truth for the contract |
| `santa.prompts` | SANTA's system prompt |

Later: `santa.language` (P2), `santa.tools` and `santa.safety` (P3), `santa.memory` (P4). They are not created early, because an empty package looks like a feature.

## Changes from the proposed architecture

- **No `:core:common`.** Nothing needs it yet.
- **`:domain` and `:core:network` are plain Kotlin modules.** Their tests run without Android, and the compiler stops Android types leaking in.
- **No use-case classes.** Each would only forward to a repository. Add one when an operation spans several repositories, probably in P3.
- **A pairing code was added.** With only `POST /v1/auth/device`, anyone who could reach the server could register and spend your Claude credit. The code is typed once in the app and never stored there.

## Decisions

| Decision | Reason | Cost |
|---|---|---|
| `minSdk 28` | Covers nearly all phones in use, and needs no workarounds for TLS, adaptive icons or the P2 foreground-service permission | Excludes Android 8.1 and older |
| Claude Messages API, not Anthropic's hosted agents | Tools run on the phone after approval, so our backend has to own the loop | We write the loop in P3 |
| xAI through its REST Responses API, not the gRPC `xai_sdk` | xAI recommends Responses for new integrations; plain HTTP keeps one small dependency (`httpx`) and is easy to test | We parse the event stream ourselves |
| `store: false` on every xAI request | Otherwise xAI keeps the conversation for later retrieval (rule 4) | Each request resends the history |
| Gemini through the REST Interactions API with `store: false`, not the `google-genai` SDK | Google names Interactions the default API and `generateContent` legacy; `store: false` keeps it stateless. Plain HTTP avoids a second large SDK | We parse the step-based event stream ourselves |
| OpenRouter with `provider.data_collection: "deny"` on every request | Keeps messages away from upstream providers that may store or train on them (rule 4). `SANTA_OPENROUTER_ZDR=true` narrows routing to Zero Data Retention endpoints | Some models have no qualifying endpoint and return an error |
| Model names checked at startup against the provider's naming (`claude-`, `grok-`, `gemini-`, OpenRouter `author/slug`) | A Claude model sent to xAI, or a bare name sent to OpenRouter, should stop the server, not fail on every message | A new naming scheme needs a code change |
| Conversation in memory on both sides | Rule 4: nothing is stored without consent. The app says so if the server forgets | Lost when either process ends. The server must run as one process |
| Stateless JWTs | No database in P1 | One device cannot be revoked alone. Rotating `SANTA_JWT_SECRET` revokes all |
| Refresh token in app-private DataStore, excluded from backup | Android isolates it from other apps | Readable on a rooted phone. Keystore encryption is planned for P4 |
| Resend with the same `message_id` | A dropped connection never loses a message or bills a finished one twice | The server keeps the last 20 replies of each session |
| Refusal fallback (beta) on by default | If Claude's safety classifier declines a harmless message, the API retries it on another model | Set `SANTA_LLM_REFUSAL_FALLBACK=false` to disable |

## Safety design

- **Authority.** The phone decides whether an action is allowed. A compromised or confused backend still cannot act, because approval and execution are on the device.
- **Untrusted content.** From P3, text from screens, notifications, pages and tool results travels in separate `untrusted_content` fields, never inside `user_text`. The backend passes it to Claude as tool results, not instructions. See [PROTOCOL.md](PROTOCOL.md).
- **Logs** hold ids, lengths, codes and timings. They never hold message text, tokens or pairing codes, and tests check this. Claude's own error detail is logged on failures.

## Dependencies

Versions live in `android/gradle/libs.versions.toml`, `backend/pyproject.toml` and `backend/uv.lock`. All were confirmed to exist in Google Maven, Maven Central or PyPI on 2026-12-17.

Android libraries are the newest found that accept **compileSdk 35**, judged by the `minCompileSdk` inside each AAR. The first newer ones seen to need 36 or 37 are core 1.17, activity 1.11, lifecycle 2.11, hilt-navigation 1.4 and okhttp-android 5.5. Upgrade those together with the SDK.

| | Version | | Version |
|---|---|---|---|
| Android Gradle Plugin | 8.13.2 | FastAPI | 0.168.1 |
| Gradle | 8.14.9 | Uvicorn | 0.58.0 |
| Kotlin / KSP | 2.2.21 / 2.2.21-2.0.5 | Pydantic | 2.14.4 |
| | | httpx | 0.29.0 |
| Compose BOM | 2025.12.01 | pydantic-settings | 2.16.4 |
| Hilt | 2.57.2 | anthropic | 2.22.0 |
| OkHttp | 5.3.2 | PyJWT | 2.15.1 |
| Coroutines / Serialization | 1.10.2 / 1.9.0 | pytest / ruff / mypy | 9.2.0 / 0.17.7 / 2.5.0 |

## Android 15 notes

| Area | Rule | Where it matters |
|---|---|---|
| Edge-to-edge | Enforced at targetSdk 35 | Done in P1 with `enableEdgeToEdge` and inset padding |
| Play target level | Since 31 Aug 2026, new apps and updates must target **API 36** | Blocks Play release at targetSdk 35. Sideloading is unaffected. Planned for P8 |
| Microphone | A foreground service needs type `microphone` and its permission, and cannot start from the background | P2 |
| Exact alarms | `SCHEDULE_EXACT_ALARM` is denied by default on new installs and needs a settings visit. `USE_EXACT_ALARM` is automatic, but Play limits it to apps such as alarm clocks and calendars | P3. Try the system clock app's `ACTION_SET_ALARM` first, which needs neither |
| Notifications | `POST_NOTIFICATIONS` is a runtime permission from Android 13 | P3 |

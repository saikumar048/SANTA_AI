# Protocol v1

The wire format between the Android app and the backend. The source of truth is `backend/santa/protocol.py`, mirrored by `android/core/network/.../Protocol.kt`. Tests on both sides check `contract/`, so a change to one side alone fails.

## REST

| Route | Auth | Purpose |
|---|---|---|
| `GET /health` | none | Process status and whether an API key is set for the chosen provider. It does not call the LLM |
| `POST /v1/auth/device` | pairing code or refresh token | Get tokens |
| `GET /v1/config` | access token | Protocol version, limits, languages. The app does not use it yet |

```jsonc
// Pair (once)
{"grant": "register", "device_id": "<uuid>", "pairing_code": "<SANTA_PAIRING_CODE>"}
// Refresh
{"grant": "refresh", "refresh_token": "<jwt>"}
// Both return
{"access_token": "<jwt>", "refresh_token": "<jwt>", "expires_in": 900}
```

`401` means the code or token is wrong. `429` means five wrong codes within a minute, from anyone. Access tokens last 15 minutes and refresh tokens 30 days. Each refresh returns a new refresh token, so a phone used monthly stays paired. `device_id` is a random UUID, not a hardware identifier.

## WebSocket `/v1/ws`

Send `Authorization: Bearer <access token>` on the handshake. A token in the URL is ignored, because URLs end up in logs. A bad token gets HTTP `401` instead of an upgrade. If the token expires while connected, the next message gets `auth_expired` and close code `4401`. The app then refreshes and reconnects.

### Envelope

```json
{
  "protocol_version": "1",
  "message_id": "0e9d2c53-7d0e-4c39-8a39-0f4f8ae1b001",
  "session_id": "5b0f6c1e-3f0a-4a53-9a53-0c2f0f0b7a11",
  "type": "user_text",
  "timestamp": "2026-01-02T03:04:05.678Z",
  "payload": {}
}
```

`session_id` is chosen by the app, one per app process, and belongs to the device that used it. The server rejects unknown fields. The app ignores them, so the server can add fields first. Anything that changes meaning needs a new `protocol_version`.

**Compatibility.** Phase 2 added one message and two optional fields, so the version is still `1`. A Phase 1 app works with a Phase 2 server: it ignores `language_info` and `reply_language`, and `reply_script` defaults to `match`. The reverse does not: a Phase 1 server rejects `reply_script` as an unknown field. **Update the server before the app.**

### Messages

| Type | Direction | Payload |
|---|---|---|
| `user_text` | app → server | `text`, `language_preference` (`auto`, `en`, `te`, `hi`, `ta`, `kn`, `ml`), `prior_turns`, `reply_script` (`match` or `native`, default `match`) |
| `language_info` | server → app | `reply_to`, `language` (`en`, `te`, `hi`, `ta`, `kn`, `ml`, `und`), `script` (ISO 15924: `Latn`, `Telu`, `Deva`, `Taml`, `Knda`, `Mlym`, `Zyyy`), `confidence` (0 to 1), `code_mixed` |
| `assistant_text_delta` | server → app | `reply_to`, `index` (from 0), `text` |
| `assistant_done` | server → app | `reply_to`, `text` (the whole reply), `stop_reason` (`complete`, `truncated`), `context_reset`, `reply_language` (BCP 47, or null) |
| `error` | server → app | `reply_to` (or null), `code`, `message` (fit to show the user), `retryable` |
| `ping` | app → server | none |
| `pong` | server → app | `reply_to` |

Every accepted `user_text` ends in exactly one `assistant_done` or `error`, unless the connection drops. A `language_info` about the message comes before the first delta, except when a finished reply is replayed. One turn runs at a time per session.

| Error code | Meaning |
|---|---|
| `auth_expired` | Access token expired. Refresh and reconnect |
| `unsupported_protocol_version`, `unsupported_type`, `invalid_message`, `message_too_long` | The message was not accepted |
| `busy` | A reply is still in progress |
| `llm_not_configured` | No key for the chosen provider (`ANTHROPIC_API_KEY`, `XAI_API_KEY`, `GEMINI_API_KEY` or `OPENROUTER_API_KEY`). There is never a stand-in reply |
| `llm_auth_failed`, `llm_bad_request` | The provider rejected the key or the request settings. OpenRouter also uses `llm_bad_request` for no credit, a spending limit, a blocked request or an unknown model; the message says which |
| `llm_rate_limited`, `llm_unavailable` | Temporary. When the provider is busy (HTTP 429 or 503), the server has already tried three times, 1 to 2.5 s apart, before any text was shown. Also sent if the provider is silent for 90 s |
| `llm_refused` | Claude declined to answer (Anthropic only) |
| `internal` | Server bug. See its log |

### Languages

Voice adds no audio to the protocol. The phone turns speech into text, and the server cannot tell a spoken message from a typed one.

- `language_info` is the server's guess about the user's message. It is a heuristic in `santa/language/`, not a model call. `und` means it could not tell.
- `reply_language` tells the phone which voice to use. It comes from the reply's own text: `te` for Telugu script, `te-Latn` for Telugu in Latin letters.
- `reply_script: "native"` asks for Indian scripts even when the user types in Latin letters. Voices read romanized text badly, so this sounds better, but it no longer mirrors how the user writes. That is why it is a setting, off by default.

### Heartbeat, reconnect and resume

- The app pings every 20 s. No pong within 10 s means the connection is dead.
- It reconnects after 1, 2, 4 … 30 s (less up to 20% jitter), and at once when the network returns or the user taps **Retry now**. An expired token is refreshed without a delay.
- It connects only while the app is on screen.
- After reconnecting, it resends an unanswered `user_text` with **the same `message_id`**. The server replays a finished reply from memory, or starts an unfinished one again at `index` 0. If the old connection is still streaming it, the new one takes over.
- `prior_turns` is how many finished turns the app believes the session has. If the server remembers fewer, because it restarted, it sets `context_reset` and the app tells the user.

```mermaid
sequenceDiagram
  participant A as App
  participant S as Backend
  participant C as Claude
  A->>S: user_text (id 1)
  S->>C: stream
  S-->>A: assistant_text_delta (index 0)
  Note over A,S: connection drops
  S->>C: cancel
  A->>S: reconnect, user_text (id 1 again)
  S->>C: stream
  S-->>A: assistant_text_delta (index 0…n)
  S-->>A: assistant_done
```

## Reserved for later phases

Not implemented: sending one returns `unsupported_type`. This is the intended design, to be finalized in the phase shown.

| Type | Direction | Phase | Intent |
|---|---|---|---|
| `tool_call` | server → app | P3 | `call_id`, `tool`, `arguments`, `risk`. A request, never a command |
| `approval_request`, `approval_response` | both | P3 | What the user was shown and what they chose. Bound to one `call_id` and its exact arguments, used once, and expiring |
| `tool_result` | app → server | P3 | `status` (`succeeded`, `failed`, `denied`, `unverified`), `verified`, `untrusted_content` |
| `memory_proposal` | server → app | P4 | A fact to remember, saved only if the user accepts |

**Untrusted content.** Text the user did not write travels only as `untrusted_content: [{"source": "notification", "origin": "com.example.app", "text": "…"}]`. It is data: it is never merged into `user_text`, never authorizes anything, and any action it leads to needs fresh approval.

## Reaching the backend in development

| Phone | Backend command | URL in the app |
|---|---|---|
| Emulator | default | `http://10.0.2.2:8000` |
| USB phone (recommended) | default, plus `adb reverse tcp:8000 tcp:8000` | `http://127.0.0.1:8000` |
| Same Wi-Fi | add `--host 0.0.0.0` | `http://<computer's LAN IP>:8000` |
| Anywhere | behind an HTTPS proxy or tunnel | `https://…` |

Over plain Wi-Fi, others on the network could read the traffic, tokens included, so prefer USB. Plain `http` works only in debug builds, through `android/app/src/debug/res/xml/network_security_config.xml`. Release builds refuse it, both there and in the Settings screen.

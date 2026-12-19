# Roadmap

Each phase starts only when you approve it, and ends with a report of what was and was not verified. A feature that is not finished is disabled and labelled in the app.

## P1 Foundation
- **Scope:** Android project, chat UI, settings, pairing, backend, streamed text chat over WebSocket.
- **Deliverables:** Installable debug app, backend, protocol with contract tests, docs.
- **Acceptance:** English and Telugu messages get streamed replies in the same language. Stopping the backend shows a clear status, and it recovers by itself. No secrets in the repo. All tests pass.
- **Risks:** 8 GB of RAM for builds and emulator. Library versions held back by compileSdk 35.

## P2 Voice (built; needs a test on a real phone)
- **Scope:** `SpeechRecognizer`, `TextToSpeech`, detection of installed locales, language and script detection, code-mixed input. Translating the app's own text was left out of the agreed scope and is not done.
- **Deliverables:** Push-to-talk with a visible indicator, spoken replies, language-pack prompts, `language_info`.
- **Acceptance:** A voice round trip in each language the test phone supports. A missing voice pack is explained, not silent. The microphone is off outside a session, confirmed with `dumpsys`.
- **Risks:** Recognition quality for Telugu, Kannada, Malayalam and code-mixed speech varies by phone and may need a cloud service. Emulators are poor for audio, so a **real phone is needed**.

## P3 Safe device tools
- **Scope:** Open apps, alarms, reminders. Tool registry, risk levels, approval UI, verification.
- **Deliverables:** `tool_call`, `tool_result` and approval messages, `:feature:tools`, an on-device action log.
- **Acceptance:** "naaku alarm set cheyyi at 6 AM" sets a verified alarm after approval. Denied, failed and unverifiable actions are each reported as such. Replayed or altered approvals are rejected. Injection tests pass.
- **Risks:** Exact-alarm permission is denied by default. Some clock apps ignore parts of `ACTION_SET_ALARM`. Package visibility limits which apps can be listed.

## P4 Memory
- **Scope:** Encrypted on-device memory, consent, viewer and editor.
- **Deliverables:** Room with a Keystore-held key, `memory_proposal`, `:feature:memory`, export and delete-all. Refresh token moved under the same key.
- **Acceptance:** Nothing is stored without a tap. Deleted facts stop affecting replies. The database is unreadable when copied off the phone.
- **Risks:** Sensitive facts in proposals. Choosing an encryption library that is still maintained.

## P5 Notifications and screen
- **Scope:** `NotificationListenerService`, screenshots through `MediaProjection` with consent each time.
- **Deliverables:** Per-app allow list, summaries, one-shot "look at my screen".
- **Acceptance:** Only allowed apps are read. One-time codes are filtered out before anything leaves the phone. Instructions hidden in notifications or screenshots cause no action.
- **Risks:** The largest privacy and prompt-injection surface in the product. Play policy review.

## P6 Planning
- **Scope:** Multi-step tasks with the orchestrator.
- **Deliverables:** Visible plan, progress, cancel, recovery after a failed step.
- **Acceptance:** A three-step task completes with approval at each sensitive step. Cancel stops at once. A failed step is reported and never skipped silently.
- **Risks:** Cost, latency, and users approving without reading.

## P7 Offline and proactive
- **Scope:** Offline alarms and app opening, stored conversations if you opt in, suggestions you turn on.
- **Deliverables:** On-device command matcher, quiet hours, a switch for each suggestion type.
- **Acceptance:** Listed commands work in airplane mode with the same approvals. Nothing proactive happens by default.
- **Risks:** Matching six languages offline. Battery use.

## P8 Hardening
- **Scope:** Security and Play policy review, performance, signed release build.
- **Deliverables:** R8 and signing, a deployed TLS backend with a database and per-device revocation, privacy policy, Data safety form.
- **Acceptance:** Security review findings are closed. The release build passes the full test plan on real phones.
- **Risks:** **Google Play has required targetSdk 36 for new apps and updates since 31 August 2026**, and this project targets 35 as specified. Move compileSdk, targetSdk and the held-back libraries to 36 before any Play release. Doing that earlier is cheaper.

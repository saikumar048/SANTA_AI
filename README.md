# SANTA

Smart Autonomous Neural Technology Assistant: a multilingual personal assistant for Android, with a Python backend that talks to Claude (Anthropic), Grok (xAI), Gemini (Google) or any model on OpenRouter, whichever you choose.

**Phase 1 of 8.** You can chat by text in English, Telugu, Hindi, Tamil, Kannada, Malayalam or a mix, and replies stream in. Voice, device actions, memory and notifications are **not implemented**. See the [roadmap](docs/ROADMAP.md), [architecture](docs/ARCHITECTURE.md) and [protocol](docs/PROTOCOL.md).

## 1. Start the backend

Needs [uv](https://docs.astral.sh/uv/) and an API key for Anthropic, xAI, Google Gemini or OpenRouter.

```bash
cd backend
uv sync
cp .env.example .env
```

Edit `.env`: set `SANTA_LLM_PROVIDER` (`anthropic`, `xai`, `gemini` or `openrouter`), `SANTA_LLM_MODEL` and that provider's key (`ANTHROPIC_API_KEY`, `XAI_API_KEY`, `GEMINI_API_KEY` or `OPENROUTER_API_KEY`), then generate `SANTA_JWT_SECRET` and `SANTA_PAIRING_CODE` with the commands shown in the file.

```bash
uv run uvicorn --factory santa.main:create_app --port 8000
curl http://127.0.0.1:8000/health      # in another terminal
```

The first log line, `server_started`, names the provider and model in use. `"llm_configured": true` in `/health` means a key is set, not that the provider accepts it.

## 2. Build and install the app

Needs JDK 17 and the Android SDK (platform 35, build-tools 35.0.0). On macOS:

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
cd android
echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties
./gradlew assembleDebug
```

Connect an Android phone (9 or newer) with USB debugging on, then:

```bash
adb devices                            # your phone should be listed as "device"
adb reverse tcp:8000 tcp:8000          # lets the phone reach the backend over USB
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## 3. Pair

In the app, tap **Pair**. Enter the URL and your `SANTA_PAIRING_CODE`:

- USB phone: `http://127.0.0.1:8000`
- Emulator: `http://10.0.2.2:8000`

Go back. The status shows **Connected** and you can type. For Wi-Fi and HTTPS, see [PROTOCOL.md](docs/PROTOCOL.md#reaching-the-backend-in-development).

## Tests

```bash
cd backend && uv run ruff check . && uv run mypy && uv run pytest
cd android && ./gradlew testDebugUnitTest :domain:test :core:network:test lintDebug
```

These use a fake LLM or stubbed HTTP. To make one real, billed call to the provider set in `.env`: `SANTA_LIVE_TEST=1 uv run pytest -m live -s`.

## Problems

| You see | Do this |
|---|---|
| "Can't reach the server" | Check the backend is running. On USB, run `adb reverse` again after reconnecting the cable |
| "The SANTA server has no … API key" | Set the key the message names in `backend/.env` and restart the backend |
| "The server no longer accepts this phone" | `SANTA_JWT_SECRET` changed or the phone was away over 30 days. Pair again |
| Backend stops with a validation error | `.env` lacks `SANTA_LLM_MODEL`, `SANTA_JWT_SECRET` (32+ characters) or `SANTA_PAIRING_CODE` (8+), or the model or effort does not fit `SANTA_LLM_PROVIDER` |

# <img src="docs/icon.svg" width="40" height="40" align="absmiddle" alt=""> Joyride (Gemini fork)

A provider-agnostic Android fork of [fundotinc/joyride](https://github.com/fundotinc/joyride).
The OpenAI Skydive login and QuickJS wire runtime are replaced by a Kotlin provider layer. The first implemented
provider is **Gemini Live Interactions over WebRTC (`v1beta`)**, with native RTP screen/microphone tracks and JSON
events on the `"events"` DataChannel.

Requires an ARM64 phone running **Android 13 or later** and a Gemini API key with Live Interactions access.
The key is stored only on the device, encrypted with AndroidKeyStore (never hard-coded in the APK).

Based on Joyride by [fun.inc](https://fun.inc/) (MIT). Not affiliated with OpenAI or Google.

## How to use

1. Build or install the APK (see **Develop**).
2. Open Joyride and enter your Gemini API key in **Connect Gemini**. Choose `gemini-live-1` (or `gemini-live-duplex-1`).
3. Tap **Enable app access**, then turn on **Joyride Controls** in Android's Accessibility settings.
4. Tap **Start**.

On Samsung Galaxy, go to **Accessibility → Installed apps → Joyride Controls** and turn on the top switch.

To launch from Quick Settings, open the **•••** menu, choose **Add to Quick Settings**, and confirm. Tap the Joyride tile to start a session. When it shows **Active**, tap it again to stop sharing.

To add a home screen widget, open the **•••** menu and choose **Add Widget to Home**. Tap Joy in the widget to start a session. The widget stays empty until the session ends and Joy returns.

During a session, Joyride shares your screen and microphone audio with the selected Gemini interaction and can act on
the focused app through Android Accessibility. Return to Joyride and tap **Stop** to end sharing. Sessions end
automatically after 10 minutes.

### Text commands

You can also drive a session with text instead of speech:

- On the Home screen, type into the field under **Start** and press **보내기** (or the keyboard send action). If no
  session is active it starts one and sends the text as the first command; if a session is active it sends into it.
- While a session is active, tap the floating **텍스트 명령** pill at the bottom-right (draggable) to open a compact
  command sheet anywhere. It returns to the app underneath after sending.

Text turns use the provider's native text path (`input` on Gemini Live Interactions WebRTC, `clientContent` on
`gemini-4-live`, `conversation.item.create` + `response.create` on Qwen/OpenRouter). For `gemini-live-1`, the default
`thinking_level` is `minimal` so tool calls fire without long background narration loops.

## Architecture

- `kernel/service/src/inc/fun/joyride/provider/` — provider-neutral types, capability model, 10 mobile tools and
  `ProviderConfigStore` (AndroidKeyStore AES-GCM).
- `provider/gemini/GeminiInteractionsAuth.kt` — `POST /v1beta/interactions`, `auth_tokens`, and `:webrtc` SDP exchange.
- `provider/gemini/GeminiLiveWebRtcSession.kt` — Gemini Live Interactions WebRTC (`gemini-live-1`,
  `gemini-live-duplex-1`): 1 FPS screen video track, microphone track, remote audio playback, `"events"` DataChannel.
- `provider/gemini/GeminiBidiWsSession.kt` — `gemini-4-live` over `BidiGenerateContent` WebSocket (16 kHz PCM in,
  24 kHz PCM out, 1 FPS JPEG up to 1280 px, `toolResponse`).
- `provider/openai/OpenAIRealtimeWsSession.kt` — Qwen3.8-Omni-Flash-Realtime (DashScope intl, nested function tools,
  `input_image_buffer.append`) and OpenRouter Realtime alpha (flat OpenAI Realtime tools).
- `provider/transport/PcmAudioIo.kt`, `JpegFrameCapturer.kt` — WebSocket-provider audio and 1 FPS JPEG screen capture.
- `skydive/SessionManager.kt` + `ActionExecutor.kt` — provider selection, serialized tool calls (`tap`, `swipe`,
  `type_text`, `press_key`, `open_app`, `list_apps`, `draw_ink`, `clear_ink`, `announce`, `get_ui_tree`) and UI-tree context
  injection when vision is turned off.
- `skydive/SkydiveForeground.kt` — foreground service, 10-minute timer, overlays, gesture/editor dispatch,
  generation (`input_window`) freshness checks and provider session lifecycle.
- Removed: ChatGPT OAuth (`ChatLogin`, `ChatCredentials`, `SignInService`), QuickJS (`SkydiveCalls` and
  `kernel/runtime/skydive/*.mjs`), OpenAI signaling (`SkydiveSignaling`, `SkydivePeer`).

## Providers

| Provider | Model examples | Transport | Status |
| --- | --- | --- | --- |
| Gemini | `gemini-live-1`, `gemini-live-duplex-1` | Live Interactions WebRTC (`:webrtc` + `events` DataChannel) | Implemented |
| Gemini | `gemini-4-live` | `BidiGenerateContent` WebSocket | Implemented |
| Qwen (Alibaba Model Studio intl) | `qwen3.8-omni-flash-realtime` | Realtime WebSocket | Implemented |
| OpenRouter | model slug | Realtime alpha WebSocket | Implemented |
| Local Sico-GUI / HTTP turn-based | — | `HTTP_TURN` | Not implemented yet |

Turning **화면 비전 전송** off skips image uploads and sends the accessibility UI tree as text context instead, which
also makes audio/tool-only models usable.

## Develop

Use JDK 21, Android SDK 37, Build Tools 37.0.0 or 36.0.0, and Node 24+. Set `JAVA_HOME` and `ANDROID_HOME`.

For a debug build, run `./gradlew assembleDebug` and install `app/build/outputs/apk/debug/app-debug.apk`.
Look for **Joyride Dev** and **Joyride Controls (Dev)** when testing alongside the release app.

```sh
./gradlew testDebugUnitTest lintRelease
node --test tests/*.test.mjs
./gradlew connectedDebugAndroidTest  # Set ANDROID_SERIAL first
```

The device benchmark in [docs/benchmark.md](docs/benchmark.md) runs locally without an account.

## Release

Bump `versionCode` and `versionName` in `app/build.gradle.kts`. Point `SKYDROID_KEY_DIR` (default `~/.local/share/skydroid`) at the original `release.p12` (alias `skydroid`) and its one-line `password` file.

Run `./scripts/release.sh` to test, sign, and verify. Attach `joyride.apk` and `joyride.apk.sha256` from `app/build/outputs/apk/release/` to a private GitHub Release.

---

[MIT License](LICENSE). Original Joyride made by [fun.inc](https://fun.inc/). Fork maintained by [BoBeenLee](https://github.com/BoBeenLee). Not affiliated with OpenAI.

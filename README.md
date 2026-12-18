# <img src="docs/icon.svg" width="40" height="40" align="absmiddle" alt=""> WaveGuard

AI screen and voice control for stock Android (powered by the Skydive protocol).

Install the APK on an ARM64 phone running Android 13 or later.

## How to use

1. Unpack/install WaveGuard.
2. Sign in with ChatGPT.
3. Tap **Enable app access**, then turn on [**WaveGuard Controls**](docs/controls.jpg) in Android’s Accessibility settings.
4. Tap **Start**.

To launch from Quick Settings, open the **•••** menu, choose **Add to Quick Settings**, and confirm. Tap the WaveGuard tile to start a session. When it shows **Active**, tap it again to stop sharing.

To add a home screen widget, open the **•••** menu and choose [**Add Widget to Home**](docs/widget.png). Tap WaveGuard in the widget to start a session. The widget stays empty until the session ends and WaveGuard returns.

During a session, WaveGuard shares your screen and microphone audio with OpenAI. Return to WaveGuard and tap **Stop** to end sharing. Sessions end automatically after 10 minutes.

## Develop

Use JDK 21, Android SDK 37, Build Tools 37.0.0 or 36.0.0, and Node 24+. Set `JAVA_HOME` and `ANDROID_HOME`.

For a debug build, run `./gradlew assembleDebug` and install `app/build/outputs/apk/debug/app-debug.apk`.

```sh
./gradlew testDebugUnitTest lintRelease
node --test tests/*.test.mjs
./gradlew connectedDebugAndroidTest  # Set ANDROID_SERIAL first
```

The [device benchmark](docs/benchmark.md) runs locally without a ChatGPT account.

## Release

Bump `versionCode` and `versionName` in `app/build.gradle.kts`. Point `WAVEGUARD_KEY_DIR` (default `~/.local/share/waveguard`) at `release.p12` (alias `waveguard`) and its one-line `password` file.

Run `./scripts/release.sh` to test, sign, and verify. Attach `waveguard.apk` and `waveguard.apk.sha256` from `app/build/outputs/apk/release/`.

---

[MIT License](LICENSE). Not affiliated with OpenAI.

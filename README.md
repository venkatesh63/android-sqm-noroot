# ACT CAKE On-Device Shaper (Windows 11 & Android)

Native on-device traffic shapers implementing per-flow DRR + CoDel (`rtt 100ms`), `18`-byte IPoE overhead, and `95%–97%` rate pacing directly on Windows 11 and Android without needing an OpenWrt router.

## Build via GitHub Actions

1. Extract this ZIP and push all folders (`windows/`, `android_go/`, `android_app/`, `.github/`) to the `main` branch of your GitHub repository.
2. Open the **Actions** tab and wait for **Build Windows 11 Shaper** and **Build Android APK** to finish.
3. Download both artifacts from the workflow run:
   - **Windows 11:** Extract `act-cake-shaper-windows11-x64` and run `ActCakeWindows.exe` as Administrator (keep `cake_engine.dll`, `WinDivert.dll`, and `WinDivert64.sys` in the same folder).
   - **Android:** Install `app-release.apk`, enter your provisioned ACT speeds, and tap **Start Shaping**.

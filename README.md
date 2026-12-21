# ACT OpenWrt + CAKE Manager (Windows & Android)

Cross-platform Flutter SSH controller pre-configured for ACT Fibernet on OpenWrt with SQM CAKE:

- **Shaper limits:** 95%–97% of provisioned upload/download speed (defaults to 96%)
- **Queue discipline:** `cake` with `piece_of_cake.qos`
- **Advanced options:** `nat rtt 100ms`, overhead `18` (IPoE), plus quick chips for `26` (PPPoE) and `44` (safe default)
- **Flow offloading:** Forces both Software (`flow_offloading=0`) and Hardware (`flow_offloading_hw=0`) flow offloading OFF

## How to Build in GitHub Actions

1. Extract this ZIP archive.
2. Upload all extracted contents (`app_src/`, `.github/`, `README.md`, `.gitignore`) to your GitHub repository on the `main` branch.
   - Verify that `.github/workflows/build-apps.yml` appears in your repository (some file managers hide dot-folders when selecting files).
3. Open the **Actions** tab in GitHub. Both **Build Android APK** and **Build Windows EXE Bundle** will start automatically (or click **Run workflow** manually).
4. Once complete, scroll to **Artifacts** on the workflow run page:
   - **Android:** Download `app-release.apk` and install on Android.
   - **Windows:** Download `act-cake-manager-windows-x64`, extract it, and run `act_cake_manager.exe` (keep the DLLs and `data` folder beside the `.exe`).

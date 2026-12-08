# Android SQM / AQM (No-Root Edition)

Userspace FQ-CoDel & CAKE-style traffic shaper for **non-rooted** Android devices using Android's built-in `VpnService`.

## Features
- **No Root Required**: Runs locally via Android's `VpnService` (no external VPN server, all traffic stays on your device).
- **Per-Flow Fair Queuing (DRR)**: 5-tuple flow isolation with sparse-flow priority so gaming/VoIP/DNS packets jump ahead of bulk downloads.
- **CoDel AQM (RFC 8289)**: Monitors per-flow queue sojourn time (`target = 5ms`, `interval = 100ms`) and drops excess packets to fight bufferbloat.
- **Token Bucket Shaper + Overhead**: Shapes download and upload bandwidth with link-layer overhead accounting (default 44 bytes).

## How to Build the APK on GitHub (Free, ~2 Minutes)
1. Unzip `AndroidSQM-NoRoot-Project.zip`.
2. Create a new repository on [GitHub](https://github.com/new).
3. Upload all extracted files and folders (including `.github/workflows/build-apk.yml`).
4. Open the **Actions** tab and wait for **Build Android SQM No-Root APK** to finish.
5. Download **`AndroidSQM-NoRoot-debug-apk`** from **Artifacts** to get `app-debug.apk`.

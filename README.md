# AndroidSQM (No-Root FQ-CoDel Bufferbloat Shaper)

On-device **FQ-CoDel (RFC 8290) + Interactive Priority + Deficit Token Bucket** Smart Queue Management for Android 8.0+ without root access, powered by Android's local `VpnService`.

## How It Works (100% Local — No External VPN Server)
- Uses Android's `VpnService` TUN interface to intercept device traffic locally on your phone.
- Separates flows into **1,024 FQ-CoDel buckets** with a **sparse/interactive priority lane** so latency-sensitive game packets (e.g., *Clash Royale* UDP/TCP, DNS, VoIP) never wait behind background downloads, Play Store updates, or video streams.
- Shapes both **Download (Ingress)** and **Upload (Egress)** bandwidth with live rate tuning and a 30-second rolling throughput graph.

## Build APK on GitHub Actions
1. Push all files from this repository to GitHub (`main` branch).
2. Open the **Actions** tab and run **Build AndroidSQM (.apk)**.
3. Download the **`AndroidSQM-no-root-apk`** artifact and install `AndroidSQM-no-root.apk` on your Android phone.

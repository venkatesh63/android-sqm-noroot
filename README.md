# AndroidSQM v2.0 (No-Root FQ-CoDel Bufferbloat Shaper)

On-device **FQ-CoDel (RFC 8290) + Interactive/Game Priority + Flow-Controlled TCP/UDP Engine** for Android 8.0+ without root access, powered by Android's local `VpnService`.

## What Was Fixed in v2.0
- **Reliable Flow-Controlled TCP Engine:** Never drops in-flight TCP stream bytes; uses RFC-compliant receive-window tracking, `OP_READ`/`OP_WRITE` backpressure, half-close `FIN` support, and retransmission so Chrome, YouTube, Play Store, Private DNS, and games stay fast and never stall.
- **Full-Size UDP Buffer (64 KB):** Prevents truncation of QUIC (HTTP/3) and large DNS packets.
- **IPv6 & Carrier Compatibility:** Calls `allowFamily(AF_INET6)` and `setMetered(false)` and inherits your Wi-Fi/carrier DNS servers by default so IPv6-primary networks (e.g., Jio/Airtel 5G) never lose internet.
- **Lock-Free Selector Queue:** Eliminates `Selector` thread deadlocks and stalls.

## Build APK on GitHub Actions
1. Replace your repo files with the contents of this archive and push to `main`.
2. Open the **Actions** tab and wait for **Build AndroidSQM (.apk)** to finish.
3. Download **`AndroidSQM-no-root-apk`**, unzip, and install `app-debug.apk`.

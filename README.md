# CFClean

A native Android app for finding **clean Cloudflare IPs** and connecting through a
**built-in proxy/VPN** — no Python, no external VPN client, no bundled `libv2ray`.

CFClean scans Cloudflare IPv4/IPv6 ranges, measures ping, jitter, latency, upload and
download, enriches passing IPs with GeoIP data, ranks and saves the best results, and
reports them to a Cloudflare Worker / D1 backend. It also ships a NekoBox/v2rayNG-style
proxy list that can fetch subscriptions and tunnel traffic through VLESS, Shadowsocks,
HTTP(S) or SOCKS5 using a lightweight native `VpnService`.

> Built with Kotlin + Jetpack Compose. minSdk 29, targetSdk 34. Release APK stays under **5 MB**.

---

## Features

### Scanning
- IPv4 and IPv6 scanning with three strategies: **Random**, **Full** and **Balanced**.
- Choose which metrics to run: **Ping**, **Jitter/Latency**, **Upload**, **Download**.
  - Ping and jitter run concurrently.
  - Speed tests (upload/download) run sequentially.
- Configurable thresholds (max ping/jitter/latency, minimum upload/download).
- Optional inclusion/exclusion ranges.

### GeoIP enrichment & community averages
- Scan cards show IP performance without labeling the Cloudflare Anycast PoP as the tester's city.
- Each report is categorized by the tester's detected city and ISP/organization.
- Raw collection records and replay protection are stored in a Collection D1 database; pre-aggregated IP-by-city and IP-by-organization averages are stored in a separate Fetch D1 database.
- Daily, weekly, monthly, and all-time views use incremental per-metric averages for fast reads.
- GeoIP lets you filter by city and organization together and compare both category averages.
- Performance filters default to: ping ≤ 200, jitter ≤ 100, latency ≤ 500, upload ≥ 0.2, download ≥ 2.

### Saved IPs
- Persists results across scans and updates each IP **in place** with its latest result.
- Preserves your ordering.
- **Fast Test** re-tests only the saved IPs and updates them in place.
- Top 20 ranked by per-metric rank sum.
- **All-Time Statistics** card: tap to load its averages into the search defaults.

### Proxy / VPN
- NekoBox/v2rayNG-style **Proxy** tab.
- Tap the connected bottom bar to refresh proxy ping, URL check, and egress city; tap it again to refresh speed.
- Fetch configs from a subscription URL (Base64 or plain-text lists).
- Supported protocols: **VLESS** (WebSocket/TLS), **Shadowsocks**, **HTTP(S)**, **SOCKS5**.
- Add configs from **clipboard**, paste a single **URI**, or import from a subscription.
- **Subscription groups**: create named groups in the menu, filter the list per group,
  and re-fetch into only the active group.
- **Edit** any config (name, server, port, UUID/password, SNI, WS path) — the URI is rebuilt on save.
- **Per-config tests** shown in a results row under the link:
  - **Ping** — TCP connect latency.
  - **URL** — TLS handshake latency (SNI aware).
  - **Speed** — download throughput (Mbps).
- **Test All** runs ping + URL concurrently, then speed tests across all visible configs.
- Select a config and **Connect** — Android asks for VPN permission once; status, server
  and ping are shown live.

### Settings & more
- Hamburger navigation drawer with subscription groups and app settings.
- **Theme**: System default / Light / Dark, applied instantly.
- **About** and **Help** dialogs.
- **BPB Worker deployment**: deploy a VLESS/Shadowsocks Worker to your own Cloudflare
  account from inside the app, and start the native VPN with the generated config.
- Result integrity: every report is signed with **HMAC-SHA256** (values + timestamp +
  nonce) and verified by the Worker, which also rejects replays.

---

## Getting the APK

Releases are published by GitHub Actions on every push to `main`.
Download the latest `CFClean.apk` from the **Releases** page.

The release build uses R8 (`isMinifyEnabled` + `isShrinkResources`) and currently
produces an APK around **3.5 MB**.

---

## Build locally

Requirements:
- JDK 17
- Android SDK with platform 34

```powershell
$env:JAVA_HOME = "C:\path\to\jdk-17"
$env:ANDROID_HOME = "C:\path\to\android-sdk"
$env:APP_SIGNING_SECRET = "your-shared-secret"

cd android_app
./gradlew :app:assembleRelease
```

Output: `android_app/app/build/outputs/apk/release/app-release.apk`.

`APP_SIGNING_SECRET` is compiled into the app and **must match** the Worker secret.
If it is not set, the app embeds a placeholder and the Worker will reject all reports.

---

## Backend (Worker + D1)

The app talks to a Cloudflare Worker backed by D1. These deployment files are **not**
committed to the repository and are deployed manually:

- `worker.js` — API endpoints (`/report`, `/cities`, `/organizations`, `/results`, `/health`),
  HMAC verification and replay protection.
- `schema.sql` — D1 tables (including signature/replay and unique city/organization tables).
- `wrangler.toml` — Worker + D1 binding configuration.

Typical deployment:

```bash
wrangler d1 execute <db_name> --remote --file=./schema.sql
wrangler secret put APP_SIGNING_SECRET
wrangler deploy
```

Set the same secret in GitHub as `APP_SIGNING_SECRET` so release APKs are signed with it.
The Worker base URL used by the app lives in
`android_app/app/src/main/java/com/example/cfclean/engine/CloudflareDataReporter.kt`.

---

## Project structure

```
android_app/
  app/src/main/java/com/example/cfclean/
    MainActivity.kt            App entry point, theme, scan orchestration
    data/                      IP ranking, storage, proxy config/storage, settings
    engine/                    Scanner, GeoIP, reporting/signing, BPB deployment
    ui/                        Compose screens (Main, Proxy, drawer, dialogs)
    vpn/                       CleanVpnService, TUN packet handling, protocol clients
  app/src/main/res/            Icons, themes, strings
.github/workflows/build-apk.yml  CI build + release
ipv4.txt / ipv6.txt            Cloudflare IP ranges
```

Note: the old Python scanner (`start.py` + `requirements.txt`) has been removed; the
native Android app replaces it.

---

## Security notes

- Cloudflare API credentials are **never hardcoded**; they are entered in the app and
  stored locally.
- Results are signed per-report and per-batch with HMAC-SHA256 using a secret that is
  only present in the app build and the Worker.
- The Worker validates signatures against server receipt time and blocks replayed nonces.

---

## Disclaimer

Use this app only on networks and services you are permitted to use, and in compliance
with the terms of your providers. The proxy features are provided for personal
connectivity testing.

## License

See [LICENSE.md](LICENSE.md).

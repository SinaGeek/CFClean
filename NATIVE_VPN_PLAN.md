# PLAN: Native Minimal VPN Core (VLESS, SS, HTTP, SOCKS)

## Goal
Build a **minimal native proxy core inside Clean CF** (no v2ray/sing-box aar dependency) supporting:
- **VLESS over WebSocket/TLS**
- **Shadowsocks** (aes-128-gcm, aes-256-gcm, chacha20-poly1305)
- **HTTP/HTTPS proxy**
- **SOCKS5 proxy**

Target APK size: **remain ≤ 5 MB**.

## Architecture
1. **`CleanVpnService`** (already implemented):
   - Creates Android TUN interface (`VpnService.Builder`).
   - Packet loop reads from TUN, forwards to proxy client.
2. **Lightweight protocol clients** (pure Kotlin + OkHttp WebSocket):
   - **`VlessClient.kt`**: VLESS WebSocket handshake + framing over TLS (SNI routing to Clean IP).
   - **`ShadowsocksClient.kt`**: AEAD cipher stream (uses Android `Cipher` APIs, no libsodium needed).
   - **`HttpProxyClient.kt`**: HTTP CONNECT tunnel via OkHttp.
   - **`Socks5Client.kt`**: SOCKS5 handshake + forwarding via OkHttp.
3. **TUN packet parser** (`TunPacketHandler.kt`):
   - Reads IP packets from TUN interface.
   - Extracts TCP/UDP destination.
   - Multiplexes streams through the active proxy client.
4. **UI: Proxy list screen** (NekoBox-style):
   - Replace main tab 0 (Scanner) with proxy list.
   - Tab 0: Proxy nodes list (fetch subscription, show name/ping, select/connect).
   - Tab 1: Saved IPs (unchanged).
   - Tab 2: GeoIP + BPB Worker setup (unchanged).

## Implementation Steps

### Phase 1: Protocol Clients (Pure Kotlin, No Native Libs)
1. **`VlessClient.kt`**:
   - VLESS header: `[version: 1 byte][uuid: 16 bytes][addons length: 1 byte][addons][command: 1 byte][port: 2 bytes][address type: 1 byte][address][payload]`.
   - WebSocket transport via OkHttp over TLS.
   - SNI = Worker domain, IP = Clean IP (custom DNS override via OkHttp).
2. **`ShadowsocksClient.kt`**:
   - AEAD modes: `Cipher.getInstance("AES/GCM/NoPadding")` (Android native).
   - Salt + encrypted payload stream.
3. **`HttpProxyClient.kt`**:
   - Standard `CONNECT host:port HTTP/1.1`.
4. **`Socks5Client.kt`**:
   - Handshake: `\x05\x01\x00` → server `\x05\x00` → `CONNECT`.

### Phase 2: TUN Packet Multiplexer
5. **`TunPacketHandler.kt`**:
   - Parse IP header (IPv4/IPv6).
   - Extract TCP/UDP 5-tuple.
   - Forward to active `ProxyClient`.
   - Write responses back to TUN.

### Phase 3: UI Overhaul (Proxy List)
6. **New Tab 0: Proxy Nodes** (`ProxyListTab.kt`):
   - Subscription URL input + "Fetch" button.
   - LazyColumn of `ProxyNode` cards (name, server:port, protocol badge, ping result).
   - Long-press → delete.
   - Tap → select (highlight).
   - "Connect" FAB → start `CleanVpnService` with selected node.
7. **Connection Status**:
   - Live indicator (connecting/connected/disconnected/error).
   - Current node info + traffic stats (upload/download bytes).
8. **Ping All**:
   - Background coroutine pings all nodes, updates `pingMs` in storage.

### Phase 4: Testing & Size Verification
9. Build release APK and verify size ≤ 5 MB (R8 shrinking already enabled).
10. Test each protocol type:
    - VLESS → BPB Worker.
    - Shadowsocks → standard SS server.
    - HTTP/SOCKS → standard proxies.

## Why This Stays Under 5 MB
- **No native libs**: All crypto via Android `javax.crypto.Cipher` (already in framework).
- **No Go/Rust binaries**: Pure Kotlin + OkHttp WebSocket.
- **Minimal dependencies**: OkHttp (already used), Material3 Compose (already used).
- R8 strips all unused Compose/Material code paths.

## Estimated APK Impact
- Current size: **3.36 MB**
- Protocol clients (~50 KB Kotlin bytecode)
- TUN packet parser (~30 KB)
- New proxy UI (~40 KB)
- **Final estimate: 3.5–3.8 MB** (well under 5 MB).

## Next Steps (requires confirmation)
1. Implement `VlessClient.kt` (VLESS WebSocket over TLS with SNI routing).
2. Implement `ShadowsocksClient.kt` (AEAD cipher via Android Cipher API).
3. Implement `HttpProxyClient.kt` and `Socks5Client.kt`.
4. Build `TunPacketHandler.kt` (IP packet parser + TCP/UDP multiplexer).
5. Replace Scanner tab with Proxy List UI (subscription fetch, node list, connect button).
6. Test end-to-end: fetch subscription → select VLESS node → tap connect → verify traffic routes through Worker.

---

Confirm to proceed with Phase 1 (Protocol Clients implementation)?

// Cloudflare Worker for CFClean
// Two-database architecture:
//   - DB_COLLECT: raw scan sessions, raw ip_results, replay-protection signatures
//   - DB_FETCH:   pre-aggregated rolling averages per (ip, city, period) and
//                 (ip, org, period) across daily/weekly/monthly/total buckets,
//                 plus unique_cities and unique_organizations.
//
// Rolling update formula:
//   newAvg = (prevAvg * prevCount + newValue) / (prevCount + 1)
//
// Endpoints:
//   POST /report
//   GET  /results?period=daily|weekly|monthly|total&city=...&isp=...&limit=100
//   GET  /cities?limit=5
//   GET  /organizations?limit=5
//   GET  /health
//   WebSocket /vless: authenticated VLESS v0 over WebSocket -> outbound TCP only
//
// Proxy relay constraints:
//   - Set VLESS_UUID as a Wrangler secret before using /vless.
//   - TCP only; UDP command is rejected. Cloudflare Worker socket restrictions apply.
//   - Destination ports are limited by VLESS_ALLOWED_PORTS (default 80,443).
//   - This is an edge relay, not an unrestricted VPN/VPS. Do not use for prohibited traffic.

import { connect } from "cloudflare:sockets";

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type",
};

const JSON_HEADERS = {
  ...CORS_HEADERS,
  "Content-Type": "application/json",
};

const SEP = "\u001F";
const MAX_CLOCK_SKEW_MS = 15 * 60 * 1000;
const PERIODS = ["daily", "weekly", "monthly", "total"];
const MAX_REPORT_BYTES = 256 * 1024;
const MAX_RESULTS_PER_REPORT = 100;
const MAX_TEXT_FIELD = 128;
const MAX_WS_MESSAGE = 64 * 1024;
const MAX_ACTIVE_TUNNELS_PER_ISOLATE = 64;
const DEFAULT_ALLOWED_PORTS = new Set([80, 443]);
let activeTunnels = 0;

function normalizeValue(v) {
  if (typeof v !== "string") return "";
  const trimmed = v.trim();
  if (!trimmed || trimmed.toLowerCase() === "unknown") return "";
  return trimmed.slice(0, MAX_TEXT_FIELD);
}

function toHundredths(v) {
  const n = Number(v);
  return Number.isFinite(n) ? Math.round(n * 100) : 0;
}

function canonicalResult(r, ts) {
  return [
    String(r.ip || ""),
    String(r.city || ""),
    String(r.isp || ""),
    String(r.ping ?? ""),
    String(r.jitter ?? ""),
    String(r.latency ?? ""),
    String(toHundredths(r.upload_speed)),
    String(toHundredths(r.download_speed)),
    String(ts),
  ].join(SEP);
}

function canonicalBatch(agent, ts, nonce, sigs) {
  return [String(agent || ""), String(ts), String(nonce || ""), ...sigs].join(SEP);
}

async function hmacHex(secret, message) {
  const enc = new TextEncoder();
  const key = await crypto.subtle.importKey(
    "raw",
    enc.encode(String(secret)),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const sig = await crypto.subtle.sign("HMAC", key, enc.encode(String(message)));
  return bytesToHex(new Uint8Array(sig));
}

function timingSafeEqual(a, b) {
  const sa = String(a || "");
  const sb = String(b || "");
  if (sa.length !== sb.length || sa.length === 0) return false;
  let diff = 0;
  for (let i = 0; i < sa.length; i++) {
    diff |= sa.charCodeAt(i) ^ sb.charCodeAt(i);
  }
  return diff === 0;
}

async function getKvSetting(db, key, fallback = null) {
  if (!db) return fallback;
  try {
    await db.prepare("CREATE TABLE IF NOT EXISTS panel_settings (key TEXT PRIMARY KEY, value TEXT, updated_at INTEGER)").run();
    const row = await db.prepare("SELECT value FROM panel_settings WHERE key = ? LIMIT 1").bind(key).first();
    return row ? JSON.parse(row.value) : fallback;
  } catch (_) {
    return fallback;
  }
}

async function setKvSetting(db, key, value) {
  if (!db) return;
  try {
    await db.prepare("CREATE TABLE IF NOT EXISTS panel_settings (key TEXT PRIMARY KEY, value TEXT, updated_at INTEGER)").run();
    await db.prepare(
      `INSERT INTO panel_settings (key, value, updated_at) VALUES (?, ?, ?)
       ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at`
    ).bind(key, JSON.stringify(value), Date.now()).run();
  } catch (e) {
    console.error("setKvSetting failed:", e);
  }
}

async function panelSessionToken(env) {
  const secret = env.PANEL_PASSWORD || "";
  if (!secret) return "";
  return hmacHex(secret, "cfclean-panel-session-v1");
}

async function subToken(env) {
  const secret = env.PANEL_PASSWORD || env.VLESS_UUID || "";
  if (!secret) return "";
  return (await hmacHex(secret, "cfclean-sub-v1")).slice(0, 32);
}

function getCookie(request, name) {
  const raw = request.headers.get("Cookie") || "";
  for (const part of raw.split(";")) {
    const [k, ...rest] = part.trim().split("=");
    if (k === name) return rest.join("=");
  }
  return "";
}

function buildVlessUri(host, uuid, { addr = host, port = 443, tls = true, sni = host, path = "/vless", name = "CFClean-Edge" } = {}) {
  const security = tls ? "tls" : "none";
  const sniPart = tls ? `&sni=${encodeURIComponent(sni)}` : "";
  return `vless://${uuid}@${addr}:${port}?encryption=none&security=${security}&type=ws&host=${encodeURIComponent(sni)}${sniPart}&path=${encodeURIComponent(path)}#${encodeURIComponent(name)}`;
}

function renderPanelHtml({ configured, authenticated, error, host, uuid, subTokenVal, ports }) {
  const body = !configured
    ? `<div class="card"><p class="err">PANEL_PASSWORD or VLESS_UUID secret is not configured. Set both with <code>npx wrangler secret put</code>.</p></div>`
    : !authenticated
      ? `<div class="card" style="max-width:420px;margin:40px auto">
          <h2>Sign In</h2>
          <form method="POST" action="/panel">
            ${error ? `<p class="err">${error}</p>` : ""}
            <label>Panel Password</label>
            <input type="password" name="password" required autofocus placeholder="Enter PANEL_PASSWORD" />
            <button type="submit" style="width:100%;margin-top:14px">Unlock Panel</button>
          </form>
        </div>`
      : `<div class="tabs">
          <button class="tab active" onclick="showTab('settings',this)">Core Settings</button>
          <button class="tab" onclick="showTab('subs',this)">Subscriptions</button>
          <button class="tab" onclick="showTab('configs',this)">Generated Configs</button>
          <button class="tab" onclick="showTab('info',this)">Worker Info</button>
        </div>

        <div id="tab-settings" class="panel-sec">
          <div class="card">
            <h3>VLESS + WebSocket Settings</h3>
            <div class="grid">
              <div>
                <label>Clean IPs / Domains (one per line or comma-separated)</label>
                <textarea id="cleanIps" rows="4" placeholder="${host}">${host}</textarea>
              </div>
              <div>
                <label>Ports (comma-separated)</label>
                <input id="ports" type="text" value="443" placeholder="443,8443,2053" />
                <label>SNI / Host Header</label>
                <input id="sni" type="text" value="${host}" />
                <label>WebSocket Path</label>
                <input id="wsPath" type="text" value="/vless" readonly />
              </div>
            </div>
            <div class="row" style="margin-top:12px">
              <label class="chk"><input type="checkbox" id="tls" checked /> Enable TLS</label>
              <button type="button" onclick="saveAndGenerate()">Save &amp; Apply</button>
              <button type="button" class="sec" onclick="resetDefaults()">Reset Defaults</button>
            </div>
          </div>
        </div>

        <div id="tab-subs" class="panel-sec" style="display:none">
          <div class="card">
            <h3>Subscription Links</h3>
            <label>v2rayNG / NekoBox / CFClean (Base64 Subscription)</label>
            <div class="copy-row">
              <input id="subUrl" type="text" readonly />
              <button type="button" onclick="copyEl('subUrl')">Copy</button>
            </div>
            <label>Sing-box JSON Config</label>
            <div class="copy-row">
              <textarea id="singboxOut" rows="6" readonly></textarea>
              <button type="button" onclick="copyEl('singboxOut')">Copy</button>
            </div>
            <label>Clash Meta / Mihomo YAML</label>
            <div class="copy-row">
              <textarea id="clashOut" rows="6" readonly></textarea>
              <button type="button" onclick="copyEl('clashOut')">Copy</button>
            </div>
          </div>
        </div>

        <div id="tab-configs" class="panel-sec" style="display:none">
          <div class="card">
            <h3>Individual VLESS URIs</h3>
            <div id="uriList"></div>
          </div>
        </div>

        <div id="tab-info" class="panel-sec" style="display:none">
          <div class="card">
            <h3>Worker Capabilities &amp; Limits</h3>
            <div class="meta">
              <div><b>Protocol:</b> VLESS v0</div>
              <div><b>Transport:</b> WebSocket</div>
              <div><b>Network:</b> TCP only (UDP unsupported on Workers)</div>
              <div><b>Allowed Destination Ports:</b> ${ports.join(", ")}</div>
              <div><b>D1 Databases:</b> DB_COLLECT &amp; DB_FETCH</div>
            </div>
          </div>
        </div>

        <script>
          const HOST = ${JSON.stringify(host)};
          const UUID = ${JSON.stringify(uuid)};
          const SUB_TOKEN = ${JSON.stringify(subTokenVal)};
          function showTab(id, btn){
            document.querySelectorAll('.panel-sec').forEach(e=>e.style.display='none');
            document.querySelectorAll('.tab').forEach(e=>e.classList.remove('active'));
            document.getElementById('tab-'+id).style.display='block';
            btn.classList.add('active');
          }
          function copyEl(id){
            const el=document.getElementById(id);
            navigator.clipboard.writeText(el.value);
          }
          function loadSettings(){
            const s=JSON.parse(localStorage.getItem('cfclean_panel_cfg')||'{}');
            if(s.cleanIps) document.getElementById('cleanIps').value=s.cleanIps;
            if(s.ports) document.getElementById('ports').value=s.ports;
            if(s.sni) document.getElementById('sni').value=s.sni;
            if(typeof s.tls==='boolean') document.getElementById('tls').checked=s.tls;
          }
          function resetDefaults(){
            localStorage.removeItem('cfclean_panel_cfg');
            document.getElementById('cleanIps').value=HOST;
            document.getElementById('ports').value='443';
            document.getElementById('sni').value=HOST;
            document.getElementById('tls').checked=true;
            generateAll();
          }
          function saveAndGenerate(){
            localStorage.setItem('cfclean_panel_cfg', JSON.stringify({
              cleanIps: document.getElementById('cleanIps').value,
              ports: document.getElementById('ports').value,
              sni: document.getElementById('sni').value,
              tls: document.getElementById('tls').checked
            }));
            generateAll();
          }
          function generateAll(){
            const ips = document.getElementById('cleanIps').value.split(/[\\n,]+/).map(x=>x.trim()).filter(Boolean);
            const ports = document.getElementById('ports').value.split(',').map(x=>Number(x.trim())).filter(x=>x>0&&x<=65535);
            const sni = document.getElementById('sni').value.trim() || HOST;
            const tls = document.getElementById('tls').checked;
            const useIps = ips.length ? ips : [HOST];
            const usePorts = ports.length ? ports : [443];

            const params = new URLSearchParams({
              token: SUB_TOKEN,
              ips: useIps.join(','),
              ports: usePorts.join(','),
              tls: tls ? '1' : '0',
              sni
            });
            document.getElementById('subUrl').value = location.origin + '/sub?' + params.toString();

            const uris = [];
            const clashProxies = [];
            const singOutbounds = [];
            useIps.forEach((ip, idx)=>{
              usePorts.forEach((port)=>{
                const tag = 'CFClean-' + (idx+1) + '-' + port;
                const sec = tls ? 'tls' : 'none';
                const sniPart = tls ? '&sni=' + encodeURIComponent(sni) : '';
                const uri = 'vless://' + UUID + '@' + ip + ':' + port + '?encryption=none&security=' + sec + '&type=ws&host=' + encodeURIComponent(sni) + sniPart + '&path=%2Fvless#' + encodeURIComponent(tag);
                uris.push({tag, uri});
                clashProxies.push('  - name: ' + tag + '\\n    type: vless\\n    server: ' + ip + '\\n    port: ' + port + '\\n    uuid: ' + UUID + '\\n    tls: ' + tls + '\\n    servername: ' + sni + '\\n    network: ws\\n    ws-opts:\\n      path: /vless\\n      headers:\\n        Host: ' + sni);
                singOutbounds.push({
                  type:'vless', tag, server:ip, server_port:port, uuid:UUID,
                  tls: tls ? {enabled:true, server_name:sni} : {enabled:false},
                  transport:{type:'ws', path:'/vless', headers:{Host:sni}}
                });
              });
            });

            document.getElementById('uriList').innerHTML = uris.map((u,i)=>
              '<div style="margin-bottom:10px"><label>'+u.tag+'</label><div class="copy-row"><input id="u'+i+'" readonly value="'+u.uri+'" /><button type="button" onclick="copyEl(\\'u'+i+'\\')">Copy</button></div></div>'
            ).join('');
            document.getElementById('singboxOut').value = JSON.stringify({outbounds: singOutbounds}, null, 2);
            document.getElementById('clashOut').value = 'proxies:\\n' + clashProxies.join('\\n');
          }
          loadSettings();
          generateAll();
        </script>`;

  return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <title>CFClean Edge Panel</title>
  <style>
    *{box-sizing:border-box}
    body{font-family:system-ui,-apple-system,sans-serif;background:#0b1120;color:#e2e8f0;margin:0;padding:20px}
    .wrap{max-width:920px;margin:0 auto}
    .hdr{display:flex;justify-content:space-between;align-items:center;margin-bottom:16px}
    h1{margin:0;font-size:22px}
    h2,h3{margin:0 0 12px;font-size:17px}
    .sub{color:#94a3b8;font-size:13px}
    .tabs{display:flex;gap:8px;flex-wrap:wrap;margin-bottom:16px}
    .tab{background:#1e293b;color:#cbd5e1;border:1px solid #334155;border-radius:8px;padding:8px 14px;cursor:pointer;font-weight:600}
    .tab.active{background:#2563eb;color:#fff;border-color:#2563eb}
    .card{background:#111827;border:1px solid #1f2937;border-radius:12px;padding:18px;margin-bottom:16px}
    .grid{display:grid;grid-template-columns:1fr 1fr;gap:16px}
    @media(max-width:700px){.grid{grid-template-columns:1fr}}
    label{display:block;font-size:12px;color:#94a3b8;margin:10px 0 4px}
    input[type=text],input[type=password],textarea{width:100%;background:#0f172a;color:#f8fafc;border:1px solid #334155;border-radius:8px;padding:9px;font-family:monospace;font-size:12px}
    button{background:#2563eb;color:#fff;border:none;border-radius:8px;padding:9px 14px;cursor:pointer;font-weight:600}
    button.sec{background:#334155}
    .row{display:flex;gap:10px;align-items:center;flex-wrap:wrap}
    .copy-row{display:flex;gap:8px;align-items:flex-start}
    .chk{display:flex;align-items:center;gap:6px;margin:0;color:#e2e8f0;font-size:13px}
    .err{color:#fca5a5;background:#450a0a;padding:10px;border-radius:8px;font-size:13px}
    .meta{font-size:13px;line-height:1.7;color:#cbd5e1}
  </style>
</head>
<body>
  <div class="wrap">
    <div class="hdr">
      <div>
        <h1>CFClean Edge Panel</h1>
        <div class="sub">Host: ${host}</div>
      </div>
      ${authenticated ? `<form method="POST" action="/panel?logout=1"><button type="submit" class="sec">Lock</button></form>` : ""}
    </div>
    ${body}
  </div>
</body>
</html>`;
}

function corsHeadersFor(request) {
  const origin = request.headers.get("Origin");
  const allowed = new Set((request.headers.get("X-CFClean-Allowed-Origins") || "")
    .split(",").map((x) => x.trim()).filter(Boolean));
  return {
    ...CORS_HEADERS,
    "Access-Control-Allow-Origin": origin && allowed.has(origin) ? origin : "*",
    "Vary": "Origin",
  };
}

function parseAllowedPorts(env) {
  const raw = env.VLESS_ALLOWED_PORTS || "80,443";
  const ports = raw.split(",").map((x) => Number(x.trim()));
  if (!ports.length || ports.some((p) => !Number.isInteger(p) || p < 1 || p > 65535)) {
    return DEFAULT_ALLOWED_PORTS;
  }
  return new Set(ports);
}

function parseIpv4OrDomain(data, offset) {
  const type = data[offset++];
  if (type === 1) {
    if (data.length < offset + 4) throw new Error("truncated IPv4 address");
    const host = Array.from(data.subarray(offset, offset + 4)).join(".");
    return { host, offset: offset + 4 };
  }
  if (type === 2) {
    if (data.length < offset + 1) throw new Error("truncated domain length");
    const len = data[offset++];
    if (len < 1 || data.length < offset + len) throw new Error("truncated domain address");
    const host = new TextDecoder("utf-8", { fatal: true }).decode(data.subarray(offset, offset + len));
    if (host.length > 253 || !/^[a-z0-9.-]+$/i.test(host) || host.startsWith(".") || host.endsWith(".")) {
      throw new Error("invalid destination domain");
    }
    return { host, offset: offset + len };
  }
  if (type === 3) {
    if (data.length < offset + 16) throw new Error("truncated IPv6 address");
    const chunks = [];
    for (let i = 0; i < 16; i += 2) {
      chunks.push(((data[offset + i] << 8) | data[offset + i + 1]).toString(16));
    }
    return { host: chunks.join(":"), offset: offset + 16 };
  }
  throw new Error("unsupported destination address type");
}

function decodeVlessRequest(data, expectedUuid) {
  if (data.length < 24) throw new Error("VLESS request header is incomplete");
  if (data[0] !== 0) throw new Error("unsupported VLESS version");
  if (!timingSafeEqual(bytesToHex(data.subarray(1, 17)), uuidToHex(expectedUuid))) {
    throw new Error("invalid VLESS credential");
  }
  let offset = 17;
  const addonsLength = data[offset++];
  if (data.length < offset + addonsLength + 4) throw new Error("truncated VLESS addons or target");
  offset += addonsLength;
  const command = data[offset++];
  if (command !== 1) throw new Error("only VLESS TCP command is supported");
  const port = (data[offset++] << 8) | data[offset++];
  const address = parseIpv4OrDomain(data, offset);
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error("invalid destination port");
  return { host: address.host, port, payload: data.subarray(address.offset) };
}

function uuidToHex(value) {
  const compact = String(value || "").replace(/-/g, "").toLowerCase();
  return /^[0-9a-f]{32}$/.test(compact) ? compact : "";
}

function bytesToHex(bytes) {
  return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
}

function hexToBytes(hex) {
  const bytes = new Uint8Array(hex.length / 2);
  for (let i = 0; i < bytes.length; i++) bytes[i] = parseInt(hex.slice(i * 2, i * 2 + 2), 16);
  return bytes;
}

function getBucketKey(period, timestampMs) {
  if (period === "total") return "all";
  const d = new Date(timestampMs);
  const y = d.getUTCFullYear();
  const m = String(d.getUTCMonth() + 1).padStart(2, "0");
  const day = String(d.getUTCDate()).padStart(2, "0");
  if (period === "daily") return `${y}-${m}-${day}`;
  if (period === "monthly") return `${y}-${m}`;
  const target = new Date(Date.UTC(y, d.getUTCMonth(), d.getUTCDate()));
  const dayNum = target.getUTCDay() || 7;
  target.setUTCDate(target.getUTCDate() + 4 - dayNum);
  const yearStart = new Date(Date.UTC(target.getUTCFullYear(), 0, 1));
  const weekNo = Math.ceil(((target - yearStart) / 86400000 + 1) / 7);
  return `${target.getUTCFullYear()}-W${String(weekNo).padStart(2, "0")}`;
}

function nextMetricAvg(prevAvg, prevCount, newValue) {
  const val = Number(newValue);
  if (!Number.isFinite(val) || val <= 0) {
    return { avg: prevAvg, count: prevCount };
  }
  const avg = (prevAvg * prevCount + val) / (prevCount + 1);
  return { avg, count: prevCount + 1 };
}

async function upsertFetchStat(dbFetch, table, keyCol, keyVal, ip, period, bucketKey, result, nowMs) {
  const cleanedKey = normalizeValue(keyVal);
  if (!cleanedKey) return;

  const existing = await dbFetch
    .prepare(
      `SELECT bucket_key, record_count,
              ping_count, avg_ping,
              jitter_count, avg_jitter,
              latency_count, avg_latency,
              upload_count, avg_upload,
              download_count, avg_download
       FROM ${table}
       WHERE ip = ? AND ${keyCol} = ? AND period = ?`
    )
    .bind(ip, cleanedKey, period)
    .first();

  const sameBucket = existing && existing.bucket_key === bucketKey;
  const prevRecordCount = sameBucket ? Number(existing.record_count || 0) : 0;

  const ping = nextMetricAvg(
    sameBucket ? Number(existing.avg_ping || 0) : 0,
    sameBucket ? Number(existing.ping_count || 0) : 0,
    result.ping
  );
  const jitter = nextMetricAvg(
    sameBucket ? Number(existing.avg_jitter || 0) : 0,
    sameBucket ? Number(existing.jitter_count || 0) : 0,
    result.jitter
  );
  const latency = nextMetricAvg(
    sameBucket ? Number(existing.avg_latency || 0) : 0,
    sameBucket ? Number(existing.latency_count || 0) : 0,
    result.latency
  );
  const upload = nextMetricAvg(
    sameBucket ? Number(existing.avg_upload || 0) : 0,
    sameBucket ? Number(existing.upload_count || 0) : 0,
    result.upload_speed
  );
  const download = nextMetricAvg(
    sameBucket ? Number(existing.avg_download || 0) : 0,
    sameBucket ? Number(existing.download_count || 0) : 0,
    result.download_speed
  );

  await dbFetch
    .prepare(
      `INSERT INTO ${table} (
         ip, ${keyCol}, period, bucket_key, record_count,
         ping_count, avg_ping,
         jitter_count, avg_jitter,
         latency_count, avg_latency,
         upload_count, avg_upload,
         download_count, avg_download,
         updated_at
       ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(ip, ${keyCol}, period) DO UPDATE SET
         bucket_key = excluded.bucket_key,
         record_count = excluded.record_count,
         ping_count = excluded.ping_count,
         avg_ping = excluded.avg_ping,
         jitter_count = excluded.jitter_count,
         avg_jitter = excluded.avg_jitter,
         latency_count = excluded.latency_count,
         avg_latency = excluded.avg_latency,
         upload_count = excluded.upload_count,
         avg_upload = excluded.avg_upload,
         download_count = excluded.download_count,
         avg_download = excluded.avg_download,
         updated_at = excluded.updated_at`
    )
    .bind(
      ip,
      cleanedKey,
      period,
      bucketKey,
      prevRecordCount + 1,
      ping.count,
      Math.round(ping.avg * 100) / 100,
      jitter.count,
      Math.round(jitter.avg * 100) / 100,
      latency.count,
      Math.round(latency.avg * 100) / 100,
      upload.count,
      Math.round(upload.avg * 1000) / 1000,
      download.count,
      Math.round(download.avg * 1000) / 1000,
      nowMs
    )
    .run();
}

async function trackUnique(dbFetch, table, value, timestamp) {
  const cleaned = normalizeValue(value);
  if (!cleaned) return;
  await dbFetch
    .prepare(
      `INSERT INTO ${table} (value, use_count, last_seen)
       VALUES (?, 1, ?)
       ON CONFLICT(value) DO UPDATE SET
         use_count = use_count + 1,
         last_seen = excluded.last_seen`
    )
    .bind(cleaned, timestamp)
    .run();
}

async function topUnique(dbFetch, table, limit) {
  const safeLimit = Math.min(Math.max(Number(limit) || 5, 1), 50);
  const { results } = await dbFetch
    .prepare(
      `SELECT value, use_count
       FROM ${table}
       ORDER BY use_count DESC, value ASC
       LIMIT ?`
    )
    .bind(safeLimit)
    .all();
  return results || [];
}

function shapeStatBlock(row, labelKey) {
  if (!row) return null;
  return {
    key: row[labelKey] || "Unknown",
    record_count: Number(row.record_count || 0),
    ping: Math.round(Number(row.avg_ping || 0)),
    jitter: Math.round(Number(row.avg_jitter || 0)),
    latency: Math.round(Number(row.avg_latency || 0)),
    upload_speed: Number(Number(row.avg_upload || 0).toFixed(2)),
    download_speed: Number(Number(row.avg_download || 0).toFixed(2)),
  };
}

function combineRowStats(cRow, oRow) {
  const primary = cRow || oRow;
  if (!primary) return null;
  const pickAvg = (field, countField) => {
    const cVal = cRow ? Number(cRow[field] || 0) : 0;
    const cCnt = cRow ? Number(cRow[countField] || 0) : 0;
    const oVal = oRow ? Number(oRow[field] || 0) : 0;
    const oCnt = oRow ? Number(oRow[countField] || 0) : 0;
    const total = cCnt + oCnt;
    if (total === 0) return 0;
    return (cVal * cCnt + oVal * oCnt) / total;
  };
  return {
    ping: Math.round(pickAvg("avg_ping", "ping_count")),
    jitter: Math.round(pickAvg("avg_jitter", "jitter_count")),
    latency: Math.round(pickAvg("avg_latency", "latency_count")),
    upload_speed: Number(pickAvg("avg_upload", "upload_count").toFixed(2)),
    download_speed: Number(pickAvg("avg_download", "download_count").toFixed(2)),
  };
}

function json(data, status = 200, headers = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { ...JSON_HEADERS, ...headers },
  });
}

async function readJsonLimited(request, maxBytes) {
  const contentLength = Number(request.headers.get("Content-Length") || 0);
  if (contentLength > maxBytes) throw Object.assign(new Error("Request body too large"), { status: 413 });
  if (!request.body) throw Object.assign(new Error("Missing request body"), { status: 400 });
  const reader = request.body.getReader();
  const chunks = [];
  let size = 0;
  while (true) {
    const { value, done } = await reader.read();
    if (done) break;
    size += value.byteLength;
    if (size > maxBytes) {
      await reader.cancel();
      throw Object.assign(new Error("Request body too large"), { status: 413 });
    }
    chunks.push(value);
  }
  const joined = new Uint8Array(size);
  let offset = 0;
  for (const chunk of chunks) {
    joined.set(chunk, offset);
    offset += chunk.byteLength;
  }
  try {
    return JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(joined));
  } catch (_) {
    throw Object.assign(new Error("Invalid JSON body"), { status: 400 });
  }
}

function validReportResult(result) {
  if (!result || typeof result !== "object" || Array.isArray(result)) return false;
  if (typeof result.ip !== "string" || result.ip.length > 64) return false;
  if (typeof result.city !== "string" || result.city.length > MAX_TEXT_FIELD) return false;
  if (typeof result.isp !== "string" || result.isp.length > MAX_TEXT_FIELD) return false;
  if (typeof result.signature !== "string" || !/^[a-f0-9]{64}$/i.test(result.signature)) return false;
  for (const key of ["ping", "jitter", "latency", "upload_speed", "download_speed"]) {
    const value = Number(result[key]);
    if (!Number.isFinite(value) || value < -1 || value > 1_000_000) return false;
  }
  return true;
}

async function readBoundedText(response, maxBytes) {
  if (!response.body) return "";
  const reader = response.body.getReader();
  const chunks = [];
  let size = 0;
  while (true) {
    const { value, done } = await reader.read();
    if (done) break;
    size += value.byteLength;
    if (size > maxBytes) {
      await reader.cancel();
      throw new Error("Upstream response too large");
    }
    chunks.push(value);
  }
  const joined = new Uint8Array(size);
  let offset = 0;
  for (const chunk of chunks) {
    joined.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return new TextDecoder().decode(joined);
}

async function connectWithFallback(host, port, env) {
  try {
    const s = connect({ hostname: host, port }, { secureTransport: "off", allowHalfOpen: false });
    await Promise.race([
      s.opened,
      new Promise((_, reject) => setTimeout(() => reject(new Error("connect timeout")), 8000)),
    ]);
    return s;
  } catch (err) {
    const fallback = (env.PROXY_IP || "").trim();
    if (!fallback) throw err;
    const [fbHost, fbPortRaw] = fallback.split(":");
    const fbPort = Number(fbPortRaw) || port;
    const s2 = connect({ hostname: fbHost, port: fbPort }, { secureTransport: "off", allowHalfOpen: false });
    await Promise.race([
      s2.opened,
      new Promise((_, reject) => setTimeout(() => reject(new Error("fallback connect timeout")), 8000)),
    ]);
    return s2;
  }
}

async function handleVlessWebSocket(request, env) {
  const expectedUuid = uuidToHex(env.VLESS_UUID);
  if (!expectedUuid) return new Response("VLESS_UUID is not configured", { status: 503 });
  if ((request.headers.get("Upgrade") || "").toLowerCase() !== "websocket") {
    return new Response("WebSocket upgrade required", { status: 426, headers: { Upgrade: "websocket" } });
  }
  if (activeTunnels >= MAX_ACTIVE_TUNNELS_PER_ISOLATE) {
    return new Response("Worker tunnel capacity reached", { status: 503, headers: { "Retry-After": "10" } });
  }

  const allowedPorts = parseAllowedPorts(env);
  let pair;
  try {
    pair = new WebSocketPair();
  } catch (_) {
    return new Response("WebSocket is unavailable", { status: 503 });
  }
  const client = pair[0];
  const server = pair[1];
  server.accept();
  activeTunnels++;

  let socket = null;
  let socketWriter = null;
  let closed = false;
  let initialized = false;
  let messageChain = Promise.resolve();
  const encoder = new TextEncoder();

  const closeBoth = async (code = 1000, reason = "closed") => {
    if (closed) return;
    closed = true;
    activeTunnels = Math.max(0, activeTunnels - 1);
    try { await socketWriter?.close(); } catch (_) {}
    try { socket?.close(); } catch (_) {}
    try { server.close(code, reason.slice(0, 120)); } catch (_) {}
  };

  const fail = async (error) => {
    console.warn("VLESS relay closed:", String(error?.message || error).slice(0, 200));
    await closeBoth(1008, "proxy connection failed");
  };

  server.addEventListener("message", (event) => {
    messageChain = messageChain.then(async () => {
      if (closed) return;
      let data;
      if (event.data instanceof ArrayBuffer) data = new Uint8Array(event.data);
      else if (ArrayBuffer.isView(event.data)) data = new Uint8Array(event.data.buffer, event.data.byteOffset, event.data.byteLength);
      else if (typeof event.data === "string") data = encoder.encode(event.data);
      else throw new Error("unsupported WebSocket message type");

      if (data.byteLength > MAX_WS_MESSAGE) throw new Error("WebSocket frame exceeds configured limit");
      if (!initialized) {
        const target = decodeVlessRequest(data, env.VLESS_UUID);
        if (!allowedPorts.has(target.port)) throw new Error("destination port is not allowed");
        socket = await connectWithFallback(target.host, target.port, env);
        socketWriter = socket.writable.getWriter();
        if (target.payload.byteLength > 0) {
          await socketWriter.write(target.payload);
        }
        initialized = true;
        server.send(new Uint8Array([0, 0]));
        pumpSocketToWebSocket();
        return;
      }
      if (!socketWriter) throw new Error("destination stream is not ready");
      await socketWriter.write(data);
    }).catch(fail);
  });

  server.addEventListener("close", () => { closeBoth(1000, "client closed"); });
  server.addEventListener("error", (event) => { fail(event.error || new Error("WebSocket error")); });

  async function pumpSocketToWebSocket() {
    try {
      const reader = socket.readable.getReader();
      while (!closed) {
        const { value, done } = await reader.read();
        if (done) break;
        if (value?.byteLength) {
          if (server.bufferedAmount > 1024 * 1024) throw new Error("client receive buffer limit reached");
          server.send(value);
        }
      }
      await closeBoth(1000, "destination closed");
    } catch (error) {
      await fail(error);
    }
  }

  const wsProto = request.headers.get("Sec-WebSocket-Protocol");
  const respHeaders = wsProto ? { "Sec-WebSocket-Protocol": wsProto } : {};
  return new Response(null, { status: 101, webSocket: client, headers: respHeaders });
}

export default {
  async fetch(request, env, ctx) {
    if (request.method === "OPTIONS") {
      return new Response(null, { headers: CORS_HEADERS });
    }

    const dbCollect = env.DB_COLLECT;
    const dbFetch = env.DB_FETCH;
    const url = new URL(request.url);
    const path = url.pathname.replace(/\/+$/, "") || "/";

    if (request.method === "GET") {
      try {
        if (path === "/health") {
          const ports = [...parseAllowedPorts(env)].sort((a, b) => a - b);
          return json({
            success: true,
            status: "ok",
            dual_db: Boolean(dbCollect && dbFetch),
            semi_server: {
              configured: Boolean(env.VLESS_UUID),
              protocol: "VLESS v0",
              transport: "WebSocket",
              network: "TCP only",
              udp: false,
              allowed_ports: ports,
              max_active_tunnels_per_isolate: MAX_ACTIVE_TUNNELS_PER_ISOLATE,
            },
          });
        }
        if (path === "/capabilities") {
          return json({
            success: true,
            relay: {
              protocol: "VLESS v0",
              transport: "WebSocket",
              network: "TCP only",
              udp: false,
              allowed_ports: [...parseAllowedPorts(env)].sort((a, b) => a - b),
              max_websocket_frame_bytes: MAX_WS_MESSAGE,
              max_active_tunnels_per_isolate: MAX_ACTIVE_TUNNELS_PER_ISOLATE,
            },
          });
        }
        if (path === "/vless") {
          return handleVlessWebSocket(request, env);
        }
        if (path === "/dns-query") {
          const upstream = url.searchParams.get("dns")
            ? `https://cloudflare-dns.com/dns-query?dns=${encodeURIComponent(url.searchParams.get("dns"))}`
            : "https://cloudflare-dns.com/dns-query";
          const res = await fetch(upstream, {
            method: "GET",
            headers: { Accept: "application/dns-message" },
          });
          return new Response(res.body, {
            status: res.status,
            headers: { "Content-Type": "application/dns-message", "Cache-Control": "no-store" },
          });
        }
        if (path === "/panel") {
          const configured = Boolean(env.PANEL_PASSWORD && env.VLESS_UUID);
          const expectedSession = await panelSessionToken(env);
          const cookieToken = getCookie(request, "cfclean_panel");
          const authenticated = Boolean(configured && expectedSession && timingSafeEqual(cookieToken, expectedSession));
          const host = url.host;
          const ports = [...parseAllowedPorts(env)].sort((a, b) => a - b);
          const token = authenticated ? await subToken(env) : "";
          return new Response(
            renderPanelHtml({
              configured,
              authenticated,
              error: "",
              host,
              uuid: authenticated ? env.VLESS_UUID : "",
              subTokenVal: token,
              ports,
            }),
            {
              status: 200,
              headers: {
                "Content-Type": "text/html; charset=utf-8",
                "Cache-Control": "no-store",
              },
            }
          );
        }
        if (path === "/sub") {
          if (!env.PANEL_PASSWORD || !env.VLESS_UUID) {
            return new Response("Subscription is not configured", { status: 503, headers: { "Cache-Control": "no-store" } });
          }
          const expected = await subToken(env);
          const provided = url.searchParams.get("token") || "";
          if (!timingSafeEqual(provided, expected)) {
            return new Response("Unauthorized", { status: 401, headers: { "Cache-Control": "no-store" } });
          }
          const ips = (url.searchParams.get("ips") || url.host).split(",").map((x) => x.trim()).filter(Boolean).slice(0, 50);
          const ports = (url.searchParams.get("ports") || "443").split(",").map((x) => Number(x.trim())).filter((p) => p > 0 && p <= 65535).slice(0, 10);
          const tls = url.searchParams.get("tls") !== "0";
          const sni = (url.searchParams.get("sni") || url.host).trim();
          const uris = [];
          for (let i = 0; i < (ips.length ? ips : [url.host]).length; i++) {
            const addr = (ips.length ? ips : [url.host])[i];
            for (const port of (ports.length ? ports : [443])) {
              uris.push(buildVlessUri(url.host, env.VLESS_UUID, { addr, port, tls, sni, name: `CFClean-${i + 1}-${port}` }));
            }
          }
          return new Response(btoa(uris.join("\n")), {
            status: 200,
            headers: {
              "Content-Type": "text/plain; charset=utf-8",
              "Cache-Control": "no-store",
            },
          });
        }
        if (path === "/results") {
          const rawPeriod = (url.searchParams.get("period") || "total").toLowerCase();
          const period = PERIODS.includes(rawPeriod) ? rawPeriod : "total";
          const bucketKey = getBucketKey(period, Date.now());
          const limit = Math.min(Math.max(Number(url.searchParams.get("limit")) || 50, 1), 200);
          const city = (url.searchParams.get("city") || "").trim();
          const isp = (url.searchParams.get("isp") || "").trim();

          const cityRows = [];
          const orgRows = [];

          if (city) {
            const { results } = await dbFetch
              .prepare(
                `SELECT * FROM ip_city_stats
                 WHERE period = ? AND bucket_key = ? AND LOWER(city) = LOWER(?)
                 ORDER BY CASE WHEN avg_ping > 0 THEN avg_ping ELSE 999999 END ASC, updated_at DESC
                 LIMIT ?`
              )
              .bind(period, bucketKey, city, limit)
              .all();
            if (results) cityRows.push(...results);
          } else {
            const { results } = await dbFetch
              .prepare(
                `SELECT * FROM ip_city_stats
                 WHERE period = ? AND bucket_key = ?
                 ORDER BY updated_at DESC
                 LIMIT ?`
              )
              .bind(period, bucketKey, limit)
              .all();
            if (results) cityRows.push(...results);
          }

          if (isp) {
            const { results } = await dbFetch
              .prepare(
                `SELECT * FROM ip_org_stats
                 WHERE period = ? AND bucket_key = ? AND LOWER(org) = LOWER(?)
                 ORDER BY CASE WHEN avg_ping > 0 THEN avg_ping ELSE 999999 END ASC, updated_at DESC
                 LIMIT ?`
              )
              .bind(period, bucketKey, isp, limit)
              .all();
            if (results) orgRows.push(...results);
          } else {
            const { results } = await dbFetch
              .prepare(
                `SELECT * FROM ip_org_stats
                 WHERE period = ? AND bucket_key = ?
                 ORDER BY updated_at DESC
                 LIMIT ?`
              )
              .bind(period, bucketKey, limit)
              .all();
            if (results) orgRows.push(...results);
          }

          const cityByIp = new Map();
          for (const r of cityRows) {
            if (!cityByIp.has(r.ip)) cityByIp.set(r.ip, r);
          }
          const orgByIp = new Map();
          for (const r of orgRows) {
            if (!orgByIp.has(r.ip)) orgByIp.set(r.ip, r);
          }

          const ipSet = new Set([...cityByIp.keys(), ...orgByIp.keys()]);
          const combined = [];
          for (const ip of ipSet) {
            const cRow = cityByIp.get(ip) || null;
            const oRow = orgByIp.get(ip) || null;
            const summary = combineRowStats(cRow, oRow);
            if (!summary) continue;
            combined.push({
              ip,
              city: cRow ? cRow.city : (city || "Unknown"),
              isp: oRow ? oRow.org : (isp || "Unknown"),
              ping: summary.ping,
              jitter: summary.jitter,
              latency: summary.latency,
              upload_speed: summary.upload_speed,
              download_speed: summary.download_speed,
              city_stats: shapeStatBlock(cRow, "city"),
              org_stats: shapeStatBlock(oRow, "org"),
              both_matched: Boolean(cRow && oRow) ? 1 : 0,
            });
          }

          combined.sort((a, b) => {
            if (city && isp && a.both_matched !== b.both_matched) {
              return b.both_matched - a.both_matched;
            }
            const ap = a.ping > 0 ? a.ping : 999999;
            const bp = b.ping > 0 ? b.ping : 999999;
            return ap - bp;
          });

          const finalResults = combined.slice(0, limit);
          const avg = (arr) => (arr.length ? arr.reduce((a, b) => a + b, 0) / arr.length : 0);
          const pings = finalResults.map((r) => Number(r.ping)).filter((n) => n > 0);
          const jitters = finalResults.map((r) => Number(r.jitter)).filter((n) => n > 0);
          const latencies = finalResults.map((r) => Number(r.latency)).filter((n) => n > 0);
          const uploads = finalResults.map((r) => Number(r.upload_speed)).filter((n) => n > 0);
          const downloads = finalResults.map((r) => Number(r.download_speed)).filter((n) => n > 0);

          return json({
            success: true,
            period,
            bucket_key: bucketKey,
            results: finalResults,
            averages: {
              avg_ping: Math.round(avg(pings)),
              avg_jitter: Math.round(avg(jitters)),
              avg_latency: Math.round(avg(latencies)),
              avg_upload: Number(avg(uploads).toFixed(2)),
              avg_download: Number(avg(downloads).toFixed(2)),
            },
          });
        }
        if (path === "/cities") {
          const rows = await topUnique(dbFetch, "unique_cities", url.searchParams.get("limit"));
          return json({ success: true, data: rows.map((r) => r.value), rows });
        }
        if (path === "/organizations") {
          const rows = await topUnique(dbFetch, "unique_organizations", url.searchParams.get("limit"));
          return json({ success: true, data: rows.map((r) => r.value), rows });
        }
        return json({ error: "Not found" }, 404);
      } catch (error) {
        return json({ error: error.message }, 500);
      }
    }

    if (request.method === "POST" && path === "/panel/save") {
      if (!env.PANEL_PASSWORD || !env.VLESS_UUID) {
        return json({ error: "Panel not configured" }, 503);
      }
      const expectedSession = await panelSessionToken(env);
      const cookieToken = getCookie(request, "cfclean_panel");
      if (!expectedSession || !timingSafeEqual(cookieToken, expectedSession)) {
        return json({ error: "Unauthorized" }, 401);
      }
      const body = await readJsonLimited(request, 65536);
      await setKvSetting(dbFetch, "bpb_cfg", body);
      return json({ success: true });
    }
    if (request.method === "POST" && path === "/panel") {
      const secureFlag = url.protocol === "https:" ? " Secure;" : "";
      if (url.searchParams.get("logout") === "1") {
        return new Response(null, {
          status: 303,
          headers: {
            Location: "/panel",
            "Set-Cookie": `cfclean_panel=; HttpOnly;${secureFlag} SameSite=Strict; Path=/panel; Max-Age=0`,
            "Cache-Control": "no-store",
          },
        });
      }
      if (!env.PANEL_PASSWORD || !env.VLESS_UUID) {
        return new Response("Panel is not configured", { status: 503, headers: { "Cache-Control": "no-store" } });
      }
      const form = await request.formData();
      const password = String(form.get("password") || "");
      if (!timingSafeEqual(password, env.PANEL_PASSWORD)) {
        const ports = [...parseAllowedPorts(env)].sort((a, b) => a - b);
        return new Response(
          renderPanelHtml({
            configured: true,
            authenticated: false,
            error: "Invalid password",
            host: url.host,
            vlessUri: "",
            subUrl: "",
            ports,
          }),
          {
            status: 401,
            headers: {
              "Content-Type": "text/html; charset=utf-8",
              "Cache-Control": "no-store",
            },
          }
        );
      }
      const session = await panelSessionToken(env);
      return new Response(null, {
        status: 303,
        headers: {
          Location: "/panel",
          "Set-Cookie": `cfclean_panel=${session}; HttpOnly;${secureFlag} SameSite=Strict; Path=/panel; Max-Age=86400`,
          "Cache-Control": "no-store",
        },
      });
    }

    if (request.method !== "POST") {
      return json({ error: "Method not allowed" }, 405);
    }
    if (path !== "/report" && path !== "/") {
      return json({ error: "Not found" }, 404);
    }

    try {
      if (!dbCollect || !dbFetch) {
        return json({ error: "Both DB_COLLECT and DB_FETCH bindings are required" }, 503);
      }
      const body = await readJsonLimited(request, MAX_REPORT_BYTES);
      const { agent, timestamp, nonce, signature, stats, results } = body || {};

      if (!results || !Array.isArray(results) || results.length === 0 || results.length > MAX_RESULTS_PER_REPORT) {
        return json({ error: "Invalid results format" }, 400);
      }
      if (!signature || !nonce || !timestamp) {
        return json({ error: "Missing signature metadata" }, 400);
      }

      const reportedAt = Number(timestamp);
      if (!Number.isFinite(reportedAt)) {
        return json({ error: "Invalid timestamp" }, 400);
      }

      const skew = Math.abs(Date.now() - reportedAt);
      if (skew > MAX_CLOCK_SKEW_MS) {
        return json({ error: "Expired or invalid signature timestamp", skew_ms: skew }, 401);
      }

      const signingSecret = env.APP_SIGNING_SECRET;
      if (!signingSecret) {
        return json({ error: "Server signing secret is not configured" }, 503);
      }

      const resultSignatures = results.map((r) => String(r.signature || ""));
      const expectedBatch = await hmacHex(
        signingSecret,
        canonicalBatch(String(agent || ""), reportedAt, String(nonce), resultSignatures)
      );
      if (!timingSafeEqual(expectedBatch, String(signature))) {
        return json({ error: "Invalid report signature" }, 401);
      }

      const expectedResults = await Promise.all(
        results.map((r) => hmacHex(signingSecret, canonicalResult(r, reportedAt)))
      );
      for (let i = 0; i < results.length; i++) {
        if (!timingSafeEqual(expectedResults[i], resultSignatures[i])) {
          return json({ error: `Invalid result signature at index ${i}` }, 401);
        }
      }

      const nowMs = Date.now();
      const replay = await dbCollect
        .prepare(
          `INSERT OR IGNORE INTO report_signatures (signature, received_at)
           VALUES (?, ?)`
        )
        .bind(String(signature), nowMs)
        .run();
      if (replay.meta && replay.meta.changes === 0) {
        return json({ error: "Duplicate report" }, 409);
      }

      const sessionResult = await dbCollect
        .prepare(
          `INSERT INTO scan_sessions (agent, timestamp, total_ips, max_ping, min_ping, avg_ping, max_upload, min_upload, avg_upload, max_download, min_download, avg_download)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
        )
        .bind(
          agent || "unknown",
          reportedAt,
          results.length,
          stats?.max_ping ?? null,
          stats?.min_ping ?? null,
          stats?.avg_ping ?? null,
          stats?.max_upload ?? null,
          stats?.min_upload ?? null,
          stats?.avg_upload ?? null,
          stats?.max_download ?? null,
          stats?.min_download ?? null,
          stats?.avg_download ?? null
        )
        .run();

      const sessionId = sessionResult.meta.last_row_id;

      const rawStmt = dbCollect.prepare(
        `INSERT INTO ip_results (session_id, ip, city, isp, ping, jitter, latency, upload_speed, download_speed)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`
      );

      for (const result of results) {
        await rawStmt
          .bind(
            sessionId,
            result.ip,
            result.city || "Unknown",
            result.isp || "Unknown",
            result.ping ?? null,
            result.jitter ?? null,
            result.latency ?? null,
            result.upload_speed ?? null,
            result.download_speed ?? null
          )
          .run();

        for (const period of PERIODS) {
          const bucketKey = getBucketKey(period, nowMs);
          await upsertFetchStat(dbFetch, "ip_city_stats", "city", result.city, result.ip, period, bucketKey, result, nowMs);
          await upsertFetchStat(dbFetch, "ip_org_stats", "org", result.isp, result.ip, period, bucketKey, result, nowMs);
        }

        await trackUnique(dbFetch, "unique_cities", result.city, reportedAt);
        await trackUnique(dbFetch, "unique_organizations", result.isp, reportedAt);
      }

      return json({
        success: true,
        verified: true,
        session_id: sessionId,
        message: `Reported ${results.length} verified IP results`,
      });
    } catch (error) {
      return json({ error: error.message }, 500);
    }
  },
};

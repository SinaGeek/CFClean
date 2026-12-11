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
        socket = connect({ hostname: target.host, port: target.port }, { secureTransport: "off", allowHalfOpen: false });
        socketWriter = socket.writable.getWriter();
        await Promise.race([
          socket.opened,
          new Promise((_, reject) => setTimeout(() => reject(new Error("destination connect timeout")), 10000)),
        ]);
        await socketWriter.write(target.payload);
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

  return new Response(null, { status: 101, webSocket: client });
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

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

function json(data, status = 200) {
  return new Response(JSON.stringify(data), { status, headers: JSON_HEADERS });
}

function normalizeValue(value) {
  const text = typeof value === "string" ? value.trim() : "";
  if (!text || text.toLowerCase() === "unknown") return null;
  return text;
}

function toHundredths(value) {
  const n = Number(value);
  if (!Number.isFinite(n)) return 0;
  return Math.round(n * 100);
}

function canonicalResult(result, timestamp) {
  return [
    result.ip,
    result.city,
    result.isp,
    result.ping,
    result.jitter,
    result.latency,
    toHundredths(result.upload_speed),
    toHundredths(result.download_speed),
    timestamp,
  ].join(SEP);
}

function canonicalBatch(agent, timestamp, nonce, resultSignatures) {
  return [agent, timestamp, nonce, ...resultSignatures].join(SEP);
}

async function hmacHex(secret, message) {
  const encoder = new TextEncoder();
  const key = await crypto.subtle.importKey(
    "raw",
    encoder.encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const signature = await crypto.subtle.sign("HMAC", key, encoder.encode(message));
  return Array.from(new Uint8Array(signature))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

function timingSafeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string") return false;
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

function getBucketKey(period, timestampMs) {
  if (period === "total") return "all";
  const d = new Date(timestampMs);
  const y = d.getUTCFullYear();
  const m = String(d.getUTCMonth() + 1).padStart(2, "0");
  const day = String(d.getUTCDate()).padStart(2, "0");
  if (period === "daily") return `${y}-${m}-${day}`;
  if (period === "monthly") return `${y}-${m}`;
  // ISO week key YYYY-Www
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

export default {
  async fetch(request, env, ctx) {
    if (request.method === "OPTIONS") {
      return new Response(null, { headers: CORS_HEADERS });
    }

    const dbCollect = env.DB_COLLECT || env.DB;
    const dbFetch = env.DB_FETCH || env.DB_COLLECT || env.DB;
    const url = new URL(request.url);
    const path = url.pathname.replace(/\/+$/, "") || "/";

    if (request.method === "GET") {
      try {
        if (path === "/health") {
          return json({ success: true, status: "ok", dual_db: Boolean(env.DB_COLLECT && env.DB_FETCH) });
        }
        if (path === "/cities") {
          const rows = await topUnique(dbFetch, "unique_cities", url.searchParams.get("limit"));
          return json({ success: true, data: rows.map((r) => r.value), rows });
        }
        if (path === "/organizations") {
          const rows = await topUnique(dbFetch, "unique_organizations", url.searchParams.get("limit"));
          return json({ success: true, data: rows.map((r) => r.value), rows });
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

          // Index by IP, preferring best-ranked entry if multiple cities/orgs exist when unfiltered
          const cityByIp = new Map();
          for (const r of cityRows) {
            if (!cityByIp.has(r.ip)) cityByIp.set(r.ip, r);
          }
          const orgByIp = new Map();
          for (const r of orgRows) {
            if (!orgByIp.has(r.ip)) orgByIp.set(r.ip, r);
          }

          // Collect candidate IPs:
          // - If both city & isp selected: include IPs present in either (so user sees city and/or org stats)
          //   or sorted with dual-match first.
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
      const signingSecret = env.APP_SIGNING_SECRET;
      if (!signingSecret) {
        return json({ error: "Server signing secret is not configured" }, 500);
      }

      const body = await request.json();
      const { agent, timestamp, nonce, signature, stats, results } = body;

      if (!results || !Array.isArray(results) || results.length === 0) {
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

      // Replay check on DB_COLLECT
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

      // 1) Store full raw records in DB_COLLECT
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

        // 2) Update rolling averages in DB_FETCH across all 4 periods (daily, weekly, monthly, total)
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

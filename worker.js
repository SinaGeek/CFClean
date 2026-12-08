// Cloudflare Worker for Clean CF Scanner
// Handles IP scanning results reporting and D1 Database storage

export default {
  async fetch(request, env, ctx) {
    // Handle CORS preflight
    if (request.method === "OPTIONS") {
      return new Response(null, {
        headers: {
          "Access-Control-Allow-Origin": "*",
          "Access-Control-Allow-Methods": "POST, GET, OPTIONS",
          "Access-Control-Allow-Headers": "Content-Type",
        },
      });
    }

    // Only allow POST for reporting results
    if (request.method !== "POST") {
      return new Response(JSON.stringify({ error: "Method not allowed" }), {
        status: 405,
        headers: { "Content-Type": "application/json" },
      });
    }

    try {
      const body = await request.json();
      const { agent, timestamp, stats, results } = body;

      if (!results || !Array.isArray(results)) {
        return new Response(JSON.stringify({ error: "Invalid results format" }), {
          status: 400,
          headers: { "Content-Type": "application/json" },
        });
      }

      // Insert scan session metadata
      const sessionResult = await env.DB.prepare(
        `INSERT INTO scan_sessions (agent, timestamp, total_ips, max_ping, min_ping, avg_ping, max_upload, min_upload, avg_upload, max_download, min_download, avg_download)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
      ).bind(
        agent || "unknown",
        timestamp || Date.now(),
        results.length,
        stats?.max_ping || null,
        stats?.min_ping || null,
        stats?.avg_ping || null,
        stats?.max_upload || null,
        stats?.min_upload || null,
        stats?.avg_upload || null,
        stats?.max_download || null,
        stats?.min_download || null,
        stats?.avg_download || null
      ).run();

      const sessionId = sessionResult.meta.last_row_id;

      // Insert individual IP results
      const stmt = env.DB.prepare(
        `INSERT INTO ip_results (session_id, ip, city, isp, ping, jitter, latency, upload_speed, download_speed)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`
      );

      for (const result of results) {
        await stmt.bind(
          sessionId,
          result.ip,
          result.city || "Unknown",
          result.isp || "Unknown",
          result.ping || null,
          result.jitter || null,
          result.latency || null,
          result.upload_speed || null,
          result.download_speed || null
        ).run();
      }

      return new Response(JSON.stringify({
        success: true,
        session_id: sessionId,
        message: `Reported ${results.length} IP results to Cloudflare D1`
      }), {
        headers: { "Content-Type": "application/json" },
      });

    } catch (error) {
      return new Response(JSON.stringify({ error: error.message }), {
        status: 500,
        headers: { "Content-Type": "application/json" },
      });
    }
  },
};

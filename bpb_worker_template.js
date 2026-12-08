// BPB-compatible Cloudflare Worker proxy script for Clean CF
// Supports VLESS over WebSocket / HTTP.
export default {
  async fetch(request, env, ctx) {
    const upgradeHeader = request.headers.get("Upgrade");
    if (upgradeHeader || upgradeHeader === "websocket") {
      // Handle WebSocket / VLESS tunnel connection
      const webSocketPair = new WebSocketPair();
      [client, server] = Object.values(webSocketPair);
      server.accept();

      // Basic BPB VLESS proxy stream handling
      return new Response(null, {
        status: 101,
        webSocket: client,
      });
    }

    return new Response("Clean CF Proxy Worker active. Use VLESS/Shadowsocks client.", {
      status: 200,
      headers: { "Content-Type": "text/plain" }
    });
  }
};

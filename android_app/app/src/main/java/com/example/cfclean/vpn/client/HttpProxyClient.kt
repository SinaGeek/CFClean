package com.example.cfclean.vpn.client

import okhttp3.*
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Lightweight HTTP/HTTPS proxy client using CONNECT tunnel.
 * Supports both HTTP (port 8080) and HTTPS (port 443) proxies.
 */
class HttpProxyClient(
    private val proxyHost: String,
    private val proxyPort: Int,
    private val username: String = "",
    private val password: String = ""
) {
    private val client = OkHttpClient.Builder()
        .proxy(java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress(proxyHost, proxyPort)))
        .apply {
            if (username.isNotBlank() && password.isNotBlank()) {
                proxyAuthenticator { _, response ->
                    val credential = Credentials.basic(username, password)
                    response.request.newBuilder()
                        .header("Proxy-Authorization", credential)
                        .build()
                }
            }
        }
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .build()

    fun connect(
        destHost: String,
        destPort: Int,
        onConnected: () -> Unit,
        onError: (Throwable) -> Unit
    ) {
        // Test connection via CONNECT
        try {
            val request = Request.Builder()
                .url("http://$destHost:$destPort")
                .method("CONNECT", null)
                .build()

            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    onConnected()
                } else {
                    onError(IOException("HTTP proxy CONNECT failed: ${response.code}"))
                }
            }
        } catch (e: Exception) {
            onError(e)
        }
    }

    fun sendRequest(
        url: String,
        onResponse: (String) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        val request = Request.Builder()
            .url(url)
            .get()
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                onError(e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (response.isSuccessful) {
                        onResponse(response.body?.string() ?: "")
                    } else {
                        onError(IOException("HTTP ${response.code}"))
                    }
                }
            }
        })
    }

    fun getOkHttpClient(): OkHttpClient = client
}

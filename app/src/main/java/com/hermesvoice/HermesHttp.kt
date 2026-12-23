package com.hermesvoice

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** The process's HTTP clients: variants of one root, sharing its connection pool and threads. */
internal object HermesHttp {
    // Redirects are never followed so a bearer token cannot be forwarded to another origin.
    val api: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    val audio: OkHttpClient = api.newBuilder()
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    // OkHttp WebSocket readTimeout=0 keeps the socket open across long turns; ping keeps NAT alive.
    val webSocket: OkHttpClient = api.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
}

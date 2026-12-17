package com.motionsalt.core.dl

import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol

/**
 * Provides HTTP clients tuned separately for GitHub API calls and high-throughput segmented transfers.
 *
 * Critically, [createTransferClient] forces [Protocol.HTTP_1_1] and raises [Dispatcher.maxRequestsPerHost]
 * so parallel segmented transfers open N genuine separate TCP connections instead of OkHttp multiplexing
 * all requests onto a single HTTP/2 socket or throttling at the default 5-per-host dispatcher limit.
 */
object HttpClientFactory {
    fun createApiClient(
        connectTimeoutSec: Long = 15L,
        readTimeoutSec: Long = 45L,
    ): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
        .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
        .writeTimeout(45L, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun createTransferClient(
        maxConnections: Int = DownloadMetadata.MAX_CONNECTIONS,
        connectTimeoutSec: Long = 15L,
        readTimeoutSec: Long = 30L,
    ): OkHttpClient {
        val dispatcher = Dispatcher().apply {
            maxRequests = (maxConnections * 2).coerceAtLeast(64)
            maxRequestsPerHost = (maxConnections * 2).coerceAtLeast(64)
        }
        return OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(maxConnections.coerceAtLeast(16), 5L, TimeUnit.MINUTES))
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .writeTimeout(30L, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}

package com.openlattice.chronicle.services.upload

import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import org.conscrypt.Conscrypt
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

private val uploadTlsProvider by lazy { Conscrypt.newProvider() }

// Scope the provider to Chronicle clients; the caller supplies Android's normal or invitation-specific trust.
internal fun OkHttpClient.Builder.withUploadTls(trust: X509TrustManager): OkHttpClient.Builder {
    val tls = SSLContext.getInstance("TLS", uploadTlsProvider).apply { init(null, arrayOf(trust), null) }
    val sockets = tls.socketFactory
    Conscrypt.setNamedGroups(sockets, arrayOf("X25519MLKEM768", "X25519", "P-256", "P-384"))
    return sslSocketFactory(sockets, trust)
}

/** Route by body before OkHttp starts the call's overall timeout. Both clients share sockets. */
internal class UploadTransport(val interactiveClient: OkHttpClient) : Call.Factory {
    val collectedClient: OkHttpClient = interactiveClient.newBuilder().callTimeout(0, TimeUnit.MILLISECONDS).build()

    override fun newCall(request: Request): Call =
        (if (request.body is CollectedUploadBody<*>) collectedClient else interactiveClient).newCall(request)
}

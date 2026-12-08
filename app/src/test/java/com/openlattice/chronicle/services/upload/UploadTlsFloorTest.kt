package com.openlattice.chronicle.services.upload

import android.app.Application
import java.net.InetAddress
import java.net.Socket
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.TlsVersion
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.conscrypt.Conscrypt
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The self-host public listener accepts TLS 1.3 only (selfhost/caddy/snippets.caddy chronicle_tls_policy), and
 * the bundle's internal hops accept nothing but ML-KEM hybrids. The app's clients carry their own TLS stack
 * (Conscrypt, withUploadTls), so the platform's TLS does not decide this: on the oldest Android the app installs
 * on (minSdk 26, Android 8.0, whose platform TLS has no TLS 1.3), a listener that accepts only TLS 1.3 with
 * X25519MLKEM768 is still reached.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], application = Application::class)
class UploadTlsFloorTest {
    @Test fun theOldestSupportedAndroidReachesATls13OnlyHybridOnlyListener() {
        val root = HeldCertificate.Builder().certificateAuthority(0).commonName("Listener Root").build()
        val leaf = HeldCertificate.Builder().addSubjectAlternativeName("localhost").signedBy(root).build()
        val serverCertificates = HandshakeCertificates.Builder().heldCertificate(leaf).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(root.certificate).build().trustManager
        val listener = SSLContext.getInstance("TLS", Conscrypt.newProvider())
            .apply { init(arrayOf(serverCertificates.keyManager), null, null) }.socketFactory
        MockWebServer().use { server ->
            server.useHttps(Tls13HybridOnly(listener), false)
            server.enqueue(MockResponse().setBody("OK"))
            val client = OkHttpClient.Builder().withUploadTls(trust).build()
            client.newCall(Request.Builder().url(server.url("/health").newBuilder().host("localhost").build()).build())
                .execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals(TlsVersion.TLS_1_3, response.handshake!!.tlsVersion)
                }
        }
    }

    /** Server sockets that accept only TLS 1.3 and only the X25519MLKEM768 key exchange. */
    private class Tls13HybridOnly(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        private fun restrict(socket: Socket): Socket = (socket as SSLSocket).apply {
            enabledProtocols = arrayOf("TLSv1.3")
            Conscrypt.setNamedGroups(this, arrayOf("X25519MLKEM768"))
        }

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun createSocket(socket: Socket, host: String?, port: Int, autoClose: Boolean): Socket =
            restrict(delegate.createSocket(socket, host, port, autoClose))
        override fun createSocket(host: String, port: Int): Socket = restrict(delegate.createSocket(host, port))
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            restrict(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress, port: Int): Socket = restrict(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            restrict(delegate.createSocket(address, port, localAddress, localPort))
    }
}

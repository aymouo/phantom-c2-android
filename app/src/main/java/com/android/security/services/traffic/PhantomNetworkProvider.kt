package com.android.security.services.traffic

import okhttp3.ConnectionSpec
import okhttp3.CipherSuite
import okhttp3.OkHttpClient
import okhttp3.TlsVersion
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

object PhantomNetworkProvider {

    val sslContext: SSLContext = SSLContext.getInstance("TLS")
    val trustManager: X509TrustManager

    @Volatile private var initialized = false

    val client: OkHttpClient by lazy { newBuilder().build() }

    fun newBuilder(): OkHttpClient.Builder {
        ensureInitialized()
        return OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .connectionSpecs(DEFAULT_SPECS)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
    }

    fun initialize() {
        if (initialized) return
        sslContext.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        SSLContext.setDefault(sslContext)
        initialized = true
    }

    private fun ensureInitialized() {
        if (!initialized) initialize()
    }

    private val DEFAULT_SPECS = listOf(
        ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS)
            .cipherSuites(
                CipherSuite.TLS_AES_128_GCM_SHA256,
                CipherSuite.TLS_AES_256_GCM_SHA384,
                CipherSuite.TLS_CHACHA20_POLY1305_SHA256,
                CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256,
                CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
                CipherSuite.TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256,
                CipherSuite.TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256,
                CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384,
                CipherSuite.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384
            )
            .tlsVersions(TlsVersion.TLS_1_2, TlsVersion.TLS_1_3)
            .build(),
        ConnectionSpec.CLEARTEXT
    )

    init {
        trustManager = object : X509TrustManager {
            override fun checkClientTrusted(certs: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(certs: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
    }
}

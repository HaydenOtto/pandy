package io.github.gccammelli.pandy

import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PrinterTrustTest {
    private fun store() = testKeyStore()
    private fun trust(store: KeyStore) = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        .trustManagers.filterIsInstance<X509TrustManager>().single()

    @Test fun printerSerialIsCheckedAfterTheCertificateChain() {
        val store = store()
        val chain = arrayOf(store.getCertificate("test-peer") as X509Certificate)
        val base = trust(store)
        val manager = serialTrustManager(base, "PANDY-TEST")
        manager.checkServerTrusted(chain, "RSA") // Serial matching is deliberately case insensitive.
        assertEquals(base.acceptedIssuers.toList(), manager.acceptedIssuers.toList())
        manager.checkClientTrusted(chain, "RSA")
        val wrongPrinter = serialTrustManager(base, "ANOTHER-PRINTER")
        assertTrue(assertFailsWith<CertificateException> { wrongPrinter.checkServerTrusted(chain, "RSA") }.message!!.contains("ANOTHER-PRINTER"))
        val unrelatedCa = trust(KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) })
        assertFailsWith<CertificateException> {
            serialTrustManager(unrelatedCa, "pandy-test").checkServerTrusted(chain, "RSA")
        }
    }

    // Optional read-only smoke test. No MQTT login, camera request, or printer command is sent.
    @Test fun localH3cAuthenticatesWithTheProductionSocketFactory() = runBlocking<Unit> {
        val host = System.getenv("H3C_TEST_HOST") ?: return@runBlocking
        val serial = requireNotNull(System.getenv("H3C_TEST_SERIAL"))
        @Suppress("UNCHECKED_CAST")
        val provider = Class.forName("org.jetbrains.compose.resources.AndroidContextProvider") as Class<android.content.ContentProvider>
        org.robolectric.Robolectric.buildContentProvider(provider).create()
        for (port in listOf(8883, 322)) {
            val socket = BambuTls.factory(serial).createSocket() as javax.net.ssl.SSLSocket
            socket.use {
                it.soTimeout = 5000
                it.connect(java.net.InetSocketAddress(host, port), 5000)
                it.startHandshake()
                assertTrue(it.session.isValid)
            }
        }
    }

    @Test fun bundledAuthoritiesIncludeTheH3cIssuer() = runBlocking {
        @Suppress("UNCHECKED_CAST")
        val provider = Class.forName("org.jetbrains.compose.resources.AndroidContextProvider") as Class<android.content.ContentProvider>
        org.robolectric.Robolectric.buildContentProvider(provider).create()
        BambuTls.factory("32XTEST00000000")
        val manager = BambuTls::class.java.getDeclaredField("trust").apply { isAccessible = true }.get(null) as X509TrustManager
        assertTrue(manager.acceptedIssuers.any { it.subjectX500Principal.name.contains("CN=BBL Device CA N10,") })
    }

    @Test fun productionFactoriesLoadBundledAuthoritiesAndReuseThePrinterContext() = runBlocking {
        @Suppress("UNCHECKED_CAST")
        val provider = Class.forName("org.jetbrains.compose.resources.AndroidContextProvider") as Class<android.content.ContentProvider>
        org.robolectric.Robolectric.buildContentProvider(provider).create()
        val first = BambuTls.factory("COVERAGE-TEST-ONLY")
        assertSame(first, BambuTls.factory("COVERAGE-TEST-ONLY"))
        assertTrue("TLSv1.2" in BambuTls.sslContexts.getValue("COVERAGE-TEST-ONLY").supportedSSLParameters.protocols)
    }
}

package app.supervpn.android

import app.supervpn.android.data.AppData
import app.supervpn.android.data.SubscriptionException
import app.supervpn.android.data.SubscriptionFetcher
import app.supervpn.android.data.planImport
import app.supervpn.android.data.refreshSource
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Real TLS handshakes against a disposable, loopback-only HTTPS subscription. */
class SubscriptionHttpsTest {
    companion object {
        private const val original = "socks5://one.invalid:1080#primary"
        private val identity by lazy { createIdentity() }
        private fun createIdentity(vararg options: String): Pair<SSLContext, String> {
            val directory = Files.createTempDirectory("subscription-tls-")
            val file = directory.resolve("local.p12")
            val password = UUID.randomUUID().toString()
            try {
                val executable = if (File.separatorChar == '\\') "keytool.exe" else "keytool"
                val keytool = File(System.getProperty("java.home"), "bin/$executable")
                val process = ProcessBuilder(
                    keytool.absolutePath, "-genkeypair", "-noprompt", "-alias", "loopback",
                    "-storetype", "PKCS12", "-keystore", file.toString(), "-storepass:env", "LOCAL_TLS_PASSWORD",
                    "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "2",
                    "-dname", "CN=loopback.invalid", "-ext", "SAN=ip:127.0.0.1", "-ext", "EKU=serverAuth",
                    *options,
                ).apply {
                    environment()["LOCAL_TLS_PASSWORD"] = password
                    redirectErrorStream(true)
                }.start()
                val diagnostic = process.inputStream.bufferedReader().use { it.readText() }
                check(process.waitFor() == 0) { diagnostic }
                val keys = KeyStore.getInstance("PKCS12")
                Files.newInputStream(file).use { keys.load(it, password.toCharArray()) }
                val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                managers.init(keys, password.toCharArray())
                val tls = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
                val fingerprint = MessageDigest.getInstance("SHA-256").digest(keys.getCertificate("loopback").encoded)
                    .joinToString("") { "%02X".format(it) }
                return tls to fingerprint
            } finally {
                Files.deleteIfExists(file)
                Files.deleteIfExists(directory)
            }
        }
    }

    private val requests = CopyOnWriteArrayList<String>()
    private lateinit var server: SSLServerSocket
    private lateinit var worker: Thread
    @Volatile private var redirectPort = 0
    private val base get() = "https://127.0.0.1:${server.localPort}"
    private val pin get() = identity.second

    @Before fun startServer() {
        server = identity.first.serverSocketFactory.createServerSocket(
            0, 8, InetAddress.getByName("127.0.0.1"),
        ) as SSLServerSocket
        worker = thread(isDaemon = true, name = "loopback-subscription") {
            while (!server.isClosed) {
                try {
                    server.accept().use(::serve)
                } catch (_: IOException) {
                    // A rejected certificate or a probe may close before sending a request.
                }
            }
        }
    }

    private fun serve(client: Socket) {
        client.soTimeout = 3000
        val input = client.getInputStream().bufferedReader(Charsets.US_ASCII)
        val path = input.readLine()?.substringAfter(' ')?.substringBefore(' ') ?: return
        val headers = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        val fallback = headers.any { it.startsWith("User-Agent: Clash", ignoreCase = true) }
        if (path != "/") requests.add(if (fallback) "$path:metadata" else path)
        fun reply(status: String, body: String = "", extra: String = "") {
            val bytes = body.toByteArray()
            val response = "HTTP/1.1 $status\r\n${extra}Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
            client.getOutputStream().write(response.toByteArray(Charsets.US_ASCII) + bytes)
        }
        when {
            path == "/" -> reply("204 No Content")
            path == "/redirect" -> reply(
                "302 Found", extra = "Location: http://127.0.0.1:${server.localPort}/forbidden\r\n",
            )
            path == "/cross-origin" -> reply(
                "302 Found", extra = "Location: https://127.0.0.1:$redirectPort/forbidden\r\n",
            )
            fallback && path == "/unavailable" -> reply("503 Service Unavailable")
            fallback && path == "/body" -> reply("200 OK", """
                proxies:
                  - { name: "剩余流量：10.9 GB", type: vmess }
                  - { name: "套餐到期：2028年1月2日", type: vmess }
            """.trimIndent())
            else -> {
                val info = if (fallback || path == "/complete") {
                    "Subscription-Userinfo: upload=1; download=2\r\n" +
                        "Subscription-Userinfo: total=100; expire=1893456000\r\n"
                } else ""
                reply("200 OK", if (fallback) "socks5://other.invalid:1080#alternate" else original, info)
            }
        }
    }

    @After fun stopServer() {
        if (::server.isInitialized) server.close()
        if (::worker.isInitialized) worker.join(4000)
    }

    @Test fun firstImportAutomaticallyPinsAndReusesTheCertificateForThisSubscriptionOnly() {
        val url = "$base/complete"
        val plan = AppData().planImport(url, "", false)
        val source = plan.subscription!!
        val saved = AppData.fromJson(AppData().refreshSource(source, plan.nodes).toJson())
        assertEquals(pin, saved.subscriptions.single().tlsFingerprint)
        val again = saved.planImport(url, "", false).subscription!!
        assertEquals(source.id, again.id)
        assertEquals(pin, again.tlsFingerprint)
        assertThrows(SubscriptionException::class.java) { SubscriptionFetcher.fetchWithMetadata("$base/other") }
        assertEquals(listOf("/complete", "/complete"), requests.toList())
    }

    @Test fun changedPinNeverSilentlyReplacesTrustOrSendsThePath() {
        assertThrows(SubscriptionException::class.java) {
            SubscriptionFetcher.fetchWithMetadata("$base/private", "0".repeat(64))
        }
        assertThrows(SubscriptionException::class.java) {
            SubscriptionFetcher.fetchWithMetadata("$base/private", "0".repeat(64), firstImport = true)
        }
        assertTrue(requests.isEmpty())
    }

    @Test fun reimportNeverDowngradesAnExistingSystemTrustedSourceOrChangesItsPin() {
        val url = "$base/complete"
        val source = AppData().planImport(url, "", false).subscription!!
        for (previous in listOf(null, "0".repeat(64))) {
            val data = AppData(subscriptions = listOf(source.copy(tlsFingerprint = previous)))
            assertThrows(SubscriptionException::class.java) { data.planImport(url, "", false) }
            assertThrows(SubscriptionException::class.java) { data.planImport("$url#alias", "", false) }
            assertEquals(previous, data.subscriptions.single().tlsFingerprint)
        }
        assertEquals(listOf("/complete"), requests.toList())
    }

    @Test fun firstImportNeverExtendsTrustToARedirectedPort() {
        identity.first.serverSocketFactory.createServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { other ->
            redirectPort = other.localPort
            val listener = thread(isDaemon = true) {
                try {
                    other.accept().use(::serve)
                } catch (_: IOException) {
                    // An untrusted connection should close before reaching the HTTP handler.
                }
            }
            assertThrows(SubscriptionException::class.java) { AppData().planImport("$base/cross-origin", "", false) }
            listener.join(4000)
            assertEquals(listOf("/cross-origin"), requests.toList())
        }
    }

    @Test fun expiredSelfSignedCertificateCannotBeLearned() {
        val expired = createIdentity("-startdate", "-4d").first
        expired.serverSocketFactory.createServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { other ->
            val listener = thread(isDaemon = true) {
                repeat(2) {
                    try {
                        other.accept().use(::serve)
                    } catch (_: IOException) {
                        // Both system validation and the self-signed probe should fail.
                    }
                }
            }
            val url = "https://127.0.0.1:${other.localPort}/private"
            val error = assertThrows(SubscriptionException::class.java) { AppData().planImport(url, "", false) }
            assertTrue(error.message.orEmpty().contains("证书"))
            listener.join(4000)
            assertTrue(requests.isEmpty())
        }
    }

    @Test fun compatibilityHeadersSupplementTheOriginalBodyWithoutReplacingNodes() {
        val payload = SubscriptionFetcher.fetchWithMetadata("$base/partial", pin)
        assertEquals(original, payload.body)
        assertEquals(97L, payload.usage?.remaining)
        assertEquals(1893456000L, payload.usage?.expire)
        assertEquals(listOf("/partial", "/partial:metadata"), requests.toList())
    }

    @Test fun optionalClashBodyOnlySupplementsMetadataEvenWithUnsupportedProxyTypes() {
        val plan = AppData().planImport("$base/body", "", false)
        assertEquals("primary", plan.nodes.single().name)
        assertEquals("10.9 GB", plan.subscription?.usage?.remainingText)
        assertEquals("2028年1月2日", plan.subscription?.usage?.expiryText)
    }

    @Test fun failedOptionalMetadataDoesNotDiscardTheOriginalImport() {
        val plan = AppData().planImport("$base/unavailable", "", false)
        assertEquals("primary", plan.nodes.single().name)
        assertNull(plan.subscription!!.usage)
        assertEquals(listOf("/unavailable", "/unavailable:metadata"), requests.toList())
    }

    @Test fun downgradeRedirectIsRejected() {
        val error = assertThrows(SubscriptionException::class.java) {
            SubscriptionFetcher.fetchWithMetadata("$base/redirect", pin)
        }
        assertTrue(error.message.orEmpty().contains("HTTPS"))
        assertEquals(listOf("/redirect"), requests.toList())
    }

    @Test fun aMatchingPinCannotAuthorizeTheWrongHostname() {
        val error = assertThrows(SubscriptionException::class.java) {
            SubscriptionFetcher.fetchWithMetadata("https://localhost:${server.localPort}/private", pin)
        }
        assertThrows(SubscriptionException::class.java) {
            AppData().planImport("https://localhost:${server.localPort}/private", "", false)
        }
        assertTrue(error.message.orEmpty().contains("证书"))
        assertTrue(requests.isEmpty())
    }
}

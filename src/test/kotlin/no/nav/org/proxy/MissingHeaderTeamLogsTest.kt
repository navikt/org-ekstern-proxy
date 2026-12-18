package no.nav.org.proxy

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.util.LogbackMDCAdapter
import ch.qos.logback.core.read.ListAppender
import ch.qos.logback.core.status.Status.ERROR
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import net.logstash.logback.appender.LogstashTcpSocketAppender
import org.http4k.core.Method.POST
import org.http4k.core.Request
import org.http4k.core.Status.Companion.BAD_REQUEST
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Path
import java.time.Duration

class MissingHeaderTeamLogsTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `missing proxy headers preserve local capture and emit only safe fields to Team Logs`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { receiver ->
            receiver.soTimeout = 5_000
            withTeamLogs(receiver.localPort) { context ->
                val root = context.getLogger(Logger.ROOT_LOGGER_NAME)
                val ordinaryLogs = ListAppender<ILoggingEvent>().apply { start() }
                root.addAppender(ordinaryLogs)
                assertFalse(root.iteratorForAppenders().asSequence().any { it is LogstashTcpSocketAppender })
                context.mdcAdapter.put("request_fixture", "not-for-team-logs-mdc")
                val missingHeaderFile = directory.resolve("missingheader").toFile()
                val api = Application.api(missingHeaderFile, context.getLogger("team-logs-logger"))
                val cases = listOf(
                    emptyList<Pair<String, String>>() to listOf(false, false, false),
                    listOf(
                        "Target-App" to "not-for-team-logs-target",
                        "AUTHORIZATION" to "Bearer not-for-team-logs-token",
                    ) to listOf(true, false, true),
                    listOf("Target-Client-Id" to "not-for-team-logs-client-id") to listOf(false, true, false),
                )

                receiver.accept().use { connection ->
                    connection.soTimeout = 5_000
                    val logs = connection.getInputStream().bufferedReader()
                    for ([headers, present] in cases) {
                        val request = Request(POST, "/fixture?detail=not-for-team-logs-query")
                            .headers(headers + ("Cookie" to "not-for-team-logs-cookie"))
                            .body("not-for-team-logs-body")
                        val response = api(request)
                        assertEquals(BAD_REQUEST, response.status)
                        assertEquals("Proxy: Bad request - missing header", response.bodyString())
                        assertTrue(missingHeaderFile.readText().contains("not-for-team-logs-query"))

                        val logLine = logs.readLine()
                        assertFalse(logLine.contains("not-for-team-logs"))
                        val log = JsonParser.parseString(logLine).asJsonObject
                        assertEquals(JsonPrimitive("proxy_missing_required_header"), log["event"])
                        assertEquals(JsonPrimitive(400), log["http_status"])
                        assertEquals(JsonPrimitive("POST"), log["http_method"])
                        assertEquals(
                            mapOf(
                                TARGET_APP to JsonPrimitive(present[0]),
                                TARGET_CLIENT_ID to JsonPrimitive(present[1]),
                                "authorization" to JsonPrimitive(present[2]),
                            ),
                            log.getAsJsonObject("headers_present").asMap(),
                        )
                        assertEquals(JsonPrimitive("org-ekstern-proxy"), log["nais_container_name"])
                        assertEquals(JsonPrimitive("org"), log["nais_namespace_name"])
                    }
                }
                assertTrue(ordinaryLogs.list.isEmpty())
            }
        }
    }

    @Test
    fun `unavailable Team Logs with a full buffer does not block bad request responses`() {
        Socket().use { unservedPort ->
            unservedPort.bind(InetSocketAddress("127.0.0.1", 0))
            withTeamLogs(unservedPort.localPort) { context ->
                val api = Application.api(directory.resolve("missingheader").toFile(), context.getLogger("team-logs-logger"))

                assertTimeoutPreemptively(Duration.ofSeconds(5)) {
                    repeat(8) {
                        assertEquals(BAD_REQUEST, api(Request(POST, "/fixture")).status)
                    }
                }
            }
        }
    }

    private fun withTeamLogs(port: Int, verify: (LoggerContext) -> Unit) {
        val configuration = checkNotNull(javaClass.getResource("/logback.xml")).readText()
            .replace("team-logs.nais-system:5170", "127.0.0.1:$port")
            .replace(
                "</destination>",
                "</destination><ringBufferSize>2</ringBufferSize><shutdownGracePeriod>100 milliseconds</shutdownGracePeriod>",
            )
        val logging = LoggerContext().apply {
            mdcAdapter = LogbackMDCAdapter()
            putProperty("GOOGLE_CLOUD_PROJECT", "test-project")
            putProperty("NAIS_NAMESPACE", "org")
            putProperty("NAIS_POD_NAME", "test-pod")
            putProperty("NAIS_APP_NAME", "org-ekstern-proxy")
            putProperty("request_fixture", "not-for-team-logs-context")
        }
        try {
            JoranConfigurator().apply { context = logging }.doConfigure(configuration.byteInputStream())
            val errors = logging.statusManager.copyOfStatusList.filter { it.effectiveLevel >= ERROR }
            assertTrue(errors.isEmpty()) { errors.joinToString("\n") }
            verify(logging)
        } finally {
            logging.stop()
        }
    }
}

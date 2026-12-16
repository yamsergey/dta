package io.yamsergey.dta.mcp

import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper
import io.modelcontextprotocol.server.McpServer
import io.modelcontextprotocol.server.McpSyncServer
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider
import io.yamsergey.dta.client.DaemonLauncher
import io.yamsergey.dta.client.VersionInfo
import io.yamsergey.dta.protocol.ops.DaemonMethods
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.serialization.json.jsonObject
import jakarta.servlet.DispatcherType
import jakarta.servlet.Filter
import jakarta.servlet.FilterChain
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import kotlinx.coroutines.runBlocking
import org.eclipse.jetty.ee11.servlet.FilterHolder
import org.eclipse.jetty.ee11.servlet.ServletContextHandler
import org.eclipse.jetty.ee11.servlet.ServletHolder
import org.eclipse.jetty.server.Server
import org.eclipse.jetty.server.ServerConnector
import org.eclipse.jetty.util.thread.QueuedThreadPool
import tools.jackson.databind.json.JsonMapper
import java.net.BindException
import java.security.MessageDigest
import java.util.EnumSet

/** The port is taken by another process. */
class PortInUseException(val port: Int) : Exception("port $port is in use")

/**
 * DTA's tools over MCP Streamable HTTP (feature 009 US4, contract agent-server.md), hosted by the
 * Android Studio plugin: `http://127.0.0.1:<port>/mcp`, loopback only, every request carrying
 * `Authorization: Bearer <credential>`. The tools are the stdio server's ([McpServerSpecs]); the
 * server is a daemon client like any other.
 */
class McpHttpServer(
    val port: Int,
    private val credential: String,
    private val connect: suspend () -> DaemonLauncher.Connected,
    /** The environment `DTA_MCP_MAX_BYTES` is read from (077 A3: the same bound as the stdio server). */
    env: Map<String, String> = System.getenv(),
    private val bound: ResultBound = ResultBound.fromEnv(env),
    private val log: (String) -> Unit = {},
    /** The projects `app_run` may run without a `project` argument: the IDE's open Android projects. */
    private val projects: () -> List<java.io.File> = { emptyList() },
    /** D-304: the JDK the IDE builds a project with (its Gradle JDK), for `app_run`'s Gradle; null: the environment's. */
    jdkHost: io.yamsergey.dta.run.JdkHost? = null,
    /** D-304: the Android SDK the IDE uses, for `app_run`'s Gradle when the project and the environment name none. */
    sdkHost: io.yamsergey.dta.run.SdkHost? = null,
    private val runApp: AppRunner = AppRunTool.real(io.yamsergey.dta.protocol.ops.ClientKind.MCP_HTTP, connect, jdkHost, sdkHost),
) {
    val url: String = "http://$HOST:$port$ENDPOINT"

    private var jetty: Server? = null
    private var mcp: McpSyncServer? = null
    private var connection: DaemonConnection? = null

    /** Feature 073: the agent sessions, reported to the daemon whenever the list changes. */
    private val sessions = SessionRegistry()
    private var reported: List<io.yamsergey.dta.protocol.ops.ClientSession> = emptyList()
    private var reporter: java.util.concurrent.ScheduledExecutorService? = null

    /** Tells the daemon the sessions when they differ from the last report. In order: one thread reports. */
    private fun report() {
        val executor = reporter ?: return
        val conn = connection ?: return
        runCatching {
            executor.execute {
                val now = sessions.snapshot()
                val ended = sessions.drainEnded()
                if (now == reported && ended.isEmpty()) return@execute
                reported = now
                val params = DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.ops.ClientSessions.serializer(), io.yamsergey.dta.protocol.ops.ClientSessions(now, url, ended)).jsonObject
                runBlocking { conn.announce(DaemonMethods.CLIENT_SESSIONS, params) }
            }
        }
    }

    /** Starts serving; [PortInUseException] when [port] is taken. */
    @Synchronized
    fun start() {
        check(jetty == null) { "already started" }
        BoundHits.shared.log = log
        // The SDK finds its JSON mapper through ServiceLoader on the context classloader; in the IDE that is not ours.
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        thread.contextClassLoader = McpHttpServer::class.java.classLoader
        try {
            val connection = DaemonConnection(connect, log)
            val tools = McpTools(call = connection::call, bound = bound, unusable = { connection.fatal }, find = connection::find, scratch = io.yamsergey.dta.client.DtaHome.resolve().scratch)
            val cancels = McpCancels(bySession = true)
            val mapper = JacksonMcpJsonMapper(JsonMapper.builder().build())
            val transport = HttpServletStreamableServerTransportProvider.builder().jsonMapper(mapper).mcpEndpoint(ENDPOINT).build()
            val mcp = McpServer.sync(transport)
                .serverInfo("dta", VersionInfo.current().version)
                .instructions(McpTools.INSTRUCTIONS)
                .capabilities(McpServerSpecs.CAPABILITIES)
                .resources(McpGuides.resources())
                .tools(McpServerSpecs.tools(tools, mapper, AppRunTool(runApp, projects), cancels))
                .build()

            val jetty = Server(QueuedThreadPool().apply { name = "dta-agent-server"; isDaemon = true })
            jetty.addConnector(ServerConnector(jetty).apply { host = HOST; port = this@McpHttpServer.port })
            jetty.handler = ServletContextHandler().apply {
                addFilter(FilterHolder(BearerFilter(credential)), "/*", EnumSet.of(DispatcherType.REQUEST))
                addFilter(FilterHolder(ObservingFilter(cancels, sessions, ::report)), "/*", EnumSet.of(DispatcherType.REQUEST))
                addServlet(ServletHolder(transport), ENDPOINT)
            }
            try {
                jetty.start()
            } catch (e: Exception) {
                runCatching { jetty.stop() }
                runCatching { mcp.close() }
                if (e.causes().any { it is BindException }) throw PortInUseException(port)
                throw e
            }
            this.jetty = jetty
            this.mcp = mcp
            this.connection = connection
            reported = emptyList()
            reporter = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "dta-agent-sessions").apply { isDaemon = true } }
                .also { it.scheduleWithFixedDelay({ report() }, IDLE_CHECK_SECONDS, IDLE_CHECK_SECONDS, java.util.concurrent.TimeUnit.SECONDS) }
            log("DTA agent server on $url")
        } finally {
            thread.contextClassLoader = previous
        }
    }

    /** Stops serving and releases the port. */
    @Synchronized
    fun stop() {
        runCatching { mcp?.closeGracefully() }
        runCatching { jetty?.stop() }
        reporter?.shutdownNow()
        reporter = null
        connection?.let { runBlocking { it.close() } }
        mcp = null
        jetty = null
        connection = null
    }

    private fun Throwable.causes(): Sequence<Throwable> = generateSequence(this) { it.cause }

    /** Admits only requests with the credential; everything else gets 401 and a plain sentence. */
    private class BearerFilter(credential: String) : Filter {
        private val expected = "Bearer $credential".toByteArray()

        override fun doFilter(request: ServletRequest, response: ServletResponse, chain: FilterChain) {
            val given = (request as HttpServletRequest).getHeader("Authorization")?.toByteArray()
            if (given != null && MessageDigest.isEqual(given, expected)) return chain.doFilter(request, response)
            (response as HttpServletResponse).status = HttpServletResponse.SC_UNAUTHORIZED
            response.contentType = "text/plain; charset=utf-8"
            response.writer.apply { write(UNAUTHORIZED); flush() }
        }
    }

    /** Feature 071: each message a client posts is shown to [cancels] (an agent's cancel stops its call), then served as sent. */
    private class ObservingFilter(private val cancels: McpCancels, private val sessions: SessionRegistry, private val changed: () -> Unit) : Filter {
        override fun doFilter(request: ServletRequest, response: ServletResponse, chain: FilterChain) {
            val http = request as HttpServletRequest
            val session = http.getHeader(SESSION_HEADER)
            if (http.method == "DELETE") {
                chain.doFilter(request, response)
                if (session != null && sessions.end(session)) changed()
                return
            }
            if (http.method != "POST") return chain.doFilter(request, response)
            val body = http.inputStream.readBytes()
            val text = String(body, Charsets.UTF_8)
            cancels.observe(text, session)
            // Feature 073: a request of a known session; its initialize starts one (the session id comes with the answer).
            if (session != null) sessions.touch(session)
            val named = ClientNaming.fromInitialize(text)
            doChain(http, response, chain, body)
            if (named != null) (response as HttpServletResponse).getHeader(SESSION_HEADER)?.let { sessions.start(it, named) }
            changed()
        }

        private fun doChain(http: HttpServletRequest, response: ServletResponse, chain: FilterChain, body: ByteArray) {
            chain.doFilter(object : jakarta.servlet.http.HttpServletRequestWrapper(http) {
                override fun getInputStream(): jakarta.servlet.ServletInputStream {
                    val bytes = java.io.ByteArrayInputStream(body)
                    return object : jakarta.servlet.ServletInputStream() {
                        override fun read(): Int = bytes.read()
                        override fun read(b: ByteArray, off: Int, len: Int): Int = bytes.read(b, off, len)
                        override fun isFinished() = bytes.available() == 0
                        override fun isReady() = true
                        override fun setReadListener(listener: jakarta.servlet.ReadListener) = listener.onAllDataRead()
                    }
                }
                override fun getReader() = java.io.BufferedReader(java.io.InputStreamReader(getInputStream(), Charsets.UTF_8))
                override fun getContentLength() = body.size
                override fun getContentLengthLong() = body.size.toLong()
            }, response)
        }
    }

    companion object {
        const val HOST = "127.0.0.1"
        const val ENDPOINT = "/mcp"
        const val DEFAULT_PORT = 12321
        const val SESSION_HEADER = "Mcp-Session-Id"
        private const val IDLE_CHECK_SECONDS = 30L
        const val UNAUTHORIZED = "DTA agent server: missing or wrong credential"
    }
}

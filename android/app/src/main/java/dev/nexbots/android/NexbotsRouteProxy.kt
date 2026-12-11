package dev.nexbots.android

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.dnsoverhttps.DnsOverHttps
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Restricted loopback CONNECT adapter. Chromium still establishes and validates
 * TLS to the original host. No cookies, credentials or HTTPS requests are decoded.
 * System DNS first; encrypted DNS and a fixed independent relay are fallbacks.
 */
internal class NexbotsRouteProxy(private val host: String, private val relayHost: String) : Closeable {
    init { require(host == "nexbots.pages.dev") }
    private val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    val port = server.localPort
    val relayAvailable = Regex("[a-z0-9-]{1,63}\\.onrender\\.com").matches(relayHost)
    @Volatile var preferRelay = false
    private val closed = AtomicBoolean(false)
    private val slots = Semaphore(24)
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = Executors.newCachedThreadPool()
    private val lookups = Executors.newFixedThreadPool(4)
    private val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(7, TimeUnit.SECONDS).callTimeout(9, TimeUnit.SECONDS).build()
    private val doh = DnsOverHttps.Builder().client(http)
        .url("https://dns.google/dns-query".toHttpUrl())
        .bootstrapDnsHosts(InetAddress.getByName("8.8.8.8"), InetAddress.getByName("8.8.4.4"))
        .includeIPv6(false).build()
    private val relayClient = http.newBuilder().callTimeout(0, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS).pingInterval(25, TimeUnit.SECONDS).build()
    @Volatile private var cachedAddresses: List<InetAddress> = emptyList()
    @Volatile private var cachedAt = 0L

    init {
        workers.execute {
            while (!closed.get()) {
                val local = try { server.accept() } catch (_: Exception) { break }
                if (!slots.tryAcquire()) { local.close(); continue }
                sockets.add(local)
                try {
                    workers.execute {
                        try { handle(local) } catch (_: Exception) {
                            // The browser receives a normal failed connection and can retry.
                        } finally {
                            sockets.remove(local); runCatching { local.close() }; slots.release()
                        }
                    }
                } catch (_: Exception) {
                    sockets.remove(local); runCatching { local.close() }; slots.release()
                }
            }
        }
    }

    private fun readHeader(local: Socket): String {
        val out = ByteArrayOutputStream()
        val input = local.getInputStream()
        var last = 0
        while (out.size() < 8192) {
            val n = input.read()
            if (n < 0) break
            out.write(n)
            last = (last shl 8) or n
            if (last == 0x0d0a0d0a) return out.toString("US-ASCII")
        }
        throw IllegalArgumentException("Incomplete CONNECT header")
    }

    private fun response(local: Socket, code: String) {
        local.getOutputStream().apply {
            write(("HTTP/1.1 " + code + "\r\n\r\n").toByteArray(Charsets.US_ASCII)); flush()
        }
    }

    private fun handle(local: Socket) {
        local.soTimeout = 15000
        val line = readHeader(local).substringBefore("\r\n")
        if (!Regex("CONNECT nexbots\\.pages\\.dev:443 HTTP/1\\.[01]", RegexOption.IGNORE_CASE).matches(line)) {
            response(local, "403 Forbidden"); return
        }
        local.soTimeout = 0
        if (preferRelay && relayAvailable && tunnelRelay(local)) return
        val remote = connectDirect()
        if (remote != null) {
            sockets.add(remote)
            try {
                response(local, "200 Connection Established")
                val reverse = workers.submit { copy(remote, local) }
                try { copy(local, remote) } finally {
                    runCatching { remote.close() }; runCatching { local.close() }; reverse.cancel(true)
                }
            } finally { sockets.remove(remote); runCatching { remote.close() } }
            return
        }
        if (relayAvailable && tunnelRelay(local)) return
        response(local, "502 Bad Gateway")
    }

    private fun copy(from: Socket, to: Socket) {
        try { from.getInputStream().copyTo(to.getOutputStream(), 16384) }
        catch (_: Exception) {} finally { runCatching { to.shutdownOutput() }; runCatching { from.shutdownInput() } }
    }

    private fun tryAddresses(ips: List<InetAddress>): Socket? {
        // Prefer IPv4 and bound the time spent on unreachable addresses.
        for (ip in ips.distinct().sortedBy { it.address.size }.take(3)) {
            if (closed.get()) return null
            val s = Socket()
            try {
                s.connect(InetSocketAddress(ip,443), 2500)
                s.tcpNoDelay = true
                return s
            } catch (_: Exception) { runCatching { s.close() } }
        }
        return null
    }

    private fun connectDirect(): Socket? {
        if (System.currentTimeMillis() - cachedAt < 60000 && cachedAddresses.isNotEmpty()) {
            tryAddresses(cachedAddresses)?.let { return it }
        }
        val task = lookups.submit<List<InetAddress>> { Dns.SYSTEM.lookup(host) }
        val system = try { task.get(2500, TimeUnit.MILLISECONDS) } catch (_: Exception) {
            task.cancel(true); emptyList()
        }
        tryAddresses(system)?.let { cachedAddresses = system; cachedAt = System.currentTimeMillis(); return it }
        val encrypted = try { doh.lookup(host) } catch (_: Exception) { emptyList() }
        val result = tryAddresses(encrypted.filterNot { it in system })
        if (result != null) { cachedAddresses = encrypted; cachedAt = System.currentTimeMillis() }
        return result
    }

    /** WebSocket carries only the original encrypted TLS stream, never HTTP secrets. */
    private fun tunnelRelay(local: Socket): Boolean {
        val started = CountDownLatch(1)
        val opened = AtomicBoolean(false)
        val completed = AtomicBoolean(false)
        val ws = relayClient.newWebSocket(Request.Builder()
            .url("wss://" + relayHost + "/v1/nexbots").build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened.set(true); started.countDown()
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!opened.get()) return
                try { local.getOutputStream().write(bytes.toByteArray()); local.getOutputStream().flush() }
                catch (_: Exception) { webSocket.cancel(); runCatching { local.close() } }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                completed.set(true); started.countDown()
                if (opened.get()) runCatching { local.close() }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                completed.set(true); started.countDown()
                if (opened.get()) runCatching { local.close() }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                completed.set(true); started.countDown()
                if (opened.get()) runCatching { local.close() }
            }
        })
        if (!started.await(25, TimeUnit.SECONDS) || !opened.get() || completed.get()) {
            ws.cancel(); return false
        }
        try {
            response(local, "200 Connection Established")
            val buffer = ByteArray(16384)
            val input = local.getInputStream()
            while (!closed.get() && !completed.get()) {
                val count = input.read(buffer)
                if (count < 0) break
                while (ws.queueSize() > 512 * 1024 && !completed.get() && !closed.get()) Thread.sleep(20)
                if (completed.get() || !ws.send(buffer.toByteString(0,count))) break
            }
        } catch (_: Exception) {} finally { ws.cancel() }
        // Once CONNECT was acknowledged, never mix two transports in one TLS stream.
        return true
    }

    override fun close() {
        if (!closed.compareAndSet(false,true)) return
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
        lookups.shutdownNow(); workers.shutdownNow()
        relayClient.dispatcher.cancelAll()
        http.dispatcher.cancelAll()
        relayClient.connectionPool.evictAll()
    }
}

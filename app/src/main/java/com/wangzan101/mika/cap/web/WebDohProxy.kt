package com.wangzan101.mika.cap.web

import android.util.Log
import com.wangzan101.mika.core.net.NetProxy
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/**
 * 本机安全 DNS 代理:给内置浏览器(本进程所有 WebView)用的一条本地 HTTP 代理。
 * WebView 的代理经 androidx.webkit ProxyController 指到这里;这里再按 [NetProxy.sharedDns]
 * (开了 DoH 就走 DoH,前置域名列表照做替换)解析目标主机后建连接:
 * - https 的 CONNECT 隧道:解析后连上,双向转发字节——WebView 自己的 TLS 原样过,SNI 不动;
 * - http 的代理请求(绝对地址):解析、改写成源服务器形式转发。
 * 本机/局域网地址不进这里(代理规则里的 bypass),进来的也按系统解析兜底。
 *
 * 生命周期:需要时由 [WebProxy.apply] 起在 127.0.0.1 的随机端口,设置变了重起;进程退出随线程结束。
 */
object WebDohProxy {
    private const val TAG = "MikaWebDohProxy"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private val threadId = AtomicInteger(0)

    private class Running(val server: ServerSocket, val port: Int, val accept: Thread)

    @Volatile private var running: Running? = null
    private val lock = Any()

    /** 确保代理起着,返回端口;起不了(端口、权限)时为 null。线程安全,只能在后台线程调。 */
    fun ensureStarted(): Int? {
        running?.let { return it.port }
        synchronized(lock) {
            running?.let { return it.port }
            return try {
                val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
                val accept = Thread { acceptLoop(server) }.apply {
                    name = "WebDohProxy-${threadId.incrementAndGet()}"
                    isDaemon = true
                    start()
                }
                val started = Running(server, server.localPort, accept)
                running = started
                started.port
            } catch (e: IOException) {
                Log.w(TAG, "cannot start local DoH proxy: ${e.message}")
                null
            }.also { port -> if (port != null) Log.i(TAG, "local DoH proxy listening on 127.0.0.1:$port") }
        }
    }

    /** 停掉监听(已建立的连接照旧走完);下次 [ensureStarted] 重起。 */
    fun stop() {
        synchronized(lock) {
            running?.let { runCatching { it.server.close() } }
            running = null
        }
    }

    /** 本地代理的 rule 写法,交给 [WebProxy] 生成 ProxyConfig。 */
    fun rule(port: Int): String = "http://127.0.0.1:$port"

    private fun acceptLoop(server: ServerSocket) {
        var backoffMs = 100L
        while (true) {
            val client = try {
                server.accept()
            } catch (e: IOException) {
                // 偶发失败(系统抖动、文件描述符紧张)不当成退出:退避后接着接,代理停了浏览器就全断
                if (server.isClosed) return
                Log.w(TAG, "accept failed: ${e.message}; retrying in ${backoffMs}ms")
                try {
                    Thread.sleep(backoffMs)
                } catch (interrupted: InterruptedException) {
                    return
                }
                backoffMs = (backoffMs * 2).coerceAtMost(2_000L)
                continue
            }
            backoffMs = 100L
            Thread {
                runCatching { handle(client) }
                runCatching { client.close() }
            }.apply {
                name = "WebDohProxy-conn-${threadId.incrementAndGet()}"
                isDaemon = true
                start()
            }
        }
    }

    /** 一条代理连接:读首个请求头,CONNECT 走隧道,别的按明文 HTTP 转发。 */
    private fun handle(client: Socket) {
        client.tcpNoDelay = true
        val input = BufferedInputStream(client.getInputStream())
        val output = client.getOutputStream()
        val head = readHead(input) ?: return
        if (head.first.startsWith("CONNECT ")) {
            handleConnect(head, input, output, client)
        } else {
            handlePlain(head, input, output)
        }
    }

    /** CONNECT 主机:端口 → 解析(DoH/前置域名在 [NetProxy.sharedDns] 里做)→ 连上建隧道。 */
    private fun handleConnect(head: Head, input: InputStream, output: OutputStream, client: Socket) {
        val target = head.first.removePrefix("CONNECT ").trim()
        val host = target.substringBefore(':')
        val port = target.substringAfter(':').toIntOrNull() ?: 443
        val origin = connect(host, port)
        if (origin == null) {
            output.write(badGateway())
            output.flush()
            return
        }
        output.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        output.flush()
        tunnel(input, output, origin, client)
    }

    /** 明文 http 的代理请求:绝对地址改写成源服务器形式转发;请求体有长度就一起转,响应读到对端关闭。 */
    private fun handlePlain(head: Head, input: InputStream, output: OutputStream) {
        val parts = head.first.split(' ')
        if (parts.size < 3 || !parts[1].startsWith("http://")) {
            output.write(badGateway())
            output.flush()
            return
        }
        val url = parts[1]
        val afterScheme = url.removePrefix("http://")
        val authority = afterScheme.substringBefore('/')
        val path = afterScheme.substringAfter('/', "").let { if (it.isEmpty()) "" else "/$it" }
        val host = authority.substringBefore(':')
        val port = authority.substringAfter(':').toIntOrNull() ?: 80
        if (host.isEmpty()) {
            output.write(badGateway())
            output.flush()
            return
        }
        val origin = connect(host, port) ?: run {
            output.write(badGateway())
            output.flush()
            return
        }
        origin.use { socket ->
            val out = socket.getOutputStream()
            val filtered = head.headers.filter {
                val name = it.substringBefore(':').trim().lowercase()
                name !in HOP_BY_HOP
            }.toMutableList()
            // 对源服务器一律按「这连接只服务这一个请求」走,读到关闭为止,不用做 keep-alive 记账
            filtered += "Connection: close"
            val requestText = StringBuilder("${parts[0]} ${path.ifEmpty { "/" }} ${parts[2]}\r\n")
            filtered.forEach { requestText.append(it).append("\r\n") }
            requestText.append("\r\n")
            out.write(requestText.toString().toByteArray(Charsets.ISO_8859_1))

            val contentLength = head.headers.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                ?.substringAfter(':')?.trim()?.toIntOrNull()
            if (contentLength != null && contentLength > 0) copy(input, out, contentLength)
            // 请求体没了 Content-Length 也没分块(普通 GET/HEAD)就到这;带分块体的少见,不再支持,走 502 由上层重试
            out.flush()

            // 响应:源服务器关闭前把字节原样搬给 WebView(带 Connection: close,读到关闭即完整)
            copyUntilEOF(socket.getInputStream(), output)
            output.flush()
        }
    }

    /** 双向隧道:两个方向各一条线程,一边结束就都收尾。 */
    private fun tunnel(input: InputStream, output: OutputStream, origin: Socket, client: Socket) {
        val originIn = origin.getInputStream()
        val originOut = origin.getOutputStream()
        val pump = Thread {
            runCatching { copyUntilEOF(originIn, output) }
            runCatching { client.shutdownOutput() }
            runCatching { origin.close() }
        }.apply { isDaemon = true; start() }
        runCatching { copyUntilEOF(input, originOut) }
        runCatching { origin.shutdownOutput() }
        runCatching { origin.close() }
        runCatching { pump.join(2_000) }
    }

    /** 按 [NetProxy.sharedDns] 解析并连接;多个地址按序试,都连不上为 null。 */
    private fun connect(host: String, port: Int): Socket? {
        val addresses = try {
            NetProxy.sharedDns.lookup(host)
        } catch (e: IOException) {
            emptyList()
        }
        for (address in addresses) {
            try {
                val socket = Socket()
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS)
                return socket
            } catch (_: IOException) {
                // 换下一个地址
            }
        }
        return null
    }

    /** 一个请求头:首行和随后的各行(含 CRLF 之前的全部字节)。 */
    private class Head(val first: String, val headers: List<String>)

    /** 读请求头(到空行);连接上来就读不到东西时为 null。 */
    private fun readHead(input: InputStream): Head? {
        val lines = mutableListOf<String>()
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) break
            lines += line
            if (lines.size > 200) return null
        }
        if (lines.isEmpty()) return null
        return Head(lines.first(), lines.drop(1))
    }

    /** 按字节读到行尾(不含 CRLF/LF);流结束为 null。
     *  缓冲必须足够大:Chromium 的 User-Agent/Cookie 等请求头一行轻松几百字节,缓冲太小会让
     *  readHead 拿不到头、整条连接一个字节都不回就关闭——浏览器一律报 net::ERR_EMPTY_RESPONSE(一开 DoH 全站打不开的根因)。
     *  超过 64KB 的行按异常处理:丢弃该行剩余字节,返回已读到的部分(CONNECT 隧道只用首行,不受影响)。 */
    private fun readLine(input: InputStream): String? {
        val bytes = ByteArray(64 * 1024)
        var size = 0
        var overflow = false
        while (true) {
            val b = input.read()
            if (b < 0) return if (size == 0) null else String(bytes, 0, size, Charsets.ISO_8859_1)
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (size < bytes.size) bytes[size++] = b.toByte() else overflow = true
            }
        }
        if (overflow) Log.w(TAG, "request header line over ${bytes.size} bytes, truncated")
        return String(bytes, 0, size, Charsets.ISO_8859_1)
    }

    private fun copy(input: InputStream, output: OutputStream, length: Int) {
        val buffer = ByteArray(64 * 1024)
        var remaining = length
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (count < 0) return
            output.write(buffer, 0, count)
            remaining -= count
        }
    }

    private fun copyUntilEOF(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return
            output.write(buffer, 0, count)
        }
    }

    private fun badGateway(): ByteArray =
        "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            .toByteArray(Charsets.ISO_8859_1)

    private val HOP_BY_HOP = setOf("connection", "proxy-connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailer", "transfer-encoding")
}

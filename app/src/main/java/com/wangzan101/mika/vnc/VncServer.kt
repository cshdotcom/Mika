package com.wangzan101.mika.vnc

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.Deflater
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * VNC(RFB 3.8)服务器:在同一进程里把手机画面发给远程的 VNC 客户端、把客户端的鼠标键盘转成无障碍操作。
 *
 * 画面走 [VncCapture](与 AI 的主屏通道共用同一份录屏授权,不重复要权限);输入走 [VncInput](无障碍手势与 SET_TEXT)。
 * 每个客户端连接一条独立线程,经典的一问一答节奏:客户端请求一帧、服务器送一帧,自然限速、也最省电。
 *
 * 协议要点(按 RFB 3.8 规范;老客户端自动落回 3.3 的握手):
 * - 安全:没设密码时列表里只给 None;设了密码给 VNC-Auth(DES 挑战应答,密码最多取 8 字节、按位反转成 DES 密钥)。
 * - 编码:像素一律 32bpp 0RGB888,字节序写成 R,G,B,0xFF(客户端按位移自解);矩形用 Raw(0) 或 Zlib(6),
 *   Zlib 每个矩形独立成流,逐块压缩;旋转/改尺寸用 DesktopSize 伪矩形(0x100)通知客户端改画布,不认识的客户端断线重连。
 * - 增量刷新:32 像素瓦片与上一帧比,脏瓦片拼成横条发送;脏得太多就整幅发一条,省海量小矩形的开销。
 *
 * 「真实监听」的保证:accept 偶发失败(端口被扫、系统抖动)不退出循环,缓一口气接着接;每次 [start] 之后
 * 自己连一回 127.0.0.1:port 把握手横幅读回来,证明确实能接受新连接,结果经 [Listener.onListenVerified] 告知服务层。
 */
class VncServer(
    private val context: Context,
    private val capture: VncCapture,
    private val input: VncInput,
    private val config: () -> VncConfig,
    private val listener: Listener? = null,
) {
    /** 服务层关心的两件事:端口真实可连核实过了;客户端数变了(悬浮窗据此在录屏画面里避让)。 */
    interface Listener {
        fun onListenVerified(port: Int, verified: Boolean) {}
        fun onClients(count: Int) {}
    }

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val sessions = CopyOnWriteArrayList<Session>()
    @Volatile private var listenPort = -1

    /** 在 [port] 上开始接受连接;已在听就先关旧的。端口被占等失败如实返回 false。 */
    @Synchronized fun start(port: Int): Boolean {
        stop()
        val socket = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port), 4)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "cannot listen on $port: ${t.javaClass.simpleName}")
            return false
        }
        return try {
            serverSocket = socket
            listenPort = port
            acceptThread = Thread({ acceptLoop(socket) }, "vnc-accept").apply { start() }
            Log.i(TAG, "listening on $port")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "accept thread failed: ${t.javaClass.simpleName}")
            runCatching { socket.close() }
            serverSocket = null
            listenPort = -1
            false
        }.also { started -> if (started) verifyListening(port) }
    }

    /**
     * 核实端口真的在听:自己连一回 127.0.0.1:[port]、把 RFB 版本横幅读回来,才算「接受新连接」整条链路都通。
     * 读回横幅后立刻断开;服务端那头是一次握手了一半的会话,读完 eof 自己收掉,对客户端计数无感。
     */
    private fun verifyListening(port: Int) {
        Thread({
            val ok = runCatching {
                java.net.Socket().use { probe ->
                    probe.soTimeout = VERIFY_TIMEOUT_MS
                    probe.connect(InetSocketAddress("127.0.0.1", port), VERIFY_TIMEOUT_MS)
                    val banner = ByteArray(PROTOCOL_VERSION.size)
                    java.io.DataInputStream(probe.getInputStream()).readFully(banner)
                    banner.decodeToString().startsWith("RFB ")
                }
            }.getOrElse {
                Log.w(TAG, "listen self-check on $port failed: ${it.javaClass.simpleName}")
                false
            }
            if (serverSocket?.isClosed == false) {
                Log.i(TAG, "listen self-check on $port: ${if (ok) "verified" else "failed"}")
                listener?.onListenVerified(port, ok)
            }
        }, "vnc-verify").apply { isDaemon = true }.start()
    }

    /** 停掉服务器:不再接受连接、所有客户端断开。 */
    @Synchronized fun stop() {
        val socket = serverSocket
        serverSocket = null
        val thread = acceptThread
        acceptThread = null
        listenPort = -1
        runCatching { socket?.close() }
        sessions.forEach { it.close() }
        sessions.clear()
        thread?.let { runCatching { it.interrupt() } }
        listener?.onClients(0)
    }

    fun port(): Int = listenPort

    fun clientCount(): Int = sessions.count { it.isAlive && it.handshaked }

    private fun acceptLoop(socket: ServerSocket) {
        var backoffMs = ACCEPT_RETRY_MS
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (t: Throwable) {
                // 偶发失败(端口被扫一下、系统抖一下)不当成退出:缓一口气接着接,
                // 否则服务挂着「监听中」却谁也连不上——正是「启动后连不上」的根子
                if (socket.isClosed || serverSocket == null) return
                Log.w(TAG, "accept failed: ${t.javaClass.simpleName}; retrying in ${backoffMs}ms")
                try {
                    Thread.sleep(backoffMs)
                } catch (interrupted: InterruptedException) {
                    return
                }
                backoffMs = (backoffMs * 2).coerceAtMost(ACCEPT_RETRY_MAX_MS)
                continue
            }
            if (serverSocket == null) {
                runCatching { client.close() }
                return
            }
            backoffMs = ACCEPT_RETRY_MS
            val session = Session(client)
            sessions.add(session)
            session.start()
            notifyClients()
        }
    }

    private fun notifyClients() {
        listener?.onClients(sessions.count { it.isAlive && it.handshaked })
    }

    /** 一个远程客户端:握手完成后进入消息循环,画面按请求推送;线程结束前把自己从列表里摘掉。 */
    private inner class Session(private val socket: java.net.Socket) : Thread("vnc-session") {
        private lateinit var fromClient: DataInputStream
        private lateinit var toClient: DataOutputStream
        /** 客户端声明支持的编码;Raw 恒可用。 */
        private var zlibOk = false
        private var desktopSizeOk = false
        /** 客户端用哪个伪编码值声明的改画布能力:回复就用它声明的那个(RFC 6143/LibVNCServer 是
         *  -223;0x100 是本服务端早前的自造值,老版本自家测试客户端用——两头都认,回复跟着客户端走)。 */
        private var desktopSizeEncoding = ENC_DESKTOP_SIZE
        /** 客户端经 SetPixelFormat 设的像素格式;没设过用服务器默认(droidVNC-NG 的 LibVNCServer 同样尊重客户端的选择)。 */
        private var clientFormat = DEFAULT_FORMAT
        /** 本会话告知客户端的画布尺寸;与捕获帧不符时先发 DesktopSize 通知。 */
        private var fbW = -1
        private var fbH = -1
        /** 上一帧已发的像素,供增量比对;为 null 表示下一帧整幅发。 */
        private var lastSent: IntArray? = null
        private val deflater = Deflater(3)
        @Volatile private var closed = false
        /** 握手完整走完了才算一个真客户端:自检探针只读横幅就断开,不能算「有客户端在」、不该触发浮层避让。 */
        @Volatile var handshaked = false

        fun close() {
            closed = true
            runCatching { socket.close() }
        }

        override fun run() {
            try {
                // 握手阶段限时:连上却不说 RFB 话的(端口扫描、卡死的客户端)不能永远占着「有客户端」的名额
                socket.soTimeout = HANDSHAKE_TIMEOUT_MS
                socket.keepAlive = true
                socket.tcpNoDelay = true
                fromClient = DataInputStream(socket.getInputStream().buffered(16 * 1024))
                toClient = DataOutputStream(socket.getOutputStream().buffered(64 * 1024))
                handshake()
                handshaked = true
                notifyClients()
                // 握手完了放开等待:客户端可以长时间只看不要帧,只在系统报连接断了时才结束
                socket.soTimeout = IDLE_TIMEOUT_MS
                serve()
            } catch (t: Throwable) {
                Log.i(TAG, "session ended: ${t.javaClass.simpleName}")
                // 会话以非 IO 异常收场(协议解析、压缩、数组越界这类服务端自己的错):完整堆栈进错误日志
                // (Debug 模式开着才记),「连着连着被意外关」从此有据可查;IO 异常=客户端断线,不算错。
                if (t !is java.io.IOException) {
                    runCatching { com.wangzan101.mika.log.ErrorLog.capture(context, "vnc", "client session ended unexpectedly", t) }
                }
            } finally {
                close()
                sessions.remove(this)
                notifyClients()
            }
        }

        private fun handshake() {
            toClient.write(PROTOCOL_VERSION)
            toClient.flush()
            val clientVersion = ByteArray(12)
            readFully(clientVersion)
            val text = clientVersion.decodeToString()
            // RFB 003.008\n:「RFB 」占 0-3,major 4-6,「.」在 7,minor 8-10。之前读偏了一位
            // (把 ".00" 当 minor,解不出来落到 3),所有 3.7/3.8 客户端都被按 3.3 应答,握手字节流整个错位。
            val major = text.substring(4, 7).trimStart('0').ifEmpty { "3" }.toIntOrNull() ?: 3
            val minor = text.substring(8, 11).trimStart('0').ifEmpty { "3" }.toIntOrNull() ?: 3
            if (major != 3) throw IOException("unsupported RFB major $major")
            val rfbMinor = minor.coerceAtMost(8)
            val password = config().password
            if (rfbMinor >= 7) {
                if (password.isNullOrEmpty()) {
                    toClient.writeByte(1)
                    toClient.writeByte(SECURITY_NONE)
                } else {
                    toClient.writeByte(1)
                    toClient.writeByte(SECURITY_VNC_AUTH)
                }
                toClient.flush()
                val choice = fromClient.read()
                when (choice) {
                    SECURITY_NONE -> if (rfbMinor >= 8) toClient.writeInt(0)
                    SECURITY_VNC_AUTH -> vncAuth(password, rfbMinor)
                    else -> throw IOException("unsupported security type $choice")
                }
                toClient.flush()
            } else {
                // 3.3 的握手:服务器直接给一个 u32 安全类型
                if (password.isNullOrEmpty()) {
                    toClient.writeInt(SECURITY_NONE)
                } else {
                    toClient.writeInt(SECURITY_VNC_AUTH)
                    vncAuth(password, rfbMinor)
                }
                toClient.flush()
            }
            // ClientInit:1 字节共享标志(忽略),回 ServerInit
            fromClient.read()
            val frame = capture.snapshot()
            // 尺寸至少 1:极端情况下拿不到屏幕度量时会算出 0x0,真客户端当成协议错直接断——
            // 宁可给 1x1 让连接活着,帧来了再走 DesktopSize 改画布
            val w = (frame?.w ?: capture.expectedWidth).coerceAtLeast(1)
            val h = (frame?.h ?: capture.expectedHeight).coerceAtLeast(1)
            fbW = w
            fbH = h
            toClient.writeShort(w)
            toClient.writeShort(h)
            toClient.write(PIXEL_FORMAT)
            val name = "Mika".toByteArray(Charsets.ISO_8859_1)
            toClient.writeInt(name.size)
            toClient.write(name)
            toClient.flush()
        }

        /** DES 挑战应答:密码按 VNC 规则(至多 8 字节、逐字节位反转)当密钥加密 16 字节挑战,比对客户端的应答。 */
        private fun vncAuth(password: String, rfbMinor: Int) {
            val challenge = ByteArray(16)
            SecureRandom().nextBytes(challenge)
            toClient.write(challenge)
            toClient.flush()
            val response = ByteArray(16)
            readFully(response)
            val ok = runCatching {
                val cipher = Cipher.getInstance("DES/ECB/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(vncKey(password), "DES"))
                cipher.doFinal(challenge).contentEquals(response)
            }.getOrDefault(false)
            // 认证结果字 3.7/3.8 都要回;失败原因文本的长度字只有 3.8 要(这里给零长)。
            // 抛异常断线前必须先 flush:结果字还在 64K 缓冲里没发出去的话,客户端收不到「认证失败」、只能干等到超时
            toClient.writeInt(if (ok) 0 else 1)
            if (!ok && rfbMinor >= 8) toClient.writeInt(0)
            toClient.flush()
            if (!ok) throw IOException("vnc auth failed")
        }

        private fun serve() {
            while (!closed) {
                val type = try {
                    fromClient.read()
                } catch (t: SocketException) {
                    break
                }
                if (type < 0) break
                when (type) {
                    MSG_SET_PIXEL_FORMAT -> {
                        // 客户端换像素格式:照它说的发(RFB 规范要求;不理会的话客户端改了格式就拿到错位颜色);
                        // 换格式后上一帧的差量缓存作废
                        skipFully(3)
                        val format = ByteArray(16)
                        readFully(format)
                        parseFormat(format)?.let {
                            clientFormat = it
                            lastSent = null
                        }
                    }
                    MSG_SET_ENCODINGS -> {
                        skipFully(1)
                        val count = fromClient.readShort().toInt()
                        repeat(maxOf(0, count)) {
                            val encoding = fromClient.readInt()
                            if (encoding == ENC_ZLIB) zlibOk = true
                            when (encoding) {
                                ENC_DESKTOP_SIZE_STANDARD -> {
                                    desktopSizeOk = true
                                    desktopSizeEncoding = ENC_DESKTOP_SIZE_STANDARD // 标准值粘性优先
                                }
                                ENC_DESKTOP_SIZE -> {
                                    desktopSizeOk = true
                                    if (desktopSizeEncoding != ENC_DESKTOP_SIZE_STANDARD) desktopSizeEncoding = ENC_DESKTOP_SIZE
                                }
                            }
                        }
                    }
                    MSG_FRAMEBUFFER_UPDATE_REQUEST -> {
                        val incremental = fromClient.read()
                        skipFully(1)
                        val x = fromClient.readShort().toInt()
                        val y = fromClient.readShort().toInt()
                        val w = fromClient.readShort().toInt()
                        val h = fromClient.readShort().toInt()
                        sendUpdate(incremental != 0)
                    }
                    MSG_KEY_EVENT -> {
                        val down = fromClient.read()
                        skipFully(2)
                        val keysym = fromClient.readInt()
                        if (down != 0) input.key(keysym)
                    }
                    MSG_POINTER_EVENT -> {
                        val mask = fromClient.read()
                        val x = fromClient.readShort().toInt()
                        val y = fromClient.readShort().toInt()
                        input.pointer(mask, x, y)
                    }
                    MSG_CLIENT_CUT_TEXT -> {
                        skipFully(3)
                        val length = fromClient.readInt()
                        // 长度字高 4 位是标志(TightVNC/RealVNC 家族的扩展剪贴板):这些客户端连上后
                        // 立刻发一条「剪贴板能力宣告」,读出来是负数。旧代码把它当非法长度直接断会话——
                        // 正是「握手快完成了、连接被意外关闭」的根子。载荷仍是低 28 位:按它排干再忽略,
                        // 流不脱钩、会话不亡;普通正文照旧进系统剪贴板。
                        val payload = length.toLong() and 0x0FFFFFFFL
                        when {
                            length in 0..1_000_000 -> {
                                val text = ByteArray(length)
                                readFully(text)
                                runCatching {
                                    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return@runCatching
                                    clipboard.setPrimaryClip(ClipData.newPlainText("vnc", text.decodeToString()))
                                }
                            }
                            payload in 1..1_000_000L -> skipFully(payload.toInt())
                            else -> throw IOException("bad cut text length $length")
                        }
                    }
                    MSG_QEMU_EXTENDED_KEY -> {
                        // QEMU 扩展键盘事件(常见的定长扩展):subtype 1 是按下、2 是抬起;抬手不理,按下当一次键入
                        val subtype = fromClient.read()
                        skipFully(2)
                        val keysym = fromClient.readInt()
                        if (subtype == 1) input.key(keysym)
                    }
                    // TigerVNC 家族的 Fence(248):RTT 测量等。客户端声明了才会发,但个别客户端不守约——
                    // 旧代码把不认识的消息一律断线,「连上、桌面也出来了,突然就被关」多出一类根子。
                    // 现在解析(3 空位 + flags u8 + 长度 u64 + 载荷≤64),带 Request 位(0x01)的回一条
                    // 同格式应答(Request 位清零),流不掉队、会话不断。
                    MSG_CLIENT_FENCE -> {
                        skipFully(3)
                        val flags = fromClient.read()
                        val length = fromClient.readLong()
                        if (length < 0 || length > 64) throw IOException("bad fence length $length")
                        val payload = if (length > 0) ByteArray(length.toInt()).also { readFully(it) } else null
                        if (flags and FLAG_FENCE_REQUEST != 0) {
                            toClient.writeByte(MSG_CLIENT_FENCE)
                            repeat(3) { toClient.writeByte(0) }
                            toClient.writeByte(flags and FLAG_FENCE_REQUEST.inv())
                            toClient.writeLong(length)
                            payload?.let { toClient.write(it) }
                            toClient.flush()
                        }
                    }
                    // TightVNC 家族的连续更新开关(150):服务端不实现连续推送,立即回一条
                    // EndOfContinuousUpdates(服务端方向也是 150)把客户端赶回轮询模式——
                    // 不回的话客户端从此不再发更新请求,画面冻在第一帧。
                    MSG_ENABLE_CONTINUOUS_UPDATES -> {
                        skipFully(9) // enable u8 + x/y/w/h 各 u16
                        toClient.writeByte(MSG_END_OF_CONTINUOUS_UPDATES)
                        toClient.flush()
                    }
                    // 客户端请求改桌面尺寸(251):手机屏幕不可能跟着客户端改,解析跳过(布局:
                    // x/y/w/h 各 u16 + flags u8 = 9 字节,屏幕数 u8,之后每块屏 id u32 + x/y i16 + w/h u16 + flags u32 = 16 字节)
                    MSG_SET_DESKTOP_SIZE -> {
                        skipFully(9)
                        val screens = fromClient.read()
                        repeat(maxOf(0, screens)) { skipFully(16) }
                    }
                    else -> throw IOException("unknown message $type")
                }
            }
        }

        /** 把当前画面(与上一帧的差量)发给客户端;画布尺寸变了先发 DesktopSize 通知。 */
        private fun sendUpdate(incremental: Boolean) {
            // 还没画面:等一小会儿(捕获一般几百毫秒内出第一帧);再没有就发空更新,客户端稍后再要
            var frame = capture.snapshot()
            if (frame == null) {
                capture.awaitFrame(1000)
                frame = capture.snapshot() ?: run {
                    toClient.writeByte(MSG_SERVER_FRAMEBUFFER_UPDATE)
                    toClient.writeByte(0)
                    toClient.writeShort(0)
                    toClient.flush()
                    return
                }
            }
            if (frame.w != fbW || frame.h != fbH) {
                if (!desktopSizeOk) {
                    // 客户端不认 DesktopSize(改画布通知;多数客户端默认不声明):画面缩成它已知的画布尺寸照发,不掉线
                    frame = fit(frame, fbW, fbH)
                } else {
                    toClient.writeByte(MSG_SERVER_FRAMEBUFFER_UPDATE)
                    toClient.writeByte(0)
                    toClient.writeShort(1)
                    toClient.writeShort(0)
                    toClient.writeShort(0)
                    toClient.writeShort(frame.w)
                    toClient.writeShort(frame.h)
                    toClient.writeInt(desktopSizeEncoding)
                    toClient.flush()
                    fbW = frame.w
                    fbH = frame.h
                    lastSent = null
                    return
                }
            }
            val pixels = frame.pixels
            val previous = lastSent
            val full = !incremental || previous == null || previous.size != pixels.size
            val rects: List<Rect> = if (full) {
                listOf(Rect(0, 0, frame.w, frame.h))
            } else {
                diffTiles(previous!!, pixels, frame.w, frame.h)
            }
            if (rects.isEmpty()) {
                toClient.writeByte(MSG_SERVER_FRAMEBUFFER_UPDATE)
                toClient.writeByte(0)
                toClient.writeShort(0)
                toClient.flush()
                return
            }
            toClient.writeByte(MSG_SERVER_FRAMEBUFFER_UPDATE)
            toClient.writeByte(0)
            toClient.writeShort(rects.size)
            for (rect in rects) {
                toClient.writeShort(rect.x)
                toClient.writeShort(rect.y)
                toClient.writeShort(rect.w)
                toClient.writeShort(rect.h)
                val raw = pixelsToBytes(rect, pixels, frame.w)
                if (zlibOk && rect.w * rect.h >= 64) {
                    toClient.writeInt(ENC_ZLIB)
                    val compressed = deflate(raw)
                    toClient.writeInt(compressed.size)
                    toClient.write(compressed)
                } else {
                    toClient.writeInt(ENC_RAW)
                    toClient.write(raw)
                }
            }
            toClient.flush()
            lastSent = pixels.copyOf()
        }

        /** 画面尺寸与客户端已知的画布不一致、它又不认改画布通知时:就近取样缩成画布尺寸(不掉线,画面略变形)。 */
        private fun fit(frame: VncCapture.Frame, w: Int, h: Int): VncCapture.Frame {
            val src = frame.pixels
            if (w <= 0 || h <= 0 || frame.w <= 0 || frame.h <= 0 || src.size < frame.w * frame.h) return frame
            val out = IntArray(w * h)
            for (y in 0 until h) {
                val row = (y * frame.h / h) * frame.w
                for (x in 0 until w) out[y * w + x] = src[row + x * frame.w / w]
            }
            return VncCapture.Frame(out, w, h, frame.realW, frame.realH)
        }

        /** 按[clientFormat]把一段像素写成线上字节;默认格式下逐字节就是 R,G,B,0xFF,与原先完全一致。 */
        private fun pixelsToBytes(rect: Rect, pixels: IntArray, stride: Int): ByteArray {
            val format = clientFormat
            val out = ByteArray(rect.w * rect.h * format.bytesPerPixel)
            var o = 0
            for (row in 0 until rect.h) {
                val base = (rect.y + row) * stride + rect.x
                for (column in 0 until rect.w) {
                    val color = pixels[base + column]
                    val value = format.pack((color shr 16) and 0xFF, (color shr 8) and 0xFF, color and 0xFF)
                    o = format.write(out, o, value)
                }
            }
            return out
        }

        private fun deflate(data: ByteArray): ByteArray {
            deflater.reset()
            deflater.setInput(data)
            deflater.finish()
            val buffer = ByteArray(maxOf(1024, data.size / 2))
            val out = ByteArrayOutputStream(data.size / 2 + 32)
            while (!deflater.finished()) {
                val n = deflater.deflate(buffer)
                if (n > 0) out.write(buffer, 0, n)
            }
            return out.toByteArray()
        }

        private fun readFully(target: ByteArray) {
            var read = 0
            while (read < target.size) {
                val n = fromClient.read(target, read, target.size - read)
                if (n < 0) throw IOException("eof")
                read += n
            }
        }

        private fun skipFully(n: Int) {
            var left = n
            while (left > 0) {
                val skipped = fromClient.skip(left.toLong()).toInt()
                if (skipped <= 0) {
                    if (fromClient.read() < 0) throw IOException("eof")
                    left--
                } else {
                    left -= skipped
                }
            }
        }
    }

    /** 差量:32 像素瓦片比对,同一行里相邻的脏瓦片拼成横条;脏得太多(超 256 瓦)就整幅发。 */
    private fun diffTiles(previous: IntArray, current: IntArray, w: Int, h: Int): List<Rect> {
        val tile = 32
        val cols = (w + tile - 1) / tile
        val rows = (h + tile - 1) / tile
        val rects = ArrayList<Rect>()
        var dirtyTiles = 0
        for (row in 0 until rows) {
            val y0 = row * tile
            val y1 = minOf(h, y0 + tile)
            var runStart = -1
            var runEnd = 0
            for (column in 0 until cols) {
                val x0 = column * tile
                val x1 = minOf(w, x0 + tile)
                var dirty = false
                var y = y0
                while (!dirty && y < y1) {
                    val base = y * w + x0
                    if (intMismatch(previous, current, base, x1 - x0)) dirty = true
                    y++
                }
                if (dirty) {
                    dirtyTiles++
                    if (runStart < 0) runStart = x0
                    runEnd = x1
                } else if (runStart >= 0) {
                    rects.add(Rect(runStart, y0, runEnd - runStart, y1 - y0))
                    runStart = -1
                }
            }
            if (runStart >= 0) rects.add(Rect(runStart, y0, runEnd - runStart, y1 - y0))
        }
        if (dirtyTiles > 256) return listOf(Rect(0, 0, w, h))
        return rects
    }

    private fun intMismatch(a: IntArray, b: IntArray, base: Int, width: Int): Boolean {
        for (i in 0 until width) {
            if (a[base + i] != b[base + i]) return true
        }
        return false
    }

    internal data class Rect(val x: Int, val y: Int, val w: Int, val h: Int)

    /** RFB 像素格式(SetPixelFormat 那 16 个字节解出来的);[pack] 把 0..255 的分量按 max 缩放、按位移拼成线上值。 */
    internal class ClientFormat(
        val bitsPerPixel: Int,
        val bigEndian: Boolean,
        val trueColour: Boolean,
        val redMax: Int,
        val greenMax: Int,
        val blueMax: Int,
        val redShift: Int,
        val greenShift: Int,
        val blueShift: Int,
        /** 未被位移占用的最低 8 位(默认格式)写什么;客户端按规范忽略它,默认沿用一直发的 0xFF。 */
        private val pad: Int = 0,
    ) {
        val bytesPerPixel: Int = bitsPerPixel / 8

        fun pack(r: Int, g: Int, b: Int): Int =
            (scale(r, redMax) shl redShift) or (scale(g, greenMax) shl greenShift) or (scale(b, blueMax) shl blueShift)

        /** 按[bigEndian]把 [value] 写进 [out] 的 [offset] 起,返回写完的位置。 */
        fun write(out: ByteArray, offset: Int, value: Int): Int = when (bytesPerPixel) {
            4 -> {
                if (bigEndian) {
                    out[offset] = (value ushr 24).toByte()
                    out[offset + 1] = (value ushr 16).toByte()
                    out[offset + 2] = (value ushr 8).toByte()
                    out[offset + 3] = (value or pad).toByte()
                } else {
                    out[offset] = (value or pad).toByte()
                    out[offset + 1] = (value ushr 8).toByte()
                    out[offset + 2] = (value ushr 16).toByte()
                    out[offset + 3] = (value ushr 24).toByte()
                }
                offset + 4
            }
            3 -> {
                if (bigEndian) {
                    out[offset] = (value ushr 16).toByte()
                    out[offset + 1] = (value ushr 8).toByte()
                    out[offset + 2] = value.toByte()
                } else {
                    out[offset] = value.toByte()
                    out[offset + 1] = (value ushr 8).toByte()
                    out[offset + 2] = (value ushr 16).toByte()
                }
                offset + 3
            }
            2 -> {
                if (bigEndian) {
                    out[offset] = (value ushr 8).toByte()
                    out[offset + 1] = value.toByte()
                } else {
                    out[offset] = value.toByte()
                    out[offset + 1] = (value ushr 8).toByte()
                }
                offset + 2
            }
            else -> {
                out[offset] = value.toByte()
                offset + 1
            }
        }

        private fun scale(component: Int, max: Int): Int =
            if (max <= 0) 0 else if (max >= 255) component else (component * max + 127) / 255
    }

    /** SetPixelFormat 的 16 个字节解成 [ClientFormat];解不了的(伪彩、异常位深)返回 null、沿用现格式。 */
    private fun parseFormat(bytes: ByteArray): ClientFormat? {
        val bits = bytes[0].toInt() and 0xFF
        if (bits != 8 && bits != 16 && bits != 24 && bits != 32) return null
        if ((bytes[3].toInt() and 0xFF) == 0) return null
        return ClientFormat(
            bits,
            bigEndian = (bytes[2].toInt() and 0xFF) != 0,
            trueColour = true,
            redMax = ((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF),
            greenMax = ((bytes[6].toInt() and 0xFF) shl 8) or (bytes[7].toInt() and 0xFF),
            blueMax = ((bytes[8].toInt() and 0xFF) shl 8) or (bytes[9].toInt() and 0xFF),
            redShift = bytes[10].toInt() and 0xFF,
            greenShift = bytes[11].toInt() and 0xFF,
            blueShift = bytes[12].toInt() and 0xFF,
        )
    }

    private companion object {
        const val TAG = "MikaVnc"
        /** 自检连一回的连接/读横幅超时。 */
        const val VERIFY_TIMEOUT_MS = 2500
        /** accept 偶发失败后的重试间隔,指数退避到上限。 */
        const val ACCEPT_RETRY_MS = 100L
        const val ACCEPT_RETRY_MAX_MS = 2000L
        /** 握手阶段(版本、安全类型、ClientInit)的读写超时:过了就当它不是真客户端,断开。 */
        const val HANDSHAKE_TIMEOUT_MS = 10_000
        /** 握手完成后两次读之间最长等多久:客户端切到后台、窗口最小化时可能长时间不要帧,给足一小时;
         *  真断了线又没收到 FIN 的(对端睡着、换了网络),靠这个和 TCP 保活收掉,不然「有客户端」一直占着、悬浮窗回不来。 */
        const val IDLE_TIMEOUT_MS = 60 * 60_000
        val PROTOCOL_VERSION = "RFB 003.008\n".toByteArray(Charsets.ISO_8859_1)
        const val SECURITY_NONE = 1
        const val SECURITY_VNC_AUTH = 2
        const val MSG_SET_PIXEL_FORMAT = 0
        const val MSG_SET_ENCODINGS = 2
        const val MSG_FRAMEBUFFER_UPDATE_REQUEST = 3
        const val MSG_KEY_EVENT = 4
        const val MSG_POINTER_EVENT = 5
        const val MSG_CLIENT_CUT_TEXT = 6
        const val MSG_QEMU_EXTENDED_KEY = 255
        const val MSG_SERVER_FRAMEBUFFER_UPDATE = 0
        /** 客户端→服务端的 Fence(TigerVNC 家族);应答时服务端→客户端同号。 */
        const val MSG_CLIENT_FENCE = 248
        /** TightVNC 家族:客户端开关连续更新(9 字节定长)。 */
        const val MSG_ENABLE_CONTINUOUS_UPDATES = 150
        /** 服务端→客户端的「连续更新已停」:把客户端赶回轮询模式。 */
        const val MSG_END_OF_CONTINUOUS_UPDATES = 150
        /** 客户端→服务端请求改桌面尺寸(Pierre Ossman 扩展)。 */
        const val MSG_SET_DESKTOP_SIZE = 251
        /** Fence 的 flags:第 0 位是「请回应」,其余(阻塞/同步)只影响语义、不影响解析。 */
        const val FLAG_FENCE_REQUEST = 0x01
        const val ENC_RAW = 0
        const val ENC_ZLIB = 6
        const val ENC_DESKTOP_SIZE_STANDARD = -223 // RFC 6143 / LibVNCServer NewFBSize
        const val ENC_DESKTOP_SIZE = 0x100 // 早前自造值:兼容自家老测试客户端,真客户端不会用
        /** 32bpp/24depth/大端 1/真彩 1/各分量 max 255/R24 G16 B8 + 3 字节填充:线上每像素按 R,G,B,0xFF 发,大端下分量位移就是 24/16/8。 */
        val PIXEL_FORMAT = byteArrayOf(32, 24, 1, 1, 0, 0xFF.toByte(), 0, 0xFF.toByte(), 0, 0xFF.toByte(), 24, 16, 8, 0, 0, 0)
        /** 服务器默认像素格式(客户端没另设时):与 ServerInit 里的 [PIXEL_FORMAT] 逐字节对应,低位填充沿用 0xFF。 */
        val DEFAULT_FORMAT = ClientFormat(32, true, true, 255, 255, 255, 24, 16, 8, 0xFF)
    }
}

/** VNC 密码按规范取前 8 字节、逐字节按位反转当 DES 密钥。 */
internal fun vncKey(password: String): ByteArray {
    val bytes = password.take(8).toByteArray(Charsets.ISO_8859_1)
    val key = ByteArray(8)
    for (i in bytes.indices) key[i] = reverseBits(bytes[i].toInt() and 0xFF).toByte()
    return key
}

internal fun reverseBits(value: Int): Int {
    var x = value and 0xFF
    x = ((x and 0x55) shl 1) or ((x shr 1) and 0x55)
    x = ((x and 0x33) shl 2) or ((x shr 2) and 0x33)
    x = ((x and 0x0F) shl 4) or ((x shr 4) and 0x0F)
    return x
}

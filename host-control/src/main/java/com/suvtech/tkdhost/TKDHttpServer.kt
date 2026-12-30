package com.suvtech.tkdhost

import android.content.res.AssetManager
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class TKDHttpServer(
    private val engine: TKDStateEngine,
    private val assets: AssetManager,
    val port: Int = 8080,
    val udpPort: Int = 8089
) {
    companion object {
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        fun encodeWsFrame(payload: ByteArray, opcode: Int = 0x1): ByteArray {
            val len = payload.size
            val hdr = ByteArrayOutputStream(10)
            hdr.write(0x80 or opcode)
            when {
                len < 126 -> hdr.write(len)
                len < 65536 -> {
                    hdr.write(126)
                    hdr.write((len shr 8) and 0xFF)
                    hdr.write(len and 0xFF)
                }
                else -> {
                    hdr.write(127)
                    val l = len.toLong()
                    for (shift in 56 downTo 0 step 8) hdr.write(((l ushr shift) and 0xFF).toInt())
                }
            }
            val headerBytes = hdr.toByteArray()
            val out = ByteArray(headerBytes.size + len)
            System.arraycopy(headerBytes, 0, out, 0, headerBytes.size)
            System.arraycopy(payload, 0, out, headerBytes.size, len)
            return out
        }

        private fun readExact(ins: BufferedInputStream, n: Int): ByteArray? {
            val buf = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = ins.read(buf, off, n - off)
                if (r < 0) return null
                off += r
            }
            return buf
        }

        private fun readWsFrame(ins: BufferedInputStream): Pair<Int, ByteArray>? {
            val hdr = readExact(ins, 2) ?: return null
            val b1 = hdr[0].toInt() and 0xFF
            val b2 = hdr[1].toInt() and 0xFF
            val opcode = b1 and 0x0F
            val masked = (b2 and 0x80) != 0
            var length = (b2 and 0x7F).toLong()
            if (length == 126L) {
                val ext = readExact(ins, 2) ?: return null
                length = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
            } else if (length == 127L) {
                val ext = readExact(ins, 8) ?: return null
                length = 0L
                for (i in 0 until 8) length = (length shl 8) or (ext[i].toInt() and 0xFF).toLong()
            }
            if (length < 0 || length > 2_000_000L) return null
            val maskKey = if (masked) readExact(ins, 4) ?: return null else null
            val payload = if (length > 0) readExact(ins, length.toInt()) ?: return null else ByteArray(0)
            if (masked && maskKey != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                }
            }
            return Pair(opcode, payload)
        }
    }

    private class AsyncWsClient(private val socket: Socket) {
        val alive = AtomicBoolean(true)
        private val q = ArrayBlockingQueue<ByteArray>(8)
        private val writerThread = Thread({
            try {
                val out = socket.getOutputStream()
                while (alive.get()) {
                    val frame = q.poll(5, TimeUnit.SECONDS) ?: continue
                    if (frame.isEmpty()) break
                    out.write(frame)
                    out.flush()
                }
            } catch (_: Exception) {
            } finally {
                alive.set(false)
                try { socket.close() } catch (_: Exception) {}
            }
        }, "SUV-WsWriter").apply { isDaemon = true; start() }

        fun enqueue(frame: ByteArray): Boolean {
            if (!alive.get()) return false
            if (!q.offer(frame)) {
                q.poll() // drop stale state frame so phone always gets freshest state
                q.offer(frame)
            }
            return alive.get()
        }

        fun close() {
            alive.set(false)
            q.offer(ByteArray(0))
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private val wsClients = CopyOnWriteArraySet<AsyncWsClient>()
    private val sseQueues = CopyOnWriteArraySet<ArrayBlockingQueue<String>>()
    private val pool = Executors.newCachedThreadPool()
    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    private var udpThread: Thread? = null

    private val broadcastListener: (String) -> Unit = { jsonStr ->
        val frame = encodeWsFrame(jsonStr.toByteArray(Charsets.UTF_8), 0x1)
        for (c in wsClients) {
            if (!c.enqueue(frame)) wsClients.remove(c)
        }
        for (q in sseQueues) {
            if (!q.offer(jsonStr)) {
                q.poll()
                q.offer(jsonStr)
            }
        }
    }

    fun start() {
        if (running) return
        running = true
        engine.addBroadcastListener(broadcastListener)

        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress("0.0.0.0", port))
        serverSocket = ss

        Thread({
            while (running) {
                try {
                    val sock = ss.accept()
                    try { sock.tcpNoDelay = true } catch (_: Exception) {}
                    pool.execute { handleClient(sock) }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }, "SUV-HttpAccept").apply { isDaemon = true; start() }

        udpThread = Thread({ runUdpBroadcaster() }, "SUV-UdpBroadcast").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        engine.removeBroadcastListener(broadcastListener)
        try { serverSocket?.close() } catch (_: Exception) {}
        for (c in wsClients) c.close()
        wsClients.clear()
        sseQueues.clear()
        pool.shutdownNow()
    }

    private fun runUdpBroadcaster() {
        var sock: DatagramSocket? = null
        try {
            sock = DatagramSocket()
            sock.broadcast = true
            while (running) {
                try {
                    val adapters = NetUtils.getAllLanAdapters()
                    val lanIp = NetUtils.getLanIp()
                    val allIpsArr = JSONArray().apply { adapters.forEach { put(it.ip) } }
                    val msg = JSONObject().apply {
                        put("app", "SUV_TECH_TKD")
                        put("title", engine.getBrandName())
                        put("mat", engine.getBrandMat())
                        put("mode", engine.getMode())
                        put("ip", lanIp)
                        put("allIps", allIpsArr)
                        put("port", port)
                    }.toString().toByteArray(Charsets.UTF_8)

                    val targets = LinkedHashSet<String>()
                    targets.add("255.255.255.255")
                    for (a in adapters) if (a.broadcast.isNotBlank()) targets.add(a.broadcast)
                    for (t in targets) {
                        try {
                            sock.send(DatagramPacket(msg, msg.size, InetAddress.getByName(t), udpPort))
                        } catch (_: Exception) {}
                    }
                } catch (_: Exception) {}
                try { Thread.sleep(1200L) } catch (_: InterruptedException) { break }
            }
        } catch (_: Exception) {
        } finally {
            try { sock?.close() } catch (_: Exception) {}
        }
    }

    private fun readHttpLine(ins: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream(128)
        while (true) {
            val b = ins.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return baos.toString("ISO-8859-1")
    }

    private fun handleClient(sock: Socket) {
        val remoteIp = sock.inetAddress?.hostAddress
        try {
            sock.soTimeout = 15000
            val ins = BufferedInputStream(sock.getInputStream(), 8192)
            val out = sock.getOutputStream()

            while (running && !sock.isClosed) {
                val reqLine = readHttpLine(ins) ?: break
                if (reqLine.isBlank()) continue
                val parts = reqLine.split(" ")
                if (parts.size < 2) break
                val method = parts[0].uppercase()
                val rawTarget = parts[1]
                val headers = LinkedHashMap<String, String>()
                while (true) {
                    val hLine = readHttpLine(ins) ?: break
                    if (hLine.isEmpty()) break
                    val colon = hLine.indexOf(':')
                    if (colon > 0) {
                        headers[hLine.substring(0, colon).trim().lowercase()] = hLine.substring(colon + 1).trim()
                    }
                }

                val qIdx = rawTarget.indexOf('?')
                val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
                val queryStr = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""
                val reqConnClose = (headers["connection"] ?: "").lowercase().contains("close")

                engine.recordPhoneHit(remoteIp, path)

                // WebSocket Upgrade
                if (method == "GET" && path == "/ws" && (headers["upgrade"] ?: "").lowercase() == "websocket") {
                    handleWebSocket(sock, ins, out, headers)
                    return
                }

                if (method == "OPTIONS") {
                    sendBytes(out, 204, "No Content", "text/plain", ByteArray(0), reqConnClose)
                    if (reqConnClose) break else continue
                }

                if (method == "GET") {
                    val keepOpen = handleGet(path, headers, out, sock, reqConnClose)
                    if (!keepOpen || reqConnClose) break
                } else if (method == "POST") {
                    val contentLen = (headers["content-length"] ?: "0").toIntOrNull() ?: 0
                    val bodyBytes = if (contentLen in 1..60_000_000) readExact(ins, contentLen) ?: ByteArray(0) else ByteArray(0)
                    handlePost(path, queryStr, bodyBytes, out, reqConnClose)
                    if (reqConnClose) break
                } else {
                    sendJson(out, JSONObject().apply { put("ok", false); put("error", "Method not allowed") }, 405, true)
                    break
                }
            }
        } catch (_: Exception) {
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun handleWebSocket(sock: Socket, ins: BufferedInputStream, out: OutputStream, headers: Map<String, String>) {
        val key = headers["sec-websocket-key"] ?: return
        val sha = MessageDigest.getInstance("SHA-1").digest((key.trim() + WS_GUID).toByteArray(Charsets.UTF_8))
        val accept = Base64.encodeToString(sha, Base64.NO_WRAP)
        val resp = (
            "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
        ).toByteArray(Charsets.UTF_8)
        out.write(resp)
        out.flush()

        sock.soTimeout = 0
        val client = AsyncWsClient(sock)
        wsClients.add(client)
        client.enqueue(encodeWsFrame(engine.getLightStateJson().toByteArray(Charsets.UTF_8), 0x1))

        try {
            while (running && client.alive.get()) {
                val (opcode, payload) = readWsFrame(ins) ?: break
                when (opcode) {
                    0x8 -> break
                    0x9 -> client.enqueue(encodeWsFrame(payload, 0xA))
                    0x1 -> if (payload.isNotEmpty()) {
                        try {
                            val msg = JSONObject(String(payload, Charsets.UTF_8))
                            when (msg.optString("t")) {
                                "v" -> engine.handleKyorugiVote(msg.optString("j", "J1"), msg.optString("s", "blue"), msg.optInt("p", 1))
                                "reg" -> {
                                    val res = engine.assignJudge(msg.optString("dev", ""), msg.optString("req", "AUTO"), msg.optString("d", "Referee"))
                                    res.put("t", "assigned")
                                    client.enqueue(encodeWsFrame(res.toString().toByteArray(Charsets.UTF_8), 0x1))
                                }
                                "hb" -> engine.handleJudgeHeartbeat(msg.optString("j", "J1"), msg.optString("d", "Referee"), msg.optString("dev", ""))
                                "ps" -> engine.handleAction(JSONObject().apply {
                                    put("action", "poomsae_judge_score")
                                    put("mode", msg.optString("m", "recognized"))
                                    put("judge", msg.optString("j", "J1"))
                                    put("scores", msg.optJSONObject("sc") ?: JSONObject())
                                })
                                "ping" -> {
                                    val pong = JSONObject().apply { put("t", "pong"); put("ts", msg.optDouble("ts", 0.0)) }
                                    client.enqueue(encodeWsFrame(pong.toString().toByteArray(Charsets.UTF_8), 0x1))
                                }
                                "act" -> msg.optJSONObject("p")?.let { engine.handleAction(it) }
                            }
                        } catch (_: Exception) {}
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            wsClients.remove(client)
            client.close()
        }
    }

    private fun handleGet(path: String, headers: Map<String, String>, out: OutputStream, sock: Socket, closeConn: Boolean): Boolean {
        return when {
            path == "/" || path == "/control" || path == "/control.html" -> {
                serveAsset(out, "web/control.html", "text/html; charset=utf-8", closeConn); true
            }
            path == "/tv" || path == "/tv.html" -> {
                serveAsset(out, "web/tv.html", "text/html; charset=utf-8", closeConn); true
            }
            path == "/referee" || path == "/referee.html" -> {
                serveAsset(out, "web/referee.html", "text/html; charset=utf-8", closeConn); true
            }
            path == "/audio.js" -> {
                serveAsset(out, "web/audio.js", "application/javascript; charset=utf-8", closeConn); true
            }
            path == "/logo.png" -> {
                if (engine.customLogoFile.isFile) serveFile(out, engine.customLogoFile, "image/png", headers, closeConn)
                else serveAsset(out, "web/logo.png", "image/png", closeConn)
                true
            }
            path == "/api/ping" -> {
                val obj = JSONObject().apply {
                    put("ok", true); put("app", "SUV_TECH_TKD")
                    put("mat", engine.getBrandMat()); put("mode", engine.getMode())
                    put("ip", NetUtils.getLanIp()); put("port", port)
                }
                sendJson(out, obj, 200, true)
                false
            }
            path == "/api/info" -> {
                sendJson(out, engine.getInfoJson(port), 200, closeConn); true
            }
            path == "/api/state" -> {
                val bytes = engine.getFullStateJson().toByteArray(Charsets.UTF_8)
                sendBytes(out, 200, "OK", "application/json; charset=utf-8", bytes, closeConn); true
            }
            path.startsWith("/api/history/") -> {
                val hid = path.removePrefix("/api/history/").trim()
                val found = engine.getHistoryById(hid)
                if (found != null) sendJson(out, JSONObject().apply { put("ok", true); put("match", found) }, 200, closeConn)
                else sendJson(out, JSONObject().apply { put("ok", false); put("error", "Not found") }, 404, closeConn)
                true
            }
            path == "/api/qr.png" -> {
                val url = "http://${NetUtils.getLanIp()}:$port/referee?auto=1"
                val png = QrHelper.toPngBytes(url, 8)
                sendBytes(out, 200, "OK", "image/png", png, closeConn, noCache = true); true
            }
            path == "/api/qr.svg" -> {
                val url = "http://${NetUtils.getLanIp()}:$port/referee?auto=1"
                val svg = QrHelper.toSvg(url, 260).toByteArray(Charsets.UTF_8)
                sendBytes(out, 200, "OK", "image/svg+xml; charset=utf-8", svg, closeConn, noCache = true); true
            }
            path == "/api/events" -> {
                val hdr = (
                    "HTTP/1.1 200 OK\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Content-Type: text/event-stream\r\n" +
                    "Cache-Control: no-cache\r\n" +
                    "Connection: keep-alive\r\n\r\n"
                ).toByteArray(Charsets.UTF_8)
                out.write(hdr); out.flush()
                sock.soTimeout = 0
                val q = ArrayBlockingQueue<String>(12)
                sseQueues.add(q)
                q.offer(engine.getLightStateJson())
                try {
                    while (running) {
                        val data = q.poll(15, TimeUnit.SECONDS)
                        if (data != null) out.write("data: $data\n\n".toByteArray(Charsets.UTF_8))
                        else out.write(": keepalive\n\n".toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                } catch (_: Exception) {
                } finally {
                    sseQueues.remove(q)
                }
                false
            }
            path == "/api/music/list" -> {
                val arr = JSONArray()
                engine.musicDir.listFiles()?.sortedBy { it.name }?.forEach { f ->
                    val low = f.name.lowercase()
                    if (f.isFile && (low.endsWith(".mp3") || low.endsWith(".wav") || low.endsWith(".ogg") || low.endsWith(".m4a") || low.endsWith(".aac") || low.endsWith(".flac"))) {
                        arr.put(f.name)
                    }
                }
                sendJson(out, JSONObject().apply { put("files", arr) }, 200, closeConn); true
            }
            path.startsWith("/api/music/file/") -> {
                val rawName = URLDecoder.decode(path.removePrefix("/api/music/file/"), "UTF-8")
                val safeName = File(rawName).name
                val f = File(engine.musicDir, safeName)
                if (f.isFile) serveFile(out, f, guessAudioMime(safeName), headers, closeConn)
                else sendBytes(out, 404, "Not Found", "text/plain", "Not found".toByteArray(), closeConn)
                true
            }
            else -> {
                sendBytes(out, 404, "Not Found", "text/plain", "Not found".toByteArray(), closeConn); true
            }
        }
    }

    private fun handlePost(path: String, queryStr: String, bodyBytes: ByteArray, out: OutputStream, closeConn: Boolean) {
        if (path == "/api/music/upload") {
            var fn = "track.mp3"
            for (pair in queryStr.split("&")) {
                val kv = pair.split("=", limit = 2)
                if (kv.size == 2 && kv[0] == "name") fn = URLDecoder.decode(kv[1], "UTF-8")
            }
            val safe = File(fn).name.filter { it.isLetterOrDigit() || it in " ._-()" }.trim().ifEmpty { "track.mp3" }
            File(engine.musicDir, safe).writeBytes(bodyBytes)
            sendJson(out, JSONObject().apply { put("ok", true); put("filename", safe) }, 200, closeConn)
            return
        }
        if (path == "/api/logo/upload") {
            engine.customLogoFile.writeBytes(bodyBytes)
            engine.bumpLogoVersion()
            sendJson(out, JSONObject().apply { put("ok", true) }, 200, closeConn)
            return
        }

        val body = try { JSONObject(if (bodyBytes.isEmpty()) "{}" else String(bodyBytes, Charsets.UTF_8)) } catch (_: Exception) {
            sendJson(out, JSONObject().apply { put("ok", false); put("error", "Invalid JSON") }, 400, closeConn)
            return
        }

        when (path) {
            "/api/action" -> sendJson(out, engine.handleAction(body), 200, closeConn)
            "/api/judge/register" -> {
                val res = engine.assignJudge(body.optString("deviceId", ""), body.optString("requested", "AUTO"), body.optString("device", "Referee"))
                sendJson(out, res, 200, closeConn)
            }
            "/api/judge/heartbeat" -> {
                engine.handleJudgeHeartbeat(body.optString("judge", "J1"), body.optString("device", "Referee"), body.optString("deviceId", ""))
                sendJson(out, JSONObject().apply { put("ok", true) }, 200, closeConn)
            }
            "/api/judge/vote" -> {
                val res = engine.handleKyorugiVote(body.optString("judge", "J1"), body.optString("side", "blue"), body.optInt("points", 1))
                sendJson(out, res, 200, closeConn)
            }
            "/api/judge/poomsae" -> {
                val res = engine.handleAction(JSONObject().apply {
                    put("action", "poomsae_judge_score")
                    put("mode", body.optString("mode", "recognized"))
                    put("judge", body.optString("judge", "J1"))
                    put("scores", body.optJSONObject("scores") ?: JSONObject())
                })
                sendJson(out, res, 200, closeConn)
            }
            "/api/music/delete" -> {
                val safe = File(body.optString("filename", "")).name
                val target = File(engine.musicDir, safe)
                if (target.isFile) target.delete()
                sendJson(out, JSONObject().apply { put("ok", true) }, 200, closeConn)
            }
            else -> sendJson(out, JSONObject().apply { put("ok", false); put("error", "Unknown endpoint") }, 404, closeConn)
        }
    }

    private fun guessAudioMime(name: String): String = when {
        name.lowercase().endsWith(".mp3") -> "audio/mpeg"
        name.lowercase().endsWith(".wav") -> "audio/wav"
        name.lowercase().endsWith(".ogg") -> "audio/ogg"
        name.lowercase().endsWith(".m4a") -> "audio/mp4"
        name.lowercase().endsWith(".aac") -> "audio/aac"
        name.lowercase().endsWith(".flac") -> "audio/flac"
        else -> "application/octet-stream"
    }

    private fun serveAsset(out: OutputStream, assetPath: String, contentType: String, closeConn: Boolean) {
        try {
            val bytes = assets.open(assetPath).use { it.readBytes() }
            sendBytes(out, 200, "OK", contentType, bytes, closeConn)
        } catch (_: Exception) {
            sendBytes(out, 404, "Not Found", "text/plain", "Asset not found".toByteArray(), closeConn)
        }
    }

    private fun serveFile(out: OutputStream, file: File, contentType: String, headers: Map<String, String>, closeConn: Boolean) {
        val size = file.length()
        val rangeHdr = headers["range"]
        if (rangeHdr != null && rangeHdr.startsWith("bytes=")) {
            try {
                val parts = rangeHdr.removePrefix("bytes=").split("-")
                val start = parts[0].toLongOrNull() ?: 0L
                val end = minOf(size - 1, if (parts.size > 1 && parts[1].isNotEmpty()) parts[1].toLongOrNull() ?: (size - 1) else (size - 1))
                val length = (end - start + 1).coerceAtLeast(0L)
                val connHdr = if (closeConn) "close" else "keep-alive"
                val hdr = (
                    "HTTP/1.1 206 Partial Content\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Content-Type: $contentType\r\n" +
                    "Accept-Ranges: bytes\r\n" +
                    "Content-Range: bytes $start-$end/$size\r\n" +
                    "Content-Length: $length\r\n" +
                    "Connection: $connHdr\r\n\r\n"
                ).toByteArray(Charsets.UTF_8)
                out.write(hdr)
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(start)
                    val buf = ByteArray(65536)
                    var rem = length
                    while (rem > 0) {
                        val r = raf.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                        if (r <= 0) break
                        out.write(buf, 0, r)
                        rem -= r
                    }
                }
                out.flush()
                return
            } catch (_: Exception) {}
        }
        val connHdr = if (closeConn) "close" else "keep-alive"
        val hdr = (
            "HTTP/1.1 200 OK\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Content-Type: $contentType\r\n" +
            "Accept-Ranges: bytes\r\n" +
            "Content-Length: $size\r\n" +
            "Connection: $connHdr\r\n\r\n"
        ).toByteArray(Charsets.UTF_8)
        out.write(hdr)
        file.inputStream().use { ins ->
            val buf = ByteArray(65536)
            while (true) {
                val r = ins.read(buf)
                if (r <= 0) break
                out.write(buf, 0, r)
            }
        }
        out.flush()
    }

    private fun sendJson(out: OutputStream, obj: JSONObject, code: Int, closeConn: Boolean) {
        val status = if (code == 200) "OK" else if (code == 404) "Not Found" else "Error"
        sendBytes(out, code, status, "application/json; charset=utf-8", obj.toString().toByteArray(Charsets.UTF_8), closeConn)
    }

    private fun sendBytes(out: OutputStream, code: Int, status: String, contentType: String, body: ByteArray, closeConn: Boolean, noCache: Boolean = false) {
        val connHdr = if (closeConn) "close" else "keep-alive"
        val cacheHdr = if (noCache) "Cache-Control: no-store\r\n" else ""
        val hdr = (
            "HTTP/1.1 $code $status\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: Content-Type\r\n" +
            "Content-Type: $contentType\r\n" +
            cacheHdr +
            "Content-Length: ${body.size}\r\n" +
            "Connection: $connHdr\r\n\r\n"
        ).toByteArray(Charsets.UTF_8)
        out.write(hdr)
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }
}

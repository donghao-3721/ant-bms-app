package com.antbms.monitor

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocketFactory

data class MqttConfig(
    val host: String = "mqtt.bemfa.com",
    val port: Int = 9501,
    val clientId: String = "",
    val username: String = "",
    val password: String = "",
    val subTopic: String = "bms",
    val ctrlTopic: String = "bmsctrl",
    val useTls: Boolean = false
)

class MqttTcpClient(
    private val onStatus: (Boolean, String) -> Unit,
    private val onMessage: (String, String) -> Unit,
    private val connectTimeoutMs: Int = 8000,
    private val readTimeoutMs: Int = 5000
) {
    private val running = AtomicBoolean(false)
    private val packetId = AtomicInteger(1)
    private val writeLock = Any()

    @Volatile private var worker: Thread? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var output: OutputStream? = null
    @Volatile private var connected = false

    fun isConnected(): Boolean = connected

    fun start(cfg: MqttConfig) {
        stop()
        if (cfg.host.isBlank() || cfg.port <= 0) {
            onStatus(false, "未配置 MQTT Broker")
            return
        }
        running.set(true)
        worker = Thread {
            while (running.get()) {
                try {
                    connectAndLoop(cfg)
                } catch (e: Exception) {
                    connected = false
                    if (running.get()) {
                        onStatus(false, "连接断开: ${e.message ?: "网络异常"}")
                    }
                } finally {
                    closeSocket()
                }
                if (running.get()) {
                    try { Thread.sleep(3500) } catch (_: InterruptedException) {}
                }
            }
        }.apply { isDaemon = true; start() }
    }

    fun stop() {
        running.set(false)
        connected = false
        val out = output
        if (out != null) {
            try {
                synchronized(writeLock) {
                    out.write(byteArrayOf(0xE0.toByte(), 0x00)) // MQTT DISCONNECT，让服务器立即释放旧会话
                    out.flush()
                }
            } catch (_: Exception) {}
        }
        closeSocket()
        val w = worker
        worker = null
        w?.interrupt()
        if (w != null && Thread.currentThread() !== w) {
            try { w.join(300) } catch (_: Exception) {}
        }
    }

    fun publish(topic: String, payload: String): Boolean {
        val out = output ?: return false
        if (!connected || topic.isBlank()) return false
        return try {
            val body = ByteArrayOutputStream()
            writeUtf8(body, topic)
            body.write(payload.toByteArray(StandardCharsets.UTF_8))
            val pkt = wrapPacket(0x30, body.toByteArray())
            synchronized(writeLock) {
                out.write(pkt)
                out.flush()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun closeSocket() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        output = null
    }

    private fun connectAndLoop(cfg: MqttConfig) {
        onStatus(false, "正在连接 ${cfg.host}:${cfg.port}...")
        val s: Socket = if (cfg.useTls) {
            SSLSocketFactory.getDefault().createSocket().also {
                it.connect(InetSocketAddress(cfg.host.trim(), cfg.port), connectTimeoutMs)
            }
        } else {
            Socket().also {
                it.connect(InetSocketAddress(cfg.host.trim(), cfg.port), connectTimeoutMs)
            }
        }
        s.soTimeout = readTimeoutMs
        socket = s
        val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
        val out = s.getOutputStream()
        output = out

        val cid = cfg.clientId.trim().ifEmpty { "ANT_APP_${System.currentTimeMillis() % 1000000}" }

        // 1) CONNECT
        val connBody = ByteArrayOutputStream()
        writeUtf8(connBody, "MQTT")
        connBody.write(0x04) // MQTT 3.1.1
        var flags = 0x02 // Clean session
        if (cfg.username.isNotBlank()) flags = flags or 0x80
        if (cfg.password.isNotBlank()) flags = flags or 0x40
        connBody.write(flags)
        connBody.write(0x00) // KeepAlive 60s
        connBody.write(0x3C)
        writeUtf8(connBody, cid)
        if (cfg.username.isNotBlank()) writeUtf8(connBody, cfg.username)
        if (cfg.password.isNotBlank()) writeUtf8(connBody, cfg.password)

        synchronized(writeLock) {
            out.write(wrapPacket(0x10, connBody.toByteArray()))
            out.flush()
        }

        // 2) Wait CONNACK
        val ackType = inp.readUnsignedByte()
        val ackLen = readRemainingLength(inp)
        val ackBytes = ByteArray(ackLen)
        inp.readFully(ackBytes)
        if ((ackType and 0xF0) != 0x20 || ackLen < 2 || ackBytes[1].toInt() != 0) {
            val rc = if (ackLen >= 2) ackBytes[1].toInt() else -1
            throw RuntimeException("鉴权或连接被拒绝 (rc=$rc)")
        }

        connected = true
        onStatus(true, "已连接 ${cfg.host}:${cfg.port}")

        // 3) SUBSCRIBE telemetry topic
        val subTopics = cfg.subTopic.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        for (t in subTopics) {
            val subBody = ByteArrayOutputStream()
            val pid = packetId.getAndIncrement() and 0xFFFF
            subBody.write((pid shr 8) and 0xFF)
            subBody.write(pid and 0xFF)
            writeUtf8(subBody, t)
            subBody.write(0x00) // QoS 0
            synchronized(writeLock) {
                out.write(wrapPacket(0x82, subBody.toByteArray()))
                out.flush()
            }
        }

        // 4) Read loop with keepalive PINGREQ
        var lastPing = System.currentTimeMillis()
        while (running.get()) {
            val now = System.currentTimeMillis()
            if (now - lastPing >= 25_000L) {
                lastPing = now
                synchronized(writeLock) {
                    out.write(byteArrayOf(0xC0.toByte(), 0x00))
                    out.flush()
                }
            }
            val header: Int = try {
                inp.readUnsignedByte()
            } catch (_: java.net.SocketTimeoutException) {
                continue
            }
            val remLen = readRemainingLength(inp)
            val payload = ByteArray(remLen)
            if (remLen > 0) inp.readFully(payload)

            val pktType = header and 0xF0
            if (pktType == 0x30 && remLen >= 2) { // PUBLISH
                val tLen = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
                var pos = 2
                if (pos + tLen <= remLen) {
                    val topic = String(payload, pos, tLen, StandardCharsets.UTF_8)
                    pos += tLen
                    val qos = (header shr 1) and 0x03
                    if (qos > 0 && pos + 2 <= remLen) pos += 2 // Skip Packet Identifier
                    val msg = String(payload, pos, remLen - pos, StandardCharsets.UTF_8)
                    onMessage(topic, msg)
                }
            }
        }
    }

    private fun writeUtf8(bos: ByteArrayOutputStream, s: String) {
        val bytes = s.toByteArray(StandardCharsets.UTF_8)
        bos.write((bytes.size shr 8) and 0xFF)
        bos.write(bytes.size and 0xFF)
        bos.write(bytes)
    }

    private fun wrapPacket(header: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(header)
        var x = body.size
        do {
            var digit = x % 128
            x /= 128
            if (x > 0) digit = digit or 0x80
            out.write(digit)
        } while (x > 0)
        out.write(body)
        return out.toByteArray()
    }

    private fun readRemainingLength(inp: DataInputStream): Int {
        var multiplier = 1
        var value = 0
        while (true) {
            val encoded = inp.readUnsignedByte()
            value += (encoded and 127) * multiplier
            if ((encoded and 128) == 0) break
            multiplier *= 128
            if (multiplier > 128 * 128 * 128) throw RuntimeException("MQTT 包长度异常")
        }
        return value
    }
}

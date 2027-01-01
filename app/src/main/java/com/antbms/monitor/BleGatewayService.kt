package com.antbms.monitor

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

data class GatewayConfig(
    val enabled: Boolean = false,
    val bmsMac: String = "7B:BB:1E:FE:3A:FE",
    val pubSec: Int = 1
)

/**
 * 闲置安卓手机专用：ANT-BMS 蓝牙中继网关前台服务
 * 直连 ANT-BMS BLE (FFE0/FFE1) -> 解析 200B 遥测帧 -> 上报巴法云 MQTT + 接收 bmsctrl 远程控制
 */
class BleGatewayService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var gatt: BluetoothGatt? = null
    private var rwChar: BluetoothGattCharacteristic? = null
    private var mqttClient: MqttTcpClient? = null
    private var webServer: GatewayWebServer? = null
    @Volatile private var lastPayloadJson = "{}"
    private val logBuf = ArrayDeque<String>()
    private val logLock = Any()

    private val running = AtomicBoolean(false)
    @Volatile private var bleConnected = false
    @Volatile private var bleReady = false
    @Volatile private var mqttConnected = false
    @Volatile private var pausePollUntilMs = 0L
    @Volatile private var lastPubMs = 0L
    @Volatile private var lastHistPubMs = 0L
    @Volatile private var lastNotifMs = 0L
    @Volatile private var rxFrames = 0L
    @Volatile private var lastStatusText = "初始化中..."
    @Volatile private var lastMqttText = "未连接"

    private val rxBuf = ByteArrayOutputStream()
    private val rxLock = Any()

    // 当日充放电统计与功率历史
    private var statDay = ""
    private var chgKwh = 0.0
    private var dsgKwh = 0.0
    private var lastIntMs = 0L
    private var lastStatSaveMs = 0L

    private val pwEmpty = -32768
    private val pwHist60 = IntArray(60) { pwEmpty }
    private var pwHist60Idx = 0
    private var lastMinSlot = -1
    private var minPwSum = 0.0
    private var minPwCnt = 0

    private val pwDay96 = IntArray(96) { pwEmpty }
    private var lastDaySlot = -1
    private var slotPwSum = 0.0
    private var slotPwCnt = 0

    private val pollRunnable = object : Runnable {
        @SuppressLint("MissingPermission")
        override fun run() {
            if (!running.get()) return
            val now = System.currentTimeMillis()
            if (bleReady && rwChar != null && gatt != null && now >= pausePollUntilMs) {
                writeBleBytes(ANT_CMD_STATUS)
            } else if (!bleConnected) {
                connectBle()
            }
            mainHandler.postDelayed(this, 1500L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        loadDailyStats()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "antbms:ble_gateway").apply {
            setReferenceCounted(false)
            try { acquire() } catch (_: Exception) {}
        }
        startAsForeground("ANT BMS 蓝牙网关启动中...")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cfg = loadGatewayConfig(applicationContext)
        if (!cfg.enabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        running.set(true)
        isServiceRunning = true
        startMqttBridge()
        startWebServer()
        addLog("网关服务已启动 (MAC=${cfg.bmsMac}, 上报=${cfg.pubSec}s)")
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.postDelayed(pollRunnable, 400L)
        notifyLocalStatus()
        return START_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        isServiceRunning = false
        instance = null
        mainHandler.removeCallbacks(pollRunnable)
        saveDailyStats()
        closeGatt()
        try { webServer?.stop() } catch (_: Exception) {}
        webServer = null
        try { mqttClient?.stop() } catch (_: Exception) {}
        mqttClient = null
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        notifyLocalStatus()
        super.onDestroy()
    }

    private fun startAsForeground(content: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                GW_CHANNEL_ID,
                "蓝牙中继网关服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "闲置手机直连 ANT-BMS 蓝牙并转发 MQTT"
            }
            nm.createNotificationChannel(ch)
        }
        val notif = buildNotification(content)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(GW_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(GW_NOTIF_ID, notif)
        }
    }

    private fun buildNotification(content: String): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 4001, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, GW_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("ANT BMS 蓝牙中继网关运行中")
            .setContentText(content)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(content: String) {
        val now = System.currentTimeMillis()
        if (now - lastNotifMs < 4000L) return
        lastNotifMs = now
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(GW_NOTIF_ID, buildNotification(content))
        } catch (_: Exception) {}
    }

    private fun addLog(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date())
        synchronized(logLock) {
            logBuf.addLast("[$ts] $msg")
            while (logBuf.size > 120) logBuf.removeFirst()
        }
        Log.i("AntBmsGw", msg)
    }

    private fun getLogsText(): String = synchronized(logLock) {
        logBuf.joinToString("\n")
    }

    private fun startWebServer() {
        if (webServer != null) return
        webServer = GatewayWebServer(
            port = 8080,
            onGetStatus = { getStatusJson(applicationContext) },
            onGetLatest = { lastPayloadJson },
            onGetLogs = { getLogsText() },
            onCtrl = { cmd ->
                addLog("[WEB-CTRL] $cmd")
                sendControlCommand(cmd)
            }
        ).also { it.start() }
        addLog("网页后台已启动: http://<手机IP>:8080")
    }

    private fun startMqttBridge() {
        val baseCfg = BmsAlertHelper.loadMqttConfig(applicationContext)
        // 网关端订阅控制主题 (bmsctrl)，往数据主题 (bms) 发布
        val gwMqttCfg = baseCfg.copy(subTopic = baseCfg.ctrlTopic)
        try { mqttClient?.stop() } catch (_: Exception) {}
        mqttClient = MqttTcpClient(
            onStatus = { ok, msg ->
                mqttConnected = ok
                lastMqttText = msg
                addLog("[MQTT] $msg")
                notifyLocalStatus()
            },
            onMessage = { _, payload ->
                handleCtrlPayload(payload)
            }
        ).also {
            it.start(gwMqttCfg)
        }
    }

    private fun handleCtrlPayload(payload: String) {
        val cmd = try {
            val t = payload.trim()
            if (t.startsWith("{")) JSONObject(t).optString("cmd", "") else t
        } catch (_: Exception) {
            payload.trim()
        }
        if (cmd == "get_hist") {
            publishPowerHistory()
            return
        }
        if (cmd.isNotBlank()) {
            sendControlCommand(cmd)
        }
    }

    fun sendControlCommand(cmd: String): Boolean {
        val frame = when (cmd) {
            "chg_on"  -> ANT_CMD_CHG_ON
            "chg_off" -> ANT_CMD_CHG_OFF
            "dsg_on"  -> ANT_CMD_DSG_ON
            "dsg_off" -> ANT_CMD_DSG_OFF
            "bal_on"  -> ANT_CMD_BAL_ON
            "bal_off" -> ANT_CMD_BAL_OFF
            else -> return false
        }
        if (!bleReady || rwChar == null || gatt == null) return false
        pausePollUntilMs = System.currentTimeMillis() + 1200L
        Thread {
            try {
                Thread.sleep(150)
                // ANT-BMS 2021+ 控制前必须先发送 22 字节 Level-5 认证帧（拆 20+2 兼容默认 MTU=23）
                writeBleBytes(ANT_CMD_AUTH.copyOfRange(0, 20))
                Thread.sleep(45)
                writeBleBytes(ANT_CMD_AUTH.copyOfRange(20, 22))
                Thread.sleep(180)
                writeBleBytes(frame)
                Log.i("AntBmsGw", "Sent BLE control: $cmd")
            } catch (e: Exception) {
                Log.e("AntBmsGw", "Control error: ${e.message}")
            }
        }.start()
        return true
    }

    @SuppressLint("MissingPermission")
    private fun connectBle() {
        val gwCfg = loadGatewayConfig(applicationContext)
        val mac = gwCfg.bmsMac.trim().uppercase(Locale.US)
        if (mac.length < 11) {
            lastStatusText = "未填写 BMS MAC"
            notifyLocalStatus()
            return
        }
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bm?.adapter
        if (adapter == null || !adapter.isEnabled) {
            lastStatusText = "请先打开手机蓝牙"
            notifyLocalStatus()
            return
        }
        if (gatt != null) return
        try {
            val dev: BluetoothDevice = adapter.getRemoteDevice(mac)
            lastStatusText = "正在连接 $mac..."
            notifyLocalStatus()
            gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                dev.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } else {
                dev.connectGatt(this, false, gattCallback)
            }
        } catch (e: Exception) {
            lastStatusText = "BLE 连接异常: ${e.message}"
            notifyLocalStatus()
        }
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        bleConnected = false
        bleReady = false
        rwChar = null
        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null
    }

    @SuppressLint("MissingPermission")
    private fun writeBleBytes(data: ByteArray) {
        val g = gatt ?: return
        val c = rwChar ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
            } else {
                @Suppress("DEPRECATION")
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                c.value = data
                @Suppress("DEPRECATION")
                g.writeCharacteristic(c)
            }
        } catch (_: Exception) {}
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                bleConnected = true
                lastStatusText = "蓝牙已连接，发现服务中..."
                notifyLocalStatus()
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                lastStatusText = "蓝牙已断开 (status=$status)，准备重连..."
                closeGatt()
                notifyLocalStatus()
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                lastStatusText = "发现服务失败 ($status)"
                closeGatt()
                notifyLocalStatus()
                return
            }
            val svc = g.getService(ANT_SVC_UUID)
            var ch = svc?.getCharacteristic(ANT_CHR_UUID)
            if (ch == null && svc != null) {
                ch = svc.characteristics.firstOrNull {
                    (it.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                }
            }
            if (ch == null) {
                lastStatusText = "未找到 ANT-BMS FFE0/FFE1 特征"
                closeGatt()
                notifyLocalStatus()
                return
            }
            rwChar = ch
            g.setCharacteristicNotification(ch, true)
            val desc = ch.getDescriptor(CCCD_UUID)
            if (desc != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(desc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(desc)
                }
            }
            bleReady = true
            lastStatusText = "蓝牙已就绪 (FFE1)"
            notifyLocalStatus()
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val data = c.value ?: return
            onBleBytesReceived(data)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            onBleBytesReceived(value)
        }
    }

    private fun onBleBytesReceived(chunk: ByteArray) {
        if (chunk.isEmpty()) return
        var completeFrame: ByteArray? = null
        synchronized(rxLock) {
            if (rxBuf.size() + chunk.size > 512) rxBuf.reset()
            rxBuf.write(chunk)
            var bytes = rxBuf.toByteArray()
            if (bytes.size >= 2 && (bytes[0] != 0x7E.toByte() || bytes[1] != 0xA1.toByte())) {
                var start = -1
                for (i in 1 until bytes.size - 1) {
                    if (bytes[i] == 0x7E.toByte() && bytes[i + 1] == 0xA1.toByte()) {
                        start = i
                        break
                    }
                }
                rxBuf.reset()
                if (start >= 0) {
                    rxBuf.write(bytes, start, bytes.size - start)
                    bytes = rxBuf.toByteArray()
                } else {
                    return
                }
            }
            if (bytes.size >= 10 &&
                bytes[bytes.size - 2] == 0xAA.toByte() &&
                bytes[bytes.size - 1] == 0x55.toByte()
            ) {
                completeFrame = bytes
                rxBuf.reset()
            }
        }
        completeFrame?.let { parseAndDispatchAntFrame(it) }
    }

    private fun crc16Modbus(data: ByteArray, offset: Int, len: Int): Int {
        var crc = 0xFFFF
        for (i in offset until offset + len) {
            crc = crc xor (data[i].toInt() and 0xFF)
            for (b in 0 until 8) {
                crc = if ((crc and 1) != 0) (crc ushr 1) xor 0xA001 else (crc ushr 1)
            }
        }
        return crc and 0xFFFF
    }

    private fun u16(f: ByteArray, off: Int): Int =
        (f[off].toInt() and 0xFF) or ((f[off + 1].toInt() and 0xFF) shl 8)

    private fun s16(f: ByteArray, off: Int): Int {
        val v = u16(f, off)
        return if (v >= 0x8000) v - 0x10000 else v
    }

    private fun u32(f: ByteArray, off: Int): Long =
        (f[off].toLong() and 0xFFL) or
            ((f[off + 1].toLong() and 0xFFL) shl 8) or
            ((f[off + 2].toLong() and 0xFFL) shl 16) or
            ((f[off + 3].toLong() and 0xFFL) shl 24)

    private fun getPhoneTempC(): Double {
        return try {
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val t = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
            t / 10.0
        } catch (_: Exception) {
            0.0
        }
    }

    private fun parseAndDispatchAntFrame(f: ByteArray) {
        if (f.size < 160 || f[2] != 0x11.toByte()) return
        val crcCalc = crc16Modbus(f, 1, f.size - 5)
        val crcPkt = u16(f, f.size - 4)
        if (crcCalc != crcPkt) return

        val numCells = (f[9].toInt() and 0xFF).let { if (it in 1..32) it else 31 }
        val numTemps = f[8].toInt() and 0xFF
        val cellStart = 34

        var sumMv = 0.0
        var maxMv = 0.0
        var minMv = 99999.0
        var validCells = 0
        for (i in 0 until numCells) {
            if (cellStart + i * 2 + 1 >= f.size - 4) break
            val mv = u16(f, cellStart + i * 2).toDouble()
            if (mv in 1000.0..5000.0) {
                sumMv += mv
                if (mv > maxMv) maxMv = mv
                if (mv < minMv) minMv = mv
                validCells++
            }
        }
        val maxCell = if (validCells > 0) maxMv / 1000.0 else 0.0
        val minCell = if (validCells > 0) minMv / 1000.0 else 0.0
        val avgCell = if (validCells > 0) (sumMv / validCells) / 1000.0 else 0.0

        val tOff = cellStart + numCells * 2
        val totalTempSlots = if (numTemps in 1..8) numTemps + 2 else 6
        if (tOff + totalTempSlots * 2 + 32 >= f.size - 4) return

        fun readTemp(idx: Int): Double =
            if (idx < totalTempSlots) s16(f, tOff + idx * 2).toDouble() else 0.0

        val t1 = readTemp(0)
        val t2 = readTemp(1)
        val t3 = readTemp(2)
        val t4 = readTemp(3)
        val tMos = readTemp(if (totalTempSlots >= 2) totalTempSlots - 2 else 0)
        val tBal = readTemp(if (totalTempSlots >= 1) totalTempSlots - 1 else 0)

        val off = tOff + totalTempSlots * 2
        val totalV = u16(f, off) / 100.0
        val currentA = s16(f, off + 2) / 10.0
        val soc = u16(f, off + 4).toDouble()
        val dsgMos = f[off + 8].toInt() and 0xFF
        val chgMos = f[off + 9].toInt() and 0xFF
        val bal = f[off + 10].toInt() and 0xFF

        val totAhRaw = u32(f, off + 12)
        val totalAh = if (totAhRaw > 0) totAhRaw / 1_000_000.0 else 100.0
        val remainAh = u32(f, off + 16) / 1_000_000.0
        val cycleAh = u32(f, off + 20) / 1_000.0
        val upSec = u32(f, off + 28)

        rxFrames++
        updateDailyAndHist(totalV, currentA)
        val dCyc = (chgKwh + dsgKwh) / 20.0
        val gwCfg = loadGatewayConfig(applicationContext)

        val payload = JSONObject().apply {
            put("mac", gwCfg.bmsMac)
            put("name", "ANT@BLE32BHUB-277W")
            put("sw", "32BHUB02-240628C")
            put("hw", "32BHA6TB080A")
            put("type", "铁锂")
            put("up", upSec)
            put("soc", Math.round(soc).toInt())
            put("v", String.format(Locale.US, "%.2f", totalV).toDouble())
            put("i", String.format(Locale.US, "%.1f", currentA).toDouble())
            put("ca", String.format(Locale.US, "%.1f", totalAh).toDouble())
            put("rn", String.format(Locale.US, "%.2f", remainAh).toDouble())
            put("cy", String.format(Locale.US, "%.3f", cycleAh).toDouble())
            put("cmax", String.format(Locale.US, "%.3f", maxCell).toDouble())
            put("cmin", String.format(Locale.US, "%.3f", minCell).toDouble())
            put("cavg", String.format(Locale.US, "%.3f", avgCell).toDouble())
            put("cm", chgMos)
            put("dm", dsgMos)
            put("bl", bal)
            put("blt", if (bal > 0) "均衡中" else "关闭")
            put("tm", tMos)
            put("tb", tBal)
            put("t1", t1)
            put("t2", t2)
            put("t3", t3)
            put("t4", t4)
            put("et", String.format(Locale.US, "%.1f", getPhoneTempC()).toDouble())
            put("dkc", String.format(Locale.US, "%.2f", chgKwh).toDouble())
            put("dkd", String.format(Locale.US, "%.2f", dsgKwh).toDouble())
            put("dcy", String.format(Locale.US, "%.2f", dCyc).toDouble())
            put("ble", 1)
            put("rx", rxFrames)
            put("pt", JSONArray())
            put("wn", JSONArray())
        }.toString()

        // 1) 更新本机小组件与本地大屏 + 缓存给网页后台
        lastPayloadJson = payload
        if (rxFrames <= 5L || rxFrames % 10L == 0L) {
            addLog(String.format(Locale.US, "[BLE] #%d V=%.2fV I=%.1fA SOC=%d%% T=%.0f/%.0fC", rxFrames, totalV, currentA, Math.round(soc).toInt(), tMos, t1))
        }
        BmsAlertHelper.handleTelemetry(applicationContext, payload)
        for (cb in localTelemetryListeners) {
            try { cb(payload) } catch (_: Exception) {}
        }

        // 2) 更新状态栏常驻通知
        val stateTxt = when {
            currentA < -0.1 -> "充电"
            currentA > 0.1 -> "放电"
            else -> "静置"
        }
        val mqttTag = if (mqttConnected) "MQTT在线" else "MQTT重连中"
        updateNotification(
            String.format(Locale.US, "SOC %d%% · %.1fV · %s %.1fA · %s", Math.round(soc).toInt(), totalV, stateTxt, Math.abs(currentA), mqttTag)
        )

        // 3) 按间隔发布到 MQTT（巴法云 bms 主题）
        val now = System.currentTimeMillis()
        val pubIntervalMs = gwCfg.pubSec.coerceIn(1, 60) * 1000L
        if (mqttConnected && now - lastPubMs >= pubIntervalMs) {
            lastPubMs = now
            val mqttCfg = BmsAlertHelper.loadMqttConfig(applicationContext)
            mqttClient?.publish(mqttCfg.subTopic, payload)
        }
        if (mqttConnected && now - lastHistPubMs >= 60_000L) {
            lastHistPubMs = now
            publishPowerHistory()
        }
        if (rxFrames % 5L == 0L) notifyLocalStatus()
    }

    private fun updateDailyAndHist(v: Double, i: Double) {
        val now = System.currentTimeMillis()
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date(now))
        if (statDay != today) {
            if (statDay.isNotEmpty()) {
                chgKwh = 0.0
                dsgKwh = 0.0
                pwDay96.fill(pwEmpty)
            }
            statDay = today
            saveDailyStats()
        }
        if (lastIntMs > 0L && now > lastIntMs) {
            val dtSec = (now - lastIntMs) / 1000.0
            if (dtSec in 0.05..15.0) {
                val kwh = Math.abs(v * i) * (dtSec / 3600.0) / 1000.0
                if (i < -0.1) chgKwh += kwh
                else if (i > 0.1) dsgKwh += kwh
            }
        }
        lastIntMs = now
        if (now - lastStatSaveMs >= 60_000L) saveDailyStats()

        // 功率采样（1 分钟 60 点 + 08:00~24:00 10 分钟 96 点）
        val pwW = v * i
        val cal = Calendar.getInstance()
        val mSlot = (now / 60_000L).toInt()
        if (mSlot == lastMinSlot) {
            minPwSum += pwW; minPwCnt++
        } else {
            if (lastMinSlot >= 0) pwHist60Idx = (pwHist60Idx + 1) % 60
            minPwSum = pwW; minPwCnt = 1; lastMinSlot = mSlot
        }
        pwHist60[pwHist60Idx] = Math.round((minPwSum / minPwCnt) / 10.0).toInt().coerceIn(-3000, 3000)

        val minOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        if (minOfDay in 480 until 1440) {
            val slot = (minOfDay - 480) / 10
            if (slot == lastDaySlot) {
                slotPwSum += pwW; slotPwCnt++
            } else {
                slotPwSum = pwW; slotPwCnt = 1; lastDaySlot = slot
            }
            pwDay96[slot] = Math.round((slotPwSum / slotPwCnt) / 10.0).toInt().coerceIn(-3000, 3000)
        }
    }

    private fun publishPowerHistory() {
        val h60 = JSONArray()
        for (k in 0 until 60) {
            val idx = (pwHist60Idx + 1 + k) % 60
            val v = pwHist60[idx]
            h60.put(if (v == pwEmpty) JSONObject.NULL else v)
        }
        val d96 = JSONArray()
        for (k in 0 until 96) {
            val v = pwDay96[k]
            d96.put(if (v == pwEmpty) JSONObject.NULL else v)
        }
        val cal = Calendar.getInstance()
        val msg = JSONObject().apply {
            put("type", "pwhist")
            put("m", cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE))
            put("h60", h60)
            put("d96", d96)
        }.toString()
        val mqttCfg = BmsAlertHelper.loadMqttConfig(applicationContext)
        mqttClient?.publish(mqttCfg.subTopic, msg)
        for (cb in localTelemetryListeners) {
            try { cb(msg) } catch (_: Exception) {}
        }
    }

    private fun loadDailyStats() {
        val sp = getSharedPreferences("ant_bms_gw_daily", Context.MODE_PRIVATE)
        statDay = sp.getString("day", "") ?: ""
        chgKwh = sp.getFloat("chg", 0f).toDouble()
        dsgKwh = sp.getFloat("dsg", 0f).toDouble()
    }

    private fun saveDailyStats() {
        lastStatSaveMs = System.currentTimeMillis()
        getSharedPreferences("ant_bms_gw_daily", Context.MODE_PRIVATE).edit()
            .putString("day", statDay)
            .putFloat("chg", chgKwh.toFloat())
            .putFloat("dsg", dsgKwh.toFloat())
            .apply()
    }

    private fun notifyLocalStatus() {
        val st = getStatusJson(applicationContext)
        for (cb in localStatusListeners) {
            try { cb(st) } catch (_: Exception) {}
        }
    }

    companion object {
        private const val PREF_GW = "ant_bms_gateway"
        private const val GW_CHANNEL_ID = "ant_bms_gw_v1"
        private const val GW_NOTIF_ID = 4001

        private val ANT_SVC_UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
        private val ANT_CHR_UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
        private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private val ANT_CMD_STATUS = byteArrayOf(0x7E, 0xA1.toByte(), 0x01, 0x00, 0x00, 0xBE.toByte(), 0x18, 0x55, 0xAA.toByte(), 0x55)
        private val ANT_CMD_AUTH = byteArrayOf(
            0x7E, 0xA1.toByte(), 0x23, 0x6A, 0x01, 0x0C,
            0x31, 0x32, 0x33, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x61, 0x62, 0x63,
            0x20, 0x62, 0xAA.toByte(), 0x55
        )
        private val ANT_CMD_DSG_OFF = byteArrayOf(0x7E, 0xA1.toByte(), 0x51, 0x01, 0x00, 0x00, 0xD8.toByte(), 0xE5.toByte(), 0xAA.toByte(), 0x55)
        private val ANT_CMD_DSG_ON  = byteArrayOf(0x7E, 0xA1.toByte(), 0x51, 0x03, 0x00, 0x00, 0x79, 0x25, 0xAA.toByte(), 0x55)
        private val ANT_CMD_CHG_OFF = byteArrayOf(0x7E, 0xA1.toByte(), 0x51, 0x04, 0x00, 0x00, 0xC8.toByte(), 0xE4.toByte(), 0xAA.toByte(), 0x55)
        private val ANT_CMD_CHG_ON  = byteArrayOf(0x7E, 0xA1.toByte(), 0x51, 0x06, 0x00, 0x00, 0x69, 0x24, 0xAA.toByte(), 0x55)
        private val ANT_CMD_BAL_ON  = byteArrayOf(0x7E, 0xA1.toByte(), 0x51, 0x0D, 0x00, 0x00, 0x18, 0xE6.toByte(), 0xAA.toByte(), 0x55)
        private val ANT_CMD_BAL_OFF = byteArrayOf(0x7E, 0xA1.toByte(), 0x51, 0x0E, 0x00, 0x00, 0xE8.toByte(), 0xE6.toByte(), 0xAA.toByte(), 0x55)

        @Volatile var instance: BleGatewayService? = null
        @Volatile var isServiceRunning: Boolean = false
        val localTelemetryListeners = CopyOnWriteArrayList<(String) -> Unit>()
        val localStatusListeners = CopyOnWriteArrayList<(String) -> Unit>()

        fun loadGatewayConfig(context: Context): GatewayConfig {
            val sp = context.getSharedPreferences(PREF_GW, Context.MODE_PRIVATE)
            return GatewayConfig(
                enabled = sp.getBoolean("enabled", false),
                bmsMac = sp.getString("bms_mac", "7B:BB:1E:FE:3A:FE") ?: "7B:BB:1E:FE:3A:FE",
                pubSec = sp.getInt("pub_sec", 1).coerceIn(1, 60)
            )
        }

        fun saveGatewayConfig(context: Context, enabled: Boolean, bmsMac: String, pubSec: Int) {
            context.getSharedPreferences(PREF_GW, Context.MODE_PRIVATE).edit()
                .putBoolean("enabled", enabled)
                .putString("bms_mac", bmsMac.trim().uppercase(Locale.US))
                .putInt("pub_sec", pubSec.coerceIn(1, 60))
                .apply()
            syncServiceState(context)
        }

        fun hasBlePermissions(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
                    context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED
            } else {
                context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
            }
        }

        fun syncServiceState(context: Context) {
            val cfg = loadGatewayConfig(context)
            val intent = Intent(context, BleGatewayService::class.java)
            if (cfg.enabled) {
                if (!hasBlePermissions(context)) {
                    Log.w("AntBmsGw", "Missing BLE permissions, waiting for user grant")
                    return
                }
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(intent)
                    } else {
                        context.startService(intent)
                    }
                } catch (e: Exception) {
                    Log.e("AntBmsGw", "startForegroundService failed: ${e.message}")
                }
            } else {
                try { context.stopService(intent) } catch (_: Exception) {}
            }
        }

        fun getStatusJson(context: Context): String {
            val cfg = loadGatewayConfig(context)
            val inst = instance
            return JSONObject().apply {
                put("enabled", cfg.enabled)
                put("bmsMac", cfg.bmsMac)
                put("pubSec", cfg.pubSec)
                put("running", isServiceRunning)
                put("bleConnected", inst?.bleConnected ?: false)
                put("bleStatus", inst?.lastStatusText ?: if (cfg.enabled) "待启动" else "未开启")
                put("mqttConnected", inst?.mqttConnected ?: false)
                put("mqttStatus", inst?.lastMqttText ?: "未开启")
                put("rxFrames", inst?.rxFrames ?: 0L)
            }.toString()
        }

        @SuppressLint("MissingPermission")
        fun scanNearbyBle(context: Context, onResult: (String) -> Unit) {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val scanner = bm?.adapter?.bluetoothLeScanner
            if (scanner == null) {
                onResult("[]")
                return
            }
            val found = linkedMapOf<String, Pair<String, Int>>()
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    val dev = result.device ?: return
                    val mac = dev.address ?: return
                    val rawName = (dev.name ?: result.scanRecord?.deviceName ?: "").replace(Regex("[\\x00-\\x1F\\x7F]"), "").trim()
                    val old = found[mac]
                    val bestName = if (rawName.isNotEmpty()) rawName else (old?.first ?: "")
                    found[mac] = Pair(bestName, result.rssi)
                }
            }
            try {
                scanner.startScan(cb)
                Handler(Looper.getMainLooper()).postDelayed({
                    try { scanner.stopScan(cb) } catch (_: Exception) {}
                    val arr = JSONArray()
                    found.entries
                        .sortedByDescending { it.value.second }
                        .take(20)
                        .forEach { (mac, pair) ->
                            arr.put(JSONObject().apply {
                                put("mac", mac)
                                put("name", pair.first.ifEmpty { "(未知设备)" })
                                put("rssi", pair.second)
                            })
                        }
                    onResult(arr.toString())
                }, 4000L)
            } catch (_: Exception) {
                onResult("[]")
            }
        }
    }
}

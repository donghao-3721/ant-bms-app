package com.antbms.monitor

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var mqttClient: MqttTcpClient
    private val prefs by lazy { getSharedPreferences("ant_bms_mqtt", Context.MODE_PRIVATE) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.cacheMode = WebSettings.LOAD_NO_CACHE
        settings.allowFileAccess = true

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(JsBridge(), "AndroidMqtt")
        setContentView(webView)

        mqttClient = MqttTcpClient(
            onStatus = { connected, msg ->
                val js = "window.onMqttStatus && window.onMqttStatus($connected, ${JSONObject.quote(msg)});"
                runOnUiThread { webView.evaluateJavascript(js, null) }
            },
            onMessage = { topic, payload ->
                BmsAlertHelper.handleTelemetry(applicationContext, payload)
                val js = "window.onMqttMessage && window.onMqttMessage(${JSONObject.quote(topic)}, ${JSONObject.quote(payload)});"
                runOnUiThread { webView.evaluateJavascript(js, null) }
            }
        )

        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        } else {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
        if (perms.isNotEmpty()) {
            requestPermissions(perms.toTypedArray(), 100)
        }

        BmsWidgetProvider.scheduleNext(applicationContext)
        BleGatewayService.localTelemetryListeners.add(localGwTelemetryCb)
        BleGatewayService.localStatusListeners.add(localGwStatusCb)
        webView.loadUrl("file:///android_asset/index.html")
        startWeatherLoop()
    }

    private val localGwTelemetryCb: (String) -> Unit = { payload ->
        val js = "window.onMqttMessage && window.onMqttMessage('ble_local', ${JSONObject.quote(payload)});"
        runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    private val localGwStatusCb: (String) -> Unit = { statusJson ->
        val js = "window.onGatewayStatus && window.onGatewayStatus($statusJson);"
        runOnUiThread { webView.evaluateJavascript(js, null) }
        try {
            val o = JSONObject(statusJson)
            if (o.optBoolean("enabled", false)) {
                val ok = o.optBoolean("bleConnected", false) || o.optBoolean("mqttConnected", false)
                val msg = "蓝牙网关: ${o.optString("bleStatus")} | ${o.optString("mqttStatus")}"
                val js2 = "window.onMqttStatus && window.onMqttStatus($ok, ${JSONObject.quote(msg)});"
                runOnUiThread { webView.evaluateJavascript(js2, null) }
            }
        } catch (_: Exception) {}
    }

    private fun ensureBlePermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        } else {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
        if (perms.isNotEmpty()) {
            requestPermissions(perms.toTypedArray(), 102)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (BleGatewayService.loadGatewayConfig(applicationContext).enabled &&
            BleGatewayService.hasBlePermissions(applicationContext)
        ) {
            mqttClient.stop()
            BleGatewayService.syncServiceState(applicationContext)
        }
    }

    override fun onStart() {
        super.onStart()
        val gwCfg = BleGatewayService.loadGatewayConfig(applicationContext)
        if (gwCfg.enabled) {
            // 网关模式下仅由 BleGatewayService 维护唯一 MQTT 会话，避免巴法云同私钥冲突
            mqttClient.stop()
            if (BleGatewayService.hasBlePermissions(applicationContext)) {
                BleGatewayService.syncServiceState(applicationContext)
            } else {
                ensureBlePermissions()
            }
        } else {
            mqttClient.start(loadConfig())
        }
    }

    override fun onStop() {
        // 退到后台时优雅断开前台长连接，避免与桌面小组件后台定时拉取争抢巴法云同一私钥会话
        mqttClient.stop()
        super.onStop()
    }

    private val weatherHandler = Handler(Looper.getMainLooper())
    private val weatherRunnable = object : Runnable {
        override fun run() {
            fetchLocalWeather()
            weatherHandler.postDelayed(this, 15L * 60L * 1000L) // 每 15 分钟更新一次当地气温
        }
    }

    private fun startWeatherLoop() {
        weatherHandler.postDelayed(weatherRunnable, 1500L)
    }

    override fun onDestroy() {
        BleGatewayService.localTelemetryListeners.remove(localGwTelemetryCb)
        BleGatewayService.localStatusListeners.remove(localGwStatusCb)
        weatherHandler.removeCallbacks(weatherRunnable)
        mqttClient.stop()
        super.onDestroy()
    }

    private fun fetchLocalWeather() {
        Thread {
            try {
                // 默认查询巩义市（34.7483, 112.9825），若有定位则优先用真实坐标
                var lat = 34.7483
                var lon = 112.9825
                var place = "巩义市"
                if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                    checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                ) {
                    val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
                    val loc: Location? = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                        ?: lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                    if (loc != null) {
                        lat = loc.latitude
                        lon = loc.longitude
                        try {
                            @Suppress("DEPRECATION")
                            val addrs = Geocoder(this@MainActivity, Locale.CHINA).getFromLocation(lat, lon, 1)
                            if (!addrs.isNullOrEmpty()) {
                                val a = addrs[0]
                                val p = a.subLocality?.takeIf { it.isNotBlank() }
                                    ?: a.locality?.takeIf { it.isNotBlank() }
                                    ?: a.subAdminArea?.takeIf { it.isNotBlank() }
                                if (!p.isNullOrBlank()) place = p
                            }
                        } catch (_: Exception) {}
                    }
                }

                val url = URL(
                    String.format(
                        Locale.US,
                        "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&current_weather=true",
                        lat, lon
                    )
                )
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 6000
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val cw = JSONObject(body).getJSONObject("current_weather")
                val temp = Math.round(cw.getDouble("temperature")).toInt()
                val wCode = cw.optInt("weathercode", 0)
                val cond = when (wCode) {
                    0 -> "晴"
                    1, 2 -> "多云"
                    3 -> "阴"
                    45, 48 -> "雾"
                    51, 53, 55, 56, 57 -> "毛毛雨"
                    61, 63, 65 -> "雨"
                    66, 67 -> "冻雨"
                    71, 73, 75, 77 -> "雪"
                    80, 81, 82 -> "阵雨"
                    85, 86 -> "阵雪"
                    95, 96, 99 -> "雷阵雨"
                    else -> "晴"
                }
                val payload = JSONObject().apply {
                    put("place", place)
                    put("cond", cond)
                    put("temp", temp)
                    put("code", wCode)
                }.toString()
                val js = "window.onWeatherData && window.onWeatherData($payload);"
                runOnUiThread { webView.evaluateJavascript(js, null) }
            } catch (_: Exception) {}
        }.apply { isDaemon = true; start() }
    }

    private fun loadConfig(): MqttConfig = BmsAlertHelper.loadMqttConfig(applicationContext)

    inner class JsBridge {
        @JavascriptInterface
        fun getConfig(): String {
            val c = loadConfig()
            return JSONObject().apply {
                put("host", c.host)
                put("port", c.port)
                put("clientId", c.clientId)
                put("username", c.username)
                put("password", c.password)
                put("subTopic", c.subTopic)
                put("ctrlTopic", c.ctrlTopic)
                put("useTls", c.useTls)
            }.toString()
        }

        @JavascriptInterface
        fun saveConfig(jsonStr: String): Boolean {
            return try {
                val o = JSONObject(jsonStr)
                prefs.edit()
                    .putString("host", o.optString("host", "mqtt.bemfa.com").trim())
                    .putInt("port", o.optInt("port", 9501))
                    .putString("clientId", o.optString("clientId", "").trim())
                    .putString("username", o.optString("username", "").trim())
                    .putString("password", o.optString("password", ""))
                    .putString("subTopic", o.optString("subTopic", "bms").trim())
                    .putString("ctrlTopic", o.optString("ctrlTopic", "bmsctrl").trim())
                    .putBoolean("useTls", o.optBoolean("useTls", false))
                    .apply()
                Thread { mqttClient.start(loadConfig()) }.start()
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun reconnect() {
            Thread { mqttClient.start(loadConfig()) }.start()
        }

        @JavascriptInterface
        fun publishCtrl(cmd: String): Boolean {
            if (BleGatewayService.loadGatewayConfig(applicationContext).enabled) {
                return BleGatewayService.instance?.sendControlCommand(cmd) ?: false
            }
            val c = loadConfig()
            val payload = JSONObject().put("cmd", cmd).toString()
            return mqttClient.publish(c.ctrlTopic, payload)
        }

        @JavascriptInterface
        fun isConnected(): Boolean = mqttClient.isConnected()

        @JavascriptInterface
        fun getAppVersion(): String {
            return try {
                val pInfo = packageManager.getPackageInfo(packageName, 0)
                "v" + (pInfo.versionName ?: "1.0.0")
            } catch (_: Exception) {
                "v1.0.0"
            }
        }

        @JavascriptInterface
        fun getAlertConfig(): String {
            val a = BmsAlertHelper.loadAlertConfig(applicationContext)
            return JSONObject().apply {
                put("lowEnabled", a.lowEnabled)
                put("lowSoc", a.lowSoc)
                put("highEnabled", a.highEnabled)
                put("highSoc", a.highSoc)
            }.toString()
        }

        @JavascriptInterface
        fun saveAlertConfig(jsonStr: String): Boolean {
            return BmsAlertHelper.saveAlertConfig(applicationContext, jsonStr)
        }

        @JavascriptInterface
        fun refreshWeather() {
            fetchLocalWeather()
        }

        @JavascriptInterface
        fun getWidgetConfig(): String {
            return JSONObject().apply {
                put("refreshMin", BmsWidgetProvider.getRefreshMinutes(applicationContext))
                put("style", BmsWidgetProvider.getWidgetStyle(applicationContext))
                put("bgStatus", BmsWidgetProvider.getBgStatusSummary(applicationContext))
                put("exactAlarmOk", BmsWidgetProvider.canScheduleExact(applicationContext))
            }.toString()
        }

        @JavascriptInterface
        fun saveWidgetConfig(jsonStr: String): Boolean {
            return try {
                val o = JSONObject(jsonStr)
                BmsWidgetProvider.saveWidgetSettings(
                    applicationContext,
                    o.optInt("refreshMin", 10),
                    o.optString("style", "classic")
                )
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun getGatewayConfig(): String = BleGatewayService.getStatusJson(applicationContext)

        @JavascriptInterface
        fun saveGatewayConfig(jsonStr: String): Boolean {
            return try {
                val o = JSONObject(jsonStr)
                val en = o.optBoolean("enabled", true)
                val mac = o.optString("bmsMac", "7B:BB:1E:FE:3A:FE")
                val pubSec = o.optInt("pubSec", 1)
                if (en) runOnUiThread { ensureBlePermissions() }
                BleGatewayService.saveGatewayConfig(applicationContext, en, mac, pubSec)
                if (en) {
                    mqttClient.stop()
                } else {
                    Thread { mqttClient.start(loadConfig()) }.start()
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun scanBleDevices() {
            runOnUiThread { ensureBlePermissions() }
            BleGatewayService.scanNearbyBle(applicationContext) { listJson ->
                val js = "window.onBleScanResult && window.onBleScanResult($listJson);"
                runOnUiThread { webView.evaluateJavascript(js, null) }
            }
        }
    }
}

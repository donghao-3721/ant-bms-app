package com.antbms.monitor

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }

        BmsWidgetProvider.scheduleNext(applicationContext)
        webView.loadUrl("file:///android_asset/index.html")
        mqttClient.start(loadConfig())
    }

    override fun onDestroy() {
        mqttClient.stop()
        super.onDestroy()
    }

    private fun loadConfig(): MqttConfig = MqttConfig(
        host = prefs.getString("host", "mqtt.bemfa.com") ?: "mqtt.bemfa.com",
        port = prefs.getInt("port", 9501),
        clientId = prefs.getString("clientId", "") ?: "",
        username = prefs.getString("username", "") ?: "",
        password = prefs.getString("password", "") ?: "",
        subTopic = prefs.getString("subTopic", "bms") ?: "bms",
        ctrlTopic = prefs.getString("ctrlTopic", "bmsctrl") ?: "bmsctrl",
        useTls = prefs.getBoolean("useTls", false)
    )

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
    }
}

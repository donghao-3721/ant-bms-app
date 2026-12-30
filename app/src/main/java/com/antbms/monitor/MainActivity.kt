package com.antbms.monitor

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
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
                try {
                    val o = JSONObject(payload)
                    val soc = "${Math.round(o.optDouble("soc", 0.0))}%"
                    val v = o.optDouble("v", 0.0)
                    val i = o.optDouble("i", 0.0)
                    val w = Math.round(v * i)
                    val vip = String.format("%.2fV  %.1fA  %dW", v, i, w)
                    val cm = if (o.optInt("cm", 0) == 1) "开" else "关"
                    val dm = if (o.optInt("dm", 0) == 1) "开" else "关"
                    val bl = if (o.optInt("bl", 0) > 0) "开" else "关"
                    val tm = o.optDouble("tm", 0.0)
                    val tStr = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
                    BmsWidgetProvider.saveAndRefresh(
                        applicationContext,
                        soc, vip,
                        "充:$cm  放:$dm  均衡:$bl",
                        String.format("MOS:%.1f°C  更新:%s", tm, tStr)
                    )
                } catch (_: Exception) {}
                val js = "window.onMqttMessage && window.onMqttMessage(${JSONObject.quote(topic)}, ${JSONObject.quote(payload)});"
                runOnUiThread { webView.evaluateJavascript(js, null) }
            }
        )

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
    }
}

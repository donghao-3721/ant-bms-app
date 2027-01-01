package com.antbms.monitor

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 轻量内置 HTTP 网页后台（默认端口 8080，零第三方依赖）
 * 提供：
 *   GET  /            -> 实时状态、BMS 参数、控制与日志大屏
 *   GET  /api/latest  -> 最新一帧 BMS JSON
 *   GET  /api/status  -> 网关连接状态 JSON
 *   GET  /logs        -> 最近运行日志
 *   POST /api/ctrl?cmd=chg_on|chg_off|dsg_on|dsg_off|bal_on|bal_off
 */
class GatewayWebServer(
    private val port: Int = 8080,
    private val onGetStatus: () -> String,
    private val onGetLatest: () -> String,
    private val onGetLogs: () -> String,
    private val onCtrl: (String) -> Boolean
) {
    private val running = AtomicBoolean(false)
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        acceptThread = Thread {
            try {
                val ss = ServerSocket(port)
                ss.reuseAddress = true
                serverSocket = ss
                Log.i("AntBmsGw", "Web dashboard listening on :$port")
                while (running.get()) {
                    val sock = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    Thread { handleClient(sock) }.apply { isDaemon = true; start() }
                }
            } catch (e: Exception) {
                Log.e("AntBmsGw", "WebServer failed on :$port: ${e.message}")
            } finally {
                stop()
            }
        }.apply { isDaemon = true; start() }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        acceptThread = null
    }

    private fun handleClient(sock: Socket) {
        try {
            sock.soTimeout = 4000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
            val reqLine = reader.readLine() ?: return
            // Drain headers
            while (true) {
                val h = reader.readLine() ?: break
                if (h.isEmpty()) break
            }
            val parts = reqLine.split(" ")
            val target = if (parts.size >= 2) parts[1] else "/"
            val path = target.substringBefore("?")
            val query = if (target.contains("?")) target.substringAfter("?") else ""
            val out = sock.getOutputStream()

            when (path) {
                "/" -> sendResponse(out, 200, "text/html; charset=utf-8", DASHBOARD_HTML)
                "/api/latest" -> sendResponse(out, 200, "application/json; charset=utf-8", onGetLatest())
                "/api/status" -> sendResponse(out, 200, "application/json; charset=utf-8", onGetStatus())
                "/logs" -> sendResponse(out, 200, "text/plain; charset=utf-8", onGetLogs())
                "/api/ctrl" -> {
                    val cmd = query.split("&")
                        .firstOrNull { it.startsWith("cmd=") }
                        ?.substringAfter("cmd=") ?: ""
                    val ok = if (cmd.isNotBlank()) onCtrl(cmd) else false
                    sendResponse(out, 200, "application/json; charset=utf-8", """{"ok":$ok,"cmd":"$cmd"}""")
                }
                else -> sendResponse(out, 404, "text/plain; charset=utf-8", "Not Found")
            }
        } catch (_: Exception) {
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun sendResponse(out: OutputStream, code: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val statusText = when (code) {
            200 -> "OK"
            404 -> "Not Found"
            else -> "Error"
        }
        val header = buildString {
            append("HTTP/1.1 $code $statusText\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(StandardCharsets.UTF_8)
        out.write(header)
        out.write(bytes)
        out.flush()
    }

    companion object {
        private val DASHBOARD_HTML = """
<!DOCTYPE html><html lang='zh-CN'><head><meta charset='UTF-8'>
<meta name='viewport' content='width=device-width,initial-scale=1'>
<title>ANT-BMS 手机网关后台</title>
<style>
body{font-family:-apple-system,BlinkMacSystemFont,sans-serif;background:#0f172a;color:#e2e8f0;margin:0;padding:14px}
.wrap{max-width:520px;margin:0 auto}
h2{text-align:center;color:#38bdf8;margin:4px 0 12px;font-size:20px}
.card{background:#1e293b;border:1px solid #334155;border-radius:12px;padding:14px;margin-bottom:12px}
.title{color:#38bdf8;font-weight:700;font-size:14px;margin-bottom:8px}
.stat{font-size:13px;line-height:1.85;color:#cbd5e1}
.grid{display:grid;grid-template-columns:repeat(3,1fr);gap:8px}
.cell{background:#0f172a;border:1px solid #334155;border-radius:8px;padding:8px;text-align:center}
.cell .k{font-size:11.5px;color:#94a3b8}
.cell .v{font-size:16px;font-weight:700;color:#f8fafc;margin-top:2px}
.btns{display:grid;grid-template-columns:repeat(3,1fr);gap:8px}
button{padding:9px 6px;border:none;border-radius:8px;font-size:13px;font-weight:700;cursor:pointer;color:#fff;background:#0ea5e9}
button.off{background:#475569}
pre{background:#0f172a;color:#86efac;border:1px solid #334155;border-radius:8px;padding:10px;height:200px;overflow:auto;font-size:11.5px;white-space:pre-wrap;margin:0}
</style></head><body><div class='wrap'>
<h2>ANT-BMS 手机网关后台 <small style='font-size:12px;color:#4ade80'>:8080</small></h2>
<div class='card'><div class='title'>运行状态</div><div class='stat' id='st'>加载中...</div></div>
<div class='card'><div class='title'>实时电池数据</div><div class='grid' id='gd'>
<div class='cell'><div class='k'>SOC</div><div class='v' id='vSoc'>--</div></div>
<div class='cell'><div class='k'>总电压</div><div class='v' id='vV'>--</div></div>
<div class='cell'><div class='k'>电流</div><div class='v' id='vI'>--</div></div>
<div class='cell'><div class='k'>功率</div><div class='v' id='vP'>--</div></div>
<div class='cell'><div class='k'>最高/最低</div><div class='v' id='vMM' style='font-size:13px'>--</div></div>
<div class='cell'><div class='k'>今日充/放</div><div class='v' id='vDay' style='font-size:13px'>--</div></div>
</div></div>
<div class='card'><div class='title'>远程开关控制</div><div class='btns'>
<button onclick="ctrl('chg_on')">开充电MOS</button>
<button onclick="ctrl('dsg_on')">开放电MOS</button>
<button onclick="ctrl('bal_on')">开主动均衡</button>
<button class='off' onclick="ctrl('chg_off')">关充电MOS</button>
<button class='off' onclick="ctrl('dsg_off')">关放电MOS</button>
<button class='off' onclick="ctrl('bal_off')">关主动均衡</button>
</div><div id='cm' style='font-size:12px;color:#fbbf24;margin-top:6px;min-height:16px;text-align:center'></div></div>
<div class='card'><div class='title'>实时日志</div><pre id='lg'>加载中...</pre></div>
</div><script>
const e=id=>document.getElementById(id);
async function refresh(){
  try{
    const s=await (await fetch('/api/status')).json();
    e('st').innerHTML=`<div style='color:${'$'}{s.bleConnected?'#4ade80':'#fbbf24'}'>BLE: <b>${'$'}{s.bleStatus}</b> (${'$'}{s.bmsMac}) | 收帧: <b>${'$'}{s.rxFrames}</b></div>`+
      `<div style='color:${'$'}{s.mqttConnected?'#4ade80':'#fbbf24'}'>MQTT: <b>${'$'}{s.mqttStatus}</b></div>`+
      `<div>上报间隔: <b>${'$'}{s.pubSec} 秒</b></div>`;
  }catch(_){}
  try{
    const d=await (await fetch('/api/latest')).json();
    if(d && d.soc!==undefined){
      e('vSoc').textContent=d.soc+'%';
      e('vV').textContent=Number(d.v).toFixed(2)+'V';
      e('vI').textContent=Number(d.i).toFixed(1)+'A';
      const pw=Number(d.v)*Number(d.i);
      e('vP').textContent=Math.abs(pw)>=1000?(pw/1000).toFixed(2)+'kW':Math.round(pw)+'W';
      e('vMM').textContent=Number(d.cmax).toFixed(3)+' / '+Number(d.cmin).toFixed(3);
      e('vDay').textContent=Number(d.dkc||0).toFixed(1)+' / '+Number(d.dkd||0).toFixed(1)+'度';
    }
  }catch(_){}
  try{
    const t=await (await fetch('/logs')).text();
    const b=e('lg'); b.textContent=t||'(暂无日志)'; b.scrollTop=b.scrollHeight;
  }catch(_){}
}
async function ctrl(c){
  const r=await (await fetch('/api/ctrl?cmd='+c,{method:'POST'})).json();
  e('cm').textContent=r.ok?('已发送: '+c):('发送失败: '+c);
  setTimeout(()=>e('cm').textContent='',2500);
}
refresh(); setInterval(refresh,2000);
</script></body></html>
        """.trimIndent()
    }
}

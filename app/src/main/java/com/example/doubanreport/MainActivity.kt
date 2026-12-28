package com.example.doubanreport

import android.annotation.SuppressLint
import android.os.Bundle
import android.provider.Settings
import android.webkit.*
import android.widget.TextView
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import android.widget.Button


class MainActivity : androidx.appcompat.app.AppCompatActivity() {

    // 模拟器访问电脑本机后端
    private val BACKEND = "https://doubanreport.onrender.com"

    private lateinit var webView: WebView
    private lateinit var tvInfo: TextView
    private lateinit var tvLog: TextView

    private lateinit var btnSubmit: Button


    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).build()

    private var task: JSONObject? = null
    private var retryCount = 0
    private val MAX_RETRY = 3
    private var injected = false

    private val deviceId by lazy {
        Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
    }

    private val UA_POOL = listOf(
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Mobile Safari/537.36",
        "Mozilla/5.0 (Linux; Android 13; SM-S918B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
        "Mozilla/5.0 (Linux; Android 12; Mi 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/119.0.0.0 Mobile Safari/537.36",
        "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Mobile Safari/537.36"
    )
    private fun randomUA() = UA_POOL.random()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        webView = findViewById(R.id.webView)
        tvInfo = findViewById(R.id.tvInfo)
        tvLog = findViewById(R.id.tvLog)
        setupWebView()
        fetchTask()
        btnSubmit = findViewById(R.id.btnSubmit)

        btnSubmit.setOnClickListener {
            log("用户点击了提交按钮")
            injectAndRun()
        }

    }

    private fun log(msg: String) = runOnUiThread {
        tvLog.append("· $msg\n")
        println("[Report] $msg")
    }

    private fun info(msg: String) = runOnUiThread { tvInfo.text = msg }

    private fun fetchTask() {
        val url = "$BACKEND/api/config?device_id=$deviceId"
        http.newCall(Request.Builder().url(url).build()).enqueue(object : Callback {
            override fun onFailure(c: Call, e: IOException) = info("❌ 连接后端失败: ${e.message}")
            override fun onResponse(c: Call, r: Response) {
                val body = r.body?.string() ?: return info("❌ 后端返回空")
                val json = JSONObject(body)
                when (json.getInt("code")) {
                    0 -> {
                        task = json
                        info("任务 ${json.getString("task_id")}｜理由 ${json.getString("reason")}")
                        log("已拉取任务，加载豆瓣页面")
                        runOnUiThread { loadDouban(json.getString("topic_id")) }
                    }
                    2 -> info("⏸ 任务已暂停")
                    else -> info("暂无任务，请先在 /admin 创建")
                }
                r.close()
            }
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.userAgentString = randomUA()
        webView.addJavascriptInterface(Bridge(), "AndroidBridge")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (injected) return
                injected = true
                log("页面加载完成，请登录后点击底部按钮提交")

            }
        }
    }

    private fun loadDouban(topicId: String) {
        // 直接打开豆瓣登录页，登录后会跳回话题页
        webView.loadUrl("https://accounts.douban.com/passport/login?redir=https://m.douban.com/group/topic/$topicId/")
    }

    private fun injectAndRun() {
        val t = task ?: return
        val js = """
(function(){
  try {
    function getCK(){ var m=document.cookie.match(/ck=([^;]+)/); return m?m[1]:''; }
    var ck = getCK();
    AndroidBridge.onCookie(ck, document.cookie);
    if (!ck) { AndroidBridge.onResult('ERROR','未登录'); return; }
    var type = $DICT_JSON[${'"' + t.getString("reason") + '"'}];
    if (!type) { AndroidBridge.onResult('ERROR','理由不在字典'); return; }
    fetch('/j/group/${t.getString("group_id")}/member_report', {
      method:'POST',
      headers:{'Content-Type':'application/json','X-CSRF-Token':ck},
      body: JSON.stringify({type:type, reason:${'"' + t.getString("reason") + '"'},
                            comment_id:null, topic_id:${'"' + t.getString("topic_id") + '"'}})
    }).then(function(r){ return r.text().then(function(txt){ return {code:r.status, txt:txt}; }); })
      .then(function(res){ AndroidBridge.onResult('DONE', res.code+'|'+res.txt); })
      .catch(function(e){ AndroidBridge.onResult('ERROR', e.message); });
  } catch(e){ AndroidBridge.onResult('ERROR', e.message); }
})();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
        log("JS 已注入，等待响应...")
    }

    inner class Bridge {
        @JavascriptInterface
        fun onCookie(ck: String, raw: String) {
            log("ck: " + if (ck.isEmpty()) "无" else ck.take(8) + "***")
            if (ck.isNotEmpty()) saveCookie(ck, raw)
        }

        @JavascriptInterface
        fun onResult(state: String, detail: String) {
            log("JS: $state / ${detail.take(100)}")
            when (state) {
                "DONE" -> {
                    if (detail.startsWith("200|")) { info("✅ 执行完成"); post("OK", detail) }
                    else if (retryCount < MAX_RETRY) doRetry()
                    else { info("❌ 失败"); post("ERROR", "HTTP $detail") }
                }
                "ERROR" -> {
                    if (detail.contains("未登录")) { info("🔑 请在页面中登录豆瓣"); webView.alpha = 1f }
                    else if (retryCount < MAX_RETRY) doRetry()
                    else { info("❌ 失败"); post("ERROR", detail) }
                }
            }
        }
    }

    private fun doRetry() {
        retryCount++
        val wait = 3000L + retryCount * 2000 + (Math.random() * 2000).toLong()
        info("⏳ 第 $retryCount 次重试，${wait / 1000} 秒后")
        log("重试 $retryCount/$MAX_RETRY")
        webView.postDelayed({ injected = false; webView.alpha = 0f; webView.reload() }, wait)
    }

    private fun post(status: String, msg: String) {
        val t = task ?: return
        val obj = JSONObject().apply {
            put("task_id", t.getString("task_id")); put("device_id", deviceId)
            put("status", status); put("reason", t.getString("reason"))
            put("retry", retryCount); put("msg", msg.take(300))
        }
        http.newCall(Request.Builder().url("$BACKEND/api/report/callback")
            .post(obj.toString().toRequestBody("application/json".toMediaType())).build())
            .enqueue(object : Callback {
                override fun onFailure(c: Call, e: IOException) = log("上报失败 ${e.message}")
                override fun onResponse(c: Call, r: Response) { log("已上报 $status"); r.close() }
            })
    }

    private fun saveCookie(ck: String, raw: String) {
        val dbcl2 = Regex("dbcl2=([^;]+)").find(raw)?.groupValues?.get(1) ?: ""
        val obj = JSONObject().apply { put("device_id", deviceId); put("ck", ck); put("dbcl2", dbcl2) }
        http.newCall(Request.Builder().url("$BACKEND/api/cookie/save")
            .post(obj.toString().toRequestBody("application/json".toMediaType())).build())
            .enqueue(object : Callback {
                override fun onFailure(c: Call, e: IOException) {}
                override fun onResponse(c: Call, r: Response) { log("Cookie 已同步"); r.close() }
            })
    }

    private val DICT_JSON = """
{"引战":7,"水军养号":79,"谩骂攻击":1,"泄露隐私":1,"煽动性言论":1,"开盒行为":1,"煽动言论":2,
"其他政治有害信息":2,"低俗内容":3,"其他不实信息":4,"侮辱谩骂":5,"人身攻击":5,"涉未成年人":6,
"鼓动粉丝攀比":6,"网络水军":6,"干扰舆论":6,"造谣爆料":6,"挂人引战":6,"内容来源不明":6,
"邪教相关":7,"恐怖血腥":7,"其他违法违规信息":7,"非法外链":7,"诱导不良行为":8,"儿童色情":8,
"其他涉未成年人有害信息":8,"AI造假":11,"其他AI违规信息":11}
    """.trimIndent()
}

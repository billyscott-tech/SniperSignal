package com.example.snipersignal

import android.app.*
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class ScannerService : Service() {
    private val exec = Executors.newSingleThreadScheduledExecutor()
    private var job: ScheduledFuture<*>? = null
    private val cands = LinkedHashMap<String, Long>()   // chain:token -> first seen
    private var nid = 100
    private val mentions = HashMap<String, MutableList<Long>>()   // address -> mention times
    private val chatterKeys = HashSet<String>()
    private val buzzed = HashSet<String>()
    private val redditSeen = HashSet<String>()
    private var tgOffset = 0L
    private val addrRx = Regex("0x[a-fA-F0-9]{40}|\\b[1-9A-HJ-NP-Za-km-z]{32,44}\\b")
    private val feeds = listOf("https://api.dexscreener.com/token-profiles/latest/v1",
        "https://api.dexscreener.com/token-boosts/latest/v1")

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("scan", "Scanner", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel("sig", "Signals", NotificationManager.IMPORTANCE_HIGH))
        startForeground(1, NotificationCompat.Builder(this, "scan")
            .setSmallIcon(android.R.drawable.ic_menu_search).setContentTitle("Sniper Signal running").build())
        job?.cancel(false)
        job = exec.scheduleWithFixedDelay({ runCatching { scan() } }, 0, 30, TimeUnit.SECONDS)
        return START_STICKY
    }

    override fun onDestroy() { job?.cancel(true); exec.shutdownNow() }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", "SniperSignal/1.0"); c.connectTimeout = 10000; c.readTimeout = 10000
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    private fun liq(p: JSONObject) = p.optJSONObject("liquidity")?.optDouble("usd", 0.0) ?: 0.0

    private fun scan() {
        val p = getSharedPreferences("cfg", MODE_PRIVATE)
        val minLiq = p.getFloat("liq", 10000f); val minVol = p.getFloat("vol", 1000f)
        val maxAgeMs = p.getFloat("age", 60f) * 60_000
        val now = System.currentTimeMillis()

        // 1) discover candidates from new profiles + boosted tokens
        for (f in feeds) runCatching {
            val a = JSONArray(get(f))
            for (i in 0 until minOf(a.length(), 20)) {
                val t = a.getJSONObject(i)
                val k = t.getString("chainId") + ":" + t.getString("tokenAddress")
                if (!cands.containsKey(k)) cands[k] = now
            }
        }
        while (cands.size > 40) cands.remove(cands.keys.first())
        chatter(p, now)

        // 2) re-check candidates for momentum until they age out
        for ((k, seenAt) in cands.entries.toList()) {
            if (now - seenAt > maxAgeMs) { cands.remove(k); continue }
            val (chain, addr) = k.split(":")
            val pairs = JSONArray(get("https://api.dexscreener.com/tokens/v1/$chain/$addr"))
            var b: JSONObject? = null
            for (j in 0 until pairs.length()) { val x = pairs.getJSONObject(j); if (b == null || liq(x) > liq(b)) b = x }
            val pr = b ?: continue
            val age = now - pr.optLong("pairCreatedAt", 0)
            val vol = pr.optJSONObject("volume")
            val v5 = vol?.optDouble("m5", 0.0) ?: 0.0
            val v1h = vol?.optDouble("h1", 0.0) ?: 0.0
            val tx = pr.optJSONObject("txns")?.optJSONObject("m5")
            val buys = tx?.optInt("buys", 0) ?: 0; val sells = tx?.optInt("sells", 0) ?: 0
            val chg = pr.optJSONObject("priceChange")?.optDouble("m5", 0.0) ?: 0.0
            val surge = v1h > 0 && v5 >= 3 * (v1h / 12)          // 5m volume >= 3x hourly average
            val pressure = buys >= 10 && buys >= 1.5 * sells     // buyers dominating
            if ((age <= maxAgeMs || k in chatterKeys) && liq(pr) >= minLiq && v5 >= minVol && surge && pressure && chg > 0) {
                cands.remove(k)
                alert("MOMENTUM: ${pr.getJSONObject("baseToken").getString("symbol")}",
                    "$chain | liq $${liq(pr).toLong()} | 5m vol $${v5.toLong()} | buys $buys/sells $sells | +${"%.1f".format(chg)}% | ${age / 60000}m old | chatter ${count(addr, now)}",
                    pr.getString("url"))
            }
        }

    }

    private fun note(text: String, now: Long) {
        for (m in addrRx.findAll(text)) mentions.getOrPut(m.value) { mutableListOf() }.add(now)
    }

    private fun count(addr: String, now: Long) = mentions[addr]?.count { now - it < 1_800_000 } ?: 0

    // Chatter: Telegram groups your bot is in + new Reddit posts. Extracts contract addresses and counts mentions.
    private fun chatter(p: android.content.SharedPreferences, now: Long) {
        val tg = p.getString("tg", "") ?: ""
        if (tg.isNotBlank()) try {
            val r = JSONObject(get("https://api.telegram.org/bot$tg/getUpdates?offset=$tgOffset")).optJSONArray("result")
            if (r != null) for (i in 0 until r.length()) {
                val u = r.getJSONObject(i); tgOffset = u.getLong("update_id") + 1
                val m = u.optJSONObject("message") ?: u.optJSONObject("channel_post") ?: continue
                note(m.optString("text") + " " + m.optString("caption"), now)
            }
        } catch (_: Exception) {}
        try {
            val ch = JSONObject(get("https://www.reddit.com/r/CryptoMoonShots/new.json?limit=50"))
                .getJSONObject("data").getJSONArray("children")
            for (i in 0 until ch.length()) {
                val d = ch.getJSONObject(i).getJSONObject("data")
                if (now / 1000 - d.optLong("created_utc") < 1800 && redditSeen.add(d.getString("id")))
                    note(d.optString("title") + " " + d.optString("selftext"), now)
            }
        } catch (_: Exception) {}
        val buzzMin = p.getFloat("buzz", 3f).toInt()
        for ((addr, ts) in mentions.entries.toList()) {
            ts.removeAll { now - it > 1_800_000 }
            if (ts.isEmpty()) { mentions.remove(addr); continue }
            if (ts.size < buzzMin || addr in buzzed) continue
            try {
                val prs = JSONObject(get("https://api.dexscreener.com/latest/dex/search?q=$addr")).optJSONArray("pairs")
                var b: JSONObject? = null
                if (prs != null) for (j in 0 until prs.length()) { val x = prs.getJSONObject(j); if (b == null || liq(x) > liq(b)) b = x }
                if (b != null && liq(b) >= p.getFloat("liq", 10000f)) {
                    buzzed.add(addr)
                    chatterKeys.add(b.getString("chainId") + ":" + b.getJSONObject("baseToken").getString("address"))
                    cands[b.getString("chainId") + ":" + b.getJSONObject("baseToken").getString("address")] = now
                    alert("BUZZ: ${b.getJSONObject("baseToken").getString("symbol")}",
                        "${ts.size} mentions in 30m | ${b.getString("chainId")} | liq $${liq(b).toLong()}. Watching for volume surge.",
                        b.getString("url"))
                }
            } catch (_: Exception) {}
        }
    }

    private fun alert(title: String, text: String, url: String) {
        val pi = PendingIntent.getActivity(this, nid, Intent(Intent.ACTION_VIEW, Uri.parse(url)), PendingIntent.FLAG_IMMUTABLE)
        getSystemService(NotificationManager::class.java).notify(nid++, NotificationCompat.Builder(this, "sig")
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setContentIntent(pi).setAutoCancel(true).build())
    }
}

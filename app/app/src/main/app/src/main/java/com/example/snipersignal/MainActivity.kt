package com.example.snipersignal

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.widget.*
import androidx.core.content.ContextCompat

class MainActivity : Activity() {
    private fun field(hint: String, value: Float): EditText = EditText(this).apply {
        this.hint = hint; setText(value.toString())
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        val p = getSharedPreferences("cfg", MODE_PRIVATE)
        val liq = field("Min liquidity (USD)", p.getFloat("liq", 10000f))
        val vol = field("Min 5m volume (USD)", p.getFloat("vol", 1000f))
        val age = field("Max token age (minutes)", p.getFloat("age", 60f))
        val buzz = field("Buzz alert: min mentions in 30m", p.getFloat("buzz", 3f))
        val tg = EditText(this).apply { hint = "Telegram bot token (optional)"; setText(p.getString("tg", "")) }
        val status = TextView(this).apply { text = "Stopped"; textSize = 16f }
        val start = Button(this).apply { text = "Start scanning" }
        val stop = Button(this).apply { text = "Stop" }
        start.setOnClickListener {
            p.edit().putFloat("liq", liq.text.toString().toFloatOrNull() ?: 10000f)
                .putFloat("vol", vol.text.toString().toFloatOrNull() ?: 1000f)
                .putFloat("age", age.text.toString().toFloatOrNull() ?: 60f)
                .putFloat("buzz", buzz.text.toString().toFloatOrNull() ?: 3f)
                .putString("tg", tg.text.toString().trim()).apply()
            ContextCompat.startForegroundService(this, Intent(this, ScannerService::class.java))
            status.text = "Scanning every 30s..."
        }
        stop.setOnClickListener { stopService(Intent(this, ScannerService::class.java)); status.text = "Stopped" }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(48, 48, 48, 48)
            listOf(liq, vol, age, buzz, tg, start, stop, status).forEach { addView(it) }
        })
    }
}

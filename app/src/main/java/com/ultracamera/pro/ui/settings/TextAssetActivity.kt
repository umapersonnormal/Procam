package com.ultracamera.pro.ui.settings

import android.graphics.Typeface
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/** Shows a bundled text asset (licenses and attributions). */
class TextAssetActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_ASSET = "asset"
        const val EXTRA_TITLE = "title"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = intent.getStringExtra(EXTRA_TITLE) ?: ""
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        val asset = intent.getStringExtra(EXTRA_ASSET) ?: "THIRD_PARTY_LICENSES.txt"
        val text = try { assets.open(asset).bufferedReader().use { it.readText() } } catch (e: Exception) { "Arquivo não encontrado: $asset" }
        val p = (16 * resources.displayMetrics.density).toInt()
        val tv = TextView(this).apply {
            this.text = text
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(p, p, p, p)
        }
        setContentView(ScrollView(this).apply { addView(tv) })
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }
}

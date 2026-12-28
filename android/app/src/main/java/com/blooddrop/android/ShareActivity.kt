package com.blooddrop.android

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.IntentCompat
import java.io.IOException

/** Cible du menu Partager : met en file, puis disparaît. */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return finish() // écran recréé : l'envoi est déjà en file
        val files: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> emptyList()
        }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
        if (files.isEmpty()) {
            if (text.isNotBlank()) Work.queueText(this, text)
            return leave(if (text.isBlank()) "Rien à envoyer" else "Envoi au PC…")
        }
        setContentView(R.layout.share)
        app.io.execute {
            val failed = files.count { try { Work.queueFile(this, it); false } catch (_: IOException) { true } }
            runOnUiThread { leave(if (failed == 0) "Envoi au PC…" else "$failed fichier(s) illisible(s)") }
        }
    }

    private fun leave(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        finish()
    }
}

package com.blooddrop.android

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import java.io.IOException

class MainActivity : ComponentActivity() {
    private val ui = Handler(Looper.getMainLooper())
    private val rows = Rows()
    private var checking = false
    private lateinit var status: TextView
    private lateinit var signIn: View

    private val consent = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        if (it.resultCode == Activity.RESULT_OK) check() else status.text = "Connexion annulée"
    }
    private val pick = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        app.io.execute {
            for (u in uris) try { Work.queueFile(this, u) } catch (e: IOException) { runOnUiThread { say(e.message ?: "Fichier illisible") } }
        }
    }
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val onChange = { ui.post(reload); Unit }
    private val reload = Runnable {
        app.io.execute {
            val all = app.store.recent()
            ui.post { rows.submitList(all); findViewById<View>(R.id.empty).isVisible = all.isEmpty() }
        }
    }
    private val poll = Runnable { check() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, all ->
            val i = all.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(i.left, i.top, i.right, i.bottom)
            WindowInsetsCompat.CONSUMED
        }
        status = findViewById(R.id.status)
        signIn = findViewById(R.id.sign_in)
        findViewById<RecyclerView>(R.id.list).apply { layoutManager = LinearLayoutManager(this@MainActivity); adapter = rows }
        val input = findViewById<EditText>(R.id.input)
        findViewById<View>(R.id.send).setOnClickListener {
            val text = input.text.toString()
            if (text.isNotBlank()) app.io.execute { Work.queueText(this, text) }
            input.text.clear()
        }
        findViewById<View>(R.id.attach).setOnClickListener { pick.launch(arrayOf("*/*")) }
        findViewById<View>(R.id.refresh).setOnClickListener { check() }
        signIn.setOnClickListener { askConsent() }
        if (savedInstanceState == null && Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onStart() {
        super.onStart()
        app.onScreen = true
        app.store.listeners += onChange
        reload.run()
        check()
    }

    override fun onStop() {
        app.onScreen = false
        app.store.listeners -= onChange
        ui.removeCallbacks(poll)
        super.onStop()
    }

    /** Relève, puis recommence toutes les 10 s tant que l'écran est visible. */
    private fun check() {
        ui.removeCallbacks(poll)
        if (checking) return
        checking = true
        if (rows.itemCount == 0) status.text = "Recherche…"
        app.io.execute {
            val error = try { Inbox.check(app); null } catch (e: IOException) { e }
            ui.post {
                checking = false
                val signedOut = error is DriveError && error.why == DriveError.Why.SIGN_IN
                signIn.isVisible = signedOut
                status.text = when (error) { null -> "À jour"; is DriveError -> error.message; else -> "Hors ligne" }
                if (app.onScreen && !signedOut) ui.postDelayed(poll, 10_000)
            }
        }
    }

    private fun askConsent() {
        app.authorize().addOnSuccessListener(this) { r ->
            val page = r.pendingIntent
            if (r.hasResolution() && page != null) consent.launch(IntentSenderRequest.Builder(page.intentSender).build()) else check()
        }.addOnFailureListener(this) { status.text = "Connexion à Google impossible : " + it.message }
    }

    private fun say(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Blood Drop", text))
        if (Build.VERSION.SDK_INT < 33) say("Copié") // Android 13 affiche déjà sa propre confirmation
    }

    private fun view(uri: Uri, mime: String?) {
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(intent) } catch (_: ActivityNotFoundException) { say("Aucune application ne peut l'ouvrir") }
    }

    private fun tap(d: Drop) = when {
        d.sent && d.state == State.FAILED -> Work.send(this, d.id)
        d.kind == Kind.TEXT -> copy(d.content)
        d.kind == Kind.URL -> if (Protocol.isWebUrl(d.content)) view(Uri.parse(d.content), null) else copy(d.content)
        d.sent || d.state == State.LOADING -> Unit
        d.state == State.REMOTE -> Work.download(this, d.id)
        else -> view(Uri.parse(d.path), mimeOf(d.name))
    }

    private fun detail(d: Drop): String {
        val what = when {
            d.error.isNotEmpty() -> d.error + " Touchez pour réessayer."
            d.sent -> if (d.state == State.DONE) "Envoyé au PC" else "En attente d'envoi"
            d.state == State.REMOTE -> "Toucher pour télécharger"
            d.state == State.LOADING -> "Téléchargement…"
            d.kind == Kind.FILE -> "Dans Téléchargements/Blood Drop"
            else -> "Reçu du PC"
        }
        val size = if (d.kind == Kind.FILE) Formatter.formatShortFileSize(this, d.size) + " · " else ""
        val now = System.currentTimeMillis()
        val age = if (now - d.at < DateUtils.MINUTE_IN_MILLIS) "à l'instant" else DateUtils.getRelativeTimeSpanString(d.at, now, DateUtils.MINUTE_IN_MILLIS)
        return "$size$what · $age"
    }

    private inner class Rows : ListAdapter<Drop, Row>(object : DiffUtil.ItemCallback<Drop>() {
        override fun areItemsTheSame(a: Drop, b: Drop) = a.id == b.id
        override fun areContentsTheSame(a: Drop, b: Drop) = a == b
    }) {
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = Row(layoutInflater.inflate(R.layout.row, parent, false))

        override fun onBindViewHolder(row: Row, i: Int) {
            val d = getItem(i)
            row.icon.setImageResource(when (d.kind) { Kind.TEXT -> R.drawable.ic_text; Kind.URL -> R.drawable.ic_link; Kind.FILE -> R.drawable.ic_file })
            row.title.text = d.name.ifEmpty { d.content.take(500) }
            row.detail.text = detail(d)
            row.itemView.alpha = if (d.sent) 0.8f else 1f
            row.itemView.setOnClickListener { tap(d) }
            row.copy.isVisible = d.kind != Kind.FILE
            row.copy.setOnClickListener { copy(d.content) }
        }
    }

    private class Row(v: View) : RecyclerView.ViewHolder(v) {
        val icon: ImageView = v.findViewById(R.id.icon)
        val title: TextView = v.findViewById(R.id.title)
        val detail: TextView = v.findViewById(R.id.detail)
        val copy: ImageButton = v.findViewById(R.id.copy)
    }
}

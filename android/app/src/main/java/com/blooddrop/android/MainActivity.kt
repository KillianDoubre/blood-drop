package com.blooddrop.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy\u00a0'à'\u00a0HH:mm") // insécable : la date ne se coupe pas

class MainActivity : ComponentActivity() {
    private val ui = Handler(Looper.getMainLooper())
    private val rows = Rows()
    private var checking = false
    private lateinit var status: TextView
    private lateinit var signIn: View
    private lateinit var pull: SwipeRefreshLayout
    private var opened: SwipeRow? = null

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
            ui.post {
                // Sans cela, un nouvel élément arrive au-dessus de l'écran et passe inaperçu.
                val list = findViewById<RecyclerView>(R.id.list)
                val top = !list.canScrollVertically(-1)
                rows.submitList(all) { if (top) list.scrollToPosition(0) }
                findViewById<View>(R.id.empty).isVisible = all.isEmpty()
                findViewById<View>(R.id.clear).isVisible = all.isNotEmpty()
            }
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
        pull = findViewById(R.id.pull)
        pull.setColorSchemeColors(getColor(R.color.accent))
        pull.setProgressBackgroundColorSchemeColor(getColor(R.color.surface))
        pull.setOnRefreshListener { check() }
        findViewById<View>(R.id.refresh).setOnClickListener { pull.isRefreshing = true; check() }
        findViewById<View>(R.id.clear).setOnClickListener { askClear() }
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
                pull.isRefreshing = false
                val signedOut = error is DriveError && error.why == DriveError.Why.SIGN_IN
                signIn.isVisible = signedOut
                status.text = when (error) { null -> "À jour"; is DriveError -> error.message; else -> "Hors ligne" }
                if (app.onScreen && !signedOut) ui.postDelayed(poll, 10_000)
            }
        }
    }

    private fun askClear() = app.io.execute {
        val all = app.store.settled()
        val waiting = all.count { it.state == State.REMOTE }
        val text = "L'historique de ce téléphone sera vidé. Les fichiers téléchargés restent dans Téléchargements/Blood Drop, et le PC garde son propre historique." + when (waiting) {
            0 -> ""
            1 -> "\n\nUn fichier n'est pas encore téléchargé : vous ne pourrez plus le récupérer ici."
            else -> "\n\n$waiting fichiers ne sont pas encore téléchargés : vous ne pourrez plus les récupérer ici."
        }
        ui.post {
            if (isFinishing || isDestroyed) return@post
            AlertDialog.Builder(this).setTitle("Tout effacer ?").setMessage(text).setNegativeButton("Annuler", null)
                .setPositiveButton("Effacer") { _, _ -> delete(all) }.show()
        }
    }

    private fun delete(drops: List<Drop>) {
        opened = null
        app.io.execute { Work.delete(this, drops) }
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
        return "$size$what · ${DATE.format(Instant.ofEpochMilli(d.at).atZone(ZoneId.systemDefault()))}"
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
            row.swipe.close(animate = false)
            row.swipe.onOpen = { if (opened !== it) opened?.close(); opened = it }
            row.trash.setOnClickListener { delete(listOf(d)) }
            row.card.setOnClickListener { tap(d) }
            // Le glissement n'existe pas avec TalkBack : même action dans son menu.
            ViewCompat.setAccessibilityDelegate(row.card, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat(R.id.trash, "Supprimer"))
                }
                override fun performAccessibilityAction(host: View, action: Int, args: Bundle?) =
                    if (action == R.id.trash) { delete(listOf(d)); true } else super.performAccessibilityAction(host, action, args)
            })
            row.copy.isVisible = d.kind != Kind.FILE
            row.copy.setOnClickListener { copy(d.content) }
        }
    }

    private class Row(v: View) : RecyclerView.ViewHolder(v) {
        val swipe = v as SwipeRow
        val card: View = v.findViewById(R.id.card)
        val trash: View = v.findViewById(R.id.trash)
        val icon: ImageView = v.findViewById(R.id.icon)
        val title: TextView = v.findViewById(R.id.title)
        val detail: TextView = v.findViewById(R.id.detail)
        val copy: ImageButton = v.findViewById(R.id.copy)
    }
}

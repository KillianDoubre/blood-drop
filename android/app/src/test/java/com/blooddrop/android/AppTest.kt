package com.blooddrop.android

import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.work.Data
import androidx.work.ListenableWorker.Result
import androidx.work.Worker
import androidx.work.testing.TestListenableWorkerBuilder
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URL
import java.time.Duration
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

/** Vraie application, faux Android, faux Drive : gradlew testDebugUnitTest -PfakeDrive=http://127.0.0.1:8123 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "fr-w411dp-h820dp-xhdpi")
class AppTest {
    private val base = BuildConfig.TEST_ENDPOINT
    private var node: Process? = null
    private val app get() = RuntimeEnvironment.getApplication() as App

    @Before fun start() {
        assumeTrue("lancer avec -PfakeDrive", base.startsWith("http://127.0.0.1:"))
        node = ProcessBuilder("node", File("../../windows/e2e/fake_drive.mjs").canonicalPath, base.substringAfterLast(':')).redirectErrorStream(true).start()
        assertEquals(base, node!!.inputStream.bufferedReader().readLine())
    }

    @After fun stop() { node?.destroy(); node?.waitFor() }

    private fun drive(command: String = "list") = JSONArray(URL("$base/test/$command").readText())
    private inline fun <reified W : Worker> run(id: String): Result {
        var r: Result? = null
        val t = Thread { r = TestListenableWorkerBuilder<W>(app).setInputData(Data.Builder().putString("id", id).build()).build().doWork() }
        t.start(); t.join()
        return r!!
    }
    private fun until(what: String, f: () -> Boolean) {
        repeat(200) { shadowOf(Looper.getMainLooper()).idle(); if (f()) return; Thread.sleep(50) }
        throw AssertionError(what)
    }
    private fun titles() = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.map { it.extras.getString("android.title") }

    @Test fun partageDeTexte() {
        val share = Intent(app, ShareActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "https://example.com/é")
        assertTrue(Robolectric.buildActivity(ShareActivity::class.java, share).create().get().isFinishing)
        val d = app.store.recent().single()
        assertEquals(State.WAITING to Kind.URL, d.state to d.kind)
        assertEquals(Result.success(), run<SendWorker>(d.id))
        assertEquals(State.DONE, app.store.get(d.id)!!.state)
        assertTrue("Envoyé au PC" in titles())
    }

    @Test fun partageDePlusieursFichiers() {
        val uris = arrayListOf(Uri.parse("content://photos/1"), Uri.parse("content://photos/2"), Uri.parse("file:///data/data/com.blooddrop.android/databases/history.db"),
            Uri.parse("content://com.blooddrop.android.androidx-startup/x"))
        uris.forEachIndexed { i, u -> shadowOf(app.contentResolver).registerInputStream(u, ByteArrayInputStream(ByteArray(1000 + i))) }
        val share = Intent(app, ShareActivity::class.java).setAction(Intent.ACTION_SEND_MULTIPLE).setType("image/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        val a = Robolectric.buildActivity(ShareActivity::class.java, share).setup().get()
        until("copie") { a.isFinishing }
        val all = app.store.recent()
        assertEquals("ni file://, ni nos propres fichiers", setOf(1000L, 1001L), all.map { it.size }.toSet())
        for (d in all) assertEquals(Result.success(), run<SendWorker>(d.id))
        assertEquals(0, File(app.filesDir, "outgoing").list()!!.size)
    }

    @Test fun echecPuisNouvelEssai() {
        drive("fail?match=upload&status=403&reason=storageQuotaExceeded")
        Work.queueText(app, "a")
        val d = app.store.recent().single()
        assertEquals(Result.failure(), run<SendWorker>(d.id))
        assertEquals("Votre espace Google Drive est plein.", app.store.get(d.id)!!.error)
    }

    /** Le vrai blooddrop.exe envoie, le téléphone reçoit, et inversement. */
    @Test fun avecLeVraiProgrammeWindows() {
        val exe = File("../../windows/dist/blooddrop.exe").canonicalFile
        assumeTrue("windows/build.ps1 n'a pas été lancé", exe.exists())
        val home = File.createTempFile("bdrop", "").apply { delete(); mkdirs() }
        fun pc(vararg args: String, onLine: (String) -> Unit = {}): String {
            val p = ProcessBuilder(exe.path, *args).redirectErrorStream(true).apply { environment().putAll(mapOf("BLOODDROP_HOME" to home.path, "BLOODDROP_TEST_ENDPOINT" to base)) }.start()
            return p.inputStream.bufferedReader().lineSequence().onEach(onLine).joinToString("\n").also { p.waitFor() }
        }
        try {
            File(home, "client.json").writeText("""{"installed":{"client_id":"id","client_secret":"s"}}""")
            File(home, "config.json").writeText("""{"inbox":"${File(home, "recu").path.replace("\\", "\\\\")}"}""")
            val auth = pc("auth", File(home, "client.json").path) { if (it.startsWith(base)) URL(it).readText() }
            assertTrue(auth, "Connexion réussie" in auth)
            val pdf = File(home, "Été 1.pdf").apply { writeBytes(ByteArray(9_000_000) { (it * 7).toByte() }) }
            pc("send", "Bonjour 🩸 du PC")
            pc("send", "https://example.com/pc")
            pc("send", pdf.path)

            val error = arrayOfNulls<Throwable>(1)
            Thread { try { Inbox.check(app); Inbox.check(app) } catch (e: Throwable) { error[0] = e } }.apply { start(); join() }
            error[0]?.let { throw it }
            val got = app.store.recent().associateBy { it.kind }
            assertEquals(3, got.size)
            assertEquals("Bonjour 🩸 du PC", got[Kind.TEXT]!!.content)
            val file = got[Kind.FILE]!!
            assertEquals("Été 1.pdf" to State.REMOTE, file.name to file.state)
            assertEquals(Result.success(), run<DownloadWorker>(file.id))
            assertEquals(State.DONE, app.store.get(file.id)!!.state)

            Work.queueText(app, "Bonjour du téléphone 📱")
            shadowOf(app.contentResolver).registerInputStream(Uri.parse("content://p/1"), ByteArrayInputStream(ByteArray(6_000_000) { it.toByte() }))
            Work.queueFile(app, Uri.parse("content://p/1"))
            for (d in app.store.recent().filter { it.sent }) assertEquals(Result.success(), run<SendWorker>(d.id))
            assertTrue("Reçu : 2" in pc("receive"))
            assertTrue("Bonjour du téléphone 📱" in pc("history"))
            assertEquals(6_000_000L, File(home, "recu").listFiles()!!.single().length())
            screen()
        } finally { home.deleteRecursively() }
    }

    /** Affiche l'écran, l'enregistre en image, puis touche les éléments. */
    private fun screen() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val list = a.findViewById<RecyclerView>(R.id.list)
        until("relève") { a.findViewById<TextView>(R.id.status).text == "À jour" && list.childCount == 5 }
        val root = a.window.decorView
        val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(image))
        File("build/screen.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }

        fun row(text: String) = (0 until list.childCount).map { list.getChildAt(it) }.first { it.findViewById<TextView>(R.id.title).text == text }
        fun card(text: String) = row(text).findViewById<View>(R.id.card)
        card("Bonjour 🩸 du PC").performClick()
        assertEquals("Bonjour 🩸 du PC", a.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text)
        card("https://example.com/pc").performClick()
        assertEquals("https://example.com/pc", shadowOf(a).nextStartedActivity.dataString)
        a.findViewById<EditText>(R.id.input).setText("depuis l'écran")
        a.findViewById<View>(R.id.send).performClick()
        until("envoi depuis l'écran") { app.store.recent().any { it.content == "depuis l'écran" } }

        // Un court glissement se referme, un long découvre la poubelle.
        fun swipe(v: View, distance: Float) {
            val t = SystemClock.uptimeMillis()
            for ((i, x) in listOf(0f, .3f, .6f, 1f, 1f).withIndex()) {
                val action = when (i) { 0 -> MotionEvent.ACTION_DOWN; 4 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
                v.dispatchTouchEvent(MotionEvent.obtain(t, t + i * 16, action, 200f + distance * x, 40f, 0))
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        }
        until("liste à jour") { list.childCount == 6 }
        val target = row("Bonjour 🩸 du PC")
        swipe(target, 40f)
        assertEquals(0f, target.findViewById<View>(R.id.card).translationX)
        swipe(target, 300f)
        assertTrue(target.findViewById<View>(R.id.card).translationX > 0)
        val swiped = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(swiped))
        File("build/swipe.png").outputStream().use { swiped.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val gone = app.store.recent().first { it.content == "Bonjour 🩸 du PC" }.id
        target.findViewById<View>(R.id.trash).performClick()
        until("suppression") { app.store.get(gone) == null }
        assertTrue("l'id reste connu, le drop ne revient pas", app.store.has(gone))

        // Tirer vers le bas montre le cercle, le temps de la recherche.
        val pull = a.findViewById<SwipeRefreshLayout>(R.id.pull)
        until("recherche précédente finie") { !pull.isRefreshing }
        val t = SystemClock.uptimeMillis()
        for (i in 0..20) {
            val action = when (i) { 0 -> MotionEvent.ACTION_DOWN; 20 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
            pull.dispatchTouchEvent(MotionEvent.obtain(t, t + i * 16, action, 300f, 60f + i * 40, 0))
        }
        assertTrue(pull.isRefreshing)
        // Robolectric ne termine pas l'animation du cercle, qui lance la recherche.
        val end = View::class.java.getDeclaredMethod("onAnimationEnd").apply { isAccessible = true }
        for (i in 0 until pull.childCount) if (pull.getChildAt(i) is ImageView) end.invoke(pull.getChildAt(i))
        until("recherche finie") { !pull.isRefreshing }

        // Tout effacer demande confirmation et garde l'envoi en attente.
        a.findViewById<View>(R.id.clear).performClick()
        until("question") { ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true }
        assertTrue(app.store.recent().size > 1)
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        until("tout effacé") { app.store.recent().map { it.content } == listOf("depuis l'écran") }
        Work.delete(app, app.store.recent())
        assertEquals(0, app.store.recent().size)
    }
}

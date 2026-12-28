package com.blooddrop.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.File
import java.io.IOException
import java.time.DateTimeException
import java.time.Instant
import java.util.concurrent.TimeUnit

/** File d'envoi, téléchargements et relève périodique. Tout survit à la fermeture de l'application. */
object Work {
    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun schedule(c: Context) {
        val request = PeriodicWorkRequest.Builder(CheckWorker::class.java, 15, TimeUnit.MINUTES).setConstraints(online).build()
        WorkManager.getInstance(c).enqueueUniquePeriodicWork("check", ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /** Point d'entrée pour un futur signal instantané (ntfy.sh) : relève tout de suite. */
    fun checkNow(c: Context) = enqueue(c, CheckWorker::class.java, "check-now", "")

    fun send(c: Context, id: String) = enqueue(c, SendWorker::class.java, "send-$id", id)
    fun download(c: Context, id: String) = enqueue(c, DownloadWorker::class.java, "get-$id", id)

    /** Retire de l'historique du téléphone. Un envoi en attente est annulé ; un fichier déjà téléchargé reste. */
    fun delete(c: Context, drops: List<Drop>) {
        val manager = WorkManager.getInstance(c)
        for (d in drops) {
            if (d.state == State.WAITING) manager.cancelUniqueWork("send-${d.id}")
            if (d.state == State.LOADING) manager.cancelUniqueWork("get-${d.id}")
        }
        c.app.store.delete(drops.map { it.id })
        for (d in drops) if (d.sent && d.kind == Kind.FILE && d.path.isNotEmpty()) File(d.path).delete()
    }

    private fun enqueue(c: Context, worker: Class<out ListenableWorker>, name: String, id: String) {
        val request = OneTimeWorkRequest.Builder(worker).setConstraints(online).setInputData(Data.Builder().putString("id", id).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST).build()
        WorkManager.getInstance(c).enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, request)
    }

    fun queueText(c: Context, text: String) {
        val id = Protocol.newId()
        if (text.toByteArray().size > Protocol.NOTE_MAX) {
            val name = "texte-" + Protocol.stamp(Instant.now()).take(10) + ".txt"
            val copy = outgoing(c, id).apply { writeText(text) }
            c.app.store.add(Drop(id, true, Kind.FILE, State.WAITING, name = name, mime = "text/plain", size = copy.length(), path = copy.path))
        } else {
            val kind = Protocol.classify(text)
            c.app.store.add(Drop(id, true, kind, State.WAITING, content = if (kind == Kind.URL) text.trim() else text))
        }
        send(c, id)
    }

    /** Copie le fichier partagé : l'accès à son adresse disparaît avec l'écran de partage. */
    @Throws(IOException::class)
    fun queueFile(c: Context, uri: Uri) {
        // Une autre application ne doit pas nous faire envoyer nos propres fichiers privés.
        if (uri.scheme != "content" || uri.authority.orEmpty().substringAfterLast('@').startsWith(c.packageName)) throw IOException("Ce fichier ne peut pas être partagé.")
        val mime = c.contentResolver.getType(uri)?.takeIf { '/' in it && '*' !in it } ?: "application/octet-stream"
        var name = try {
            c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (_: RuntimeException) { null } ?: "fichier"
        if ('.' !in name) MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.let { name += ".$it" }
        val id = Protocol.newId()
        val copy = outgoing(c, id)
        try {
            val input = c.contentResolver.openInputStream(uri) ?: throw IOException("Fichier illisible.")
            input.use { from -> copy.outputStream().use { from.copyTo(it, 256 * 1024) } }
        } catch (e: Exception) {
            copy.delete()
            throw if (e is IOException) e else IOException("Fichier illisible.", e) // SecurityException, etc.
        }
        c.app.store.add(Drop(id, true, Kind.FILE, State.WAITING, name = name, mime = mime, size = copy.length(), path = copy.path))
        send(c, id)
    }

    private fun outgoing(c: Context, id: String) = File(c.filesDir, "outgoing").apply { mkdirs() }.resolve(id)
}

/** Échec définitif, ou nouvel essai laissé à WorkManager (15 s, 30 s, 1 min…). */
private fun mayRetry(e: Exception) = e is IOException && (e !is DriveError || e.why == DriveError.Why.BUSY)

class SendWorker(c: Context, p: WorkerParameters) : Worker(c, p) {
    override fun getForegroundInfo() = Notices.progress(applicationContext, id.hashCode(), "Envoi au PC…")

    override fun doWork(): Result {
        val app = applicationContext.app
        val d = app.store.get(inputData.getString("id")!!) ?: return Result.success()
        if (d.state == State.DONE) return Result.success()
        app.store.update(d.id, State.WAITING)
        try {
            if (d.kind == Kind.FILE) {
                if (d.size > LONG) stayAlive(this, getForegroundInfo())
                val address = { a: String -> app.store.setUpload(d.id, a) }
                app.drive.sendFile(d.id, d.name, d.mime, File(d.path), d.upload, address)
                File(d.path).delete()
            } else {
                app.drive.sendNote(Note(d.id, d.kind, d.content, Protocol.ME, Protocol.stamp(Instant.ofEpochMilli(d.at))))
            }
        } catch (e: Exception) {
            if (app.store.get(d.id) == null) return Result.success() // supprimé entre-temps
            if (isStopped || mayRetry(e)) return Result.retry()
            val why = (e as? DriveError)?.message ?: "Fichier illisible."
            app.store.update(d.id, State.FAILED, why)
            Notices.show(app, d.id, Notices.RECEIVED, "Envoi au PC impossible", why)
            return Result.failure()
        }
        if (app.store.get(d.id) == null) return Result.success()
        app.store.update(d.id, State.DONE)
        Notices.show(app, d.id, Notices.SENT, "Envoyé au PC", d.name.ifEmpty { d.content })
        return Result.success()
    }
}

class DownloadWorker(c: Context, p: WorkerParameters) : Worker(c, p) {
    override fun getForegroundInfo() = Notices.progress(applicationContext, id.hashCode(), "Téléchargement…")

    override fun doWork(): Result {
        val app = applicationContext.app
        val d = app.store.get(inputData.getString("id")!!) ?: return Result.success()
        app.store.update(d.id, State.LOADING)
        if (d.size > LONG) stayAlive(this, getForegroundInfo())
        val files = app.contentResolver
        var uri: Uri? = null
        try {
            val name = Protocol.safeName(d.name)
            val row = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(name))
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Blood Drop")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            uri = files.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, row) ?: throw IOException("Stockage indisponible.")
            (files.openOutputStream(uri) ?: throw IOException("Stockage indisponible.")).use { app.drive.download(d.fileId, d.size, d.sha, it) }
            files.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            uri?.let { files.delete(it, null, null) }
            if (isStopped || (mayRetry(e) && runAttemptCount < 5)) return Result.retry()
            app.store.update(d.id, State.REMOTE, (e as? DriveError)?.message ?: "Téléchargement impossible.")
            return Result.failure()
        }
        app.store.update(d.id, State.DONE, path = uri.toString())
        if (!app.onScreen) Notices.show(app, d.id, Notices.RECEIVED, "Fichier téléchargé", d.name)
        return Result.success()
    }
}

fun mimeOf(name: String) =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

class CheckWorker(c: Context, p: WorkerParameters) : Worker(c, p) {
    override fun getForegroundInfo() = Notices.progress(applicationContext, id.hashCode(), "Recherche de nouveautés…")

    override fun doWork(): Result = try {
        Inbox.check(applicationContext.app)
        Result.success()
    } catch (e: IOException) {
        // Sans autorisation, l'écran principal affiche le bouton de connexion.
        if (mayRetry(e) && runAttemptCount < 3) Result.retry() else Result.failure()
    }
}

object Inbox {
    /** Relève les drops du PC. Le contenu des fichiers n'est téléchargé qu'à la demande. */
    @Synchronized
    fun check(app: App) {
        for (f in app.drive.inbox(Protocol.PC)) {
            if (f.version != Protocol.VERSION || f.kind == null || !Protocol.isUuid(f.id)) continue
            if (!app.store.has(f.id)) {
                // Heure d'envoi donnée par le PC, jamais dans le futur : la liste est triée par date.
                fun sentAt(stamp: String) = try { minOf(Instant.parse(stamp).toEpochMilli(), System.currentTimeMillis()) } catch (_: DateTimeException) { System.currentTimeMillis() }
                val d = if (f.kind == Kind.FILE) {
                    Drop(f.id, false, Kind.FILE, State.REMOTE, name = Protocol.safeName(f.name), size = f.size, sha = f.sha256, fileId = f.fileId, at = sentAt(f.created))
                } else {
                    val note = try { app.drive.readNote(f) } catch (e: DriveError) {
                        if (e.why == DriveError.Why.GARBLED || e.why == DriveError.Why.MISSING) continue else throw e
                    }
                    Drop(f.id, false, note.kind, State.DONE, content = note.content, at = sentAt(note.createdAt))
                }
                app.store.add(d)
                val title = when (d.kind) { Kind.TEXT -> "Texte reçu du PC"; Kind.URL -> "Lien reçu du PC"; Kind.FILE -> "Fichier envoyé par le PC" }
                if (!app.onScreen) Notices.show(app, d.id, Notices.RECEIVED, title, d.name.ifEmpty { d.content })
            }
            app.drive.markReceived(f.fileId)
        }
    }
}

private const val LONG = 20L * 1024 * 1024

/** Au-delà de dix minutes, Android arrête un travail sans notification permanente. */
private fun stayAlive(w: Worker, info: ForegroundInfo) {
    try { w.setForegroundAsync(info).get() } catch (_: Exception) { } // refusé en arrière-plan : l'envoi reprendra où il en est
}

object Notices {
    const val SENT = "sent"
    const val RECEIVED = "received"

    fun createChannels(c: Context) = c.getSystemService(NotificationManager::class.java).createNotificationChannels(
        listOf(
            NotificationChannel(SENT, "Envois", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(RECEIVED, "Réceptions et erreurs", NotificationManager.IMPORTANCE_DEFAULT),
        ),
    )

    private fun build(c: Context, channel: String, title: String, text: String) = NotificationCompat.Builder(c, channel)
        .setSmallIcon(R.drawable.ic_stat_drop).setColor(c.getColor(R.color.accent)).setContentTitle(title).setContentText(text.take(200))
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setAutoCancel(true)
        .setContentIntent(PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))

    fun show(c: Context, tag: String, channel: String, title: String, text: String) {
        val n: Notification = build(c, channel, title, text).apply { if (channel == SENT) setTimeoutAfter(10_000) }.build()
        c.getSystemService(NotificationManager::class.java).notify(tag, 1, n) // sans effet si l'utilisateur a refusé les notifications
    }

    fun progress(c: Context, id: Int, title: String) =
        ForegroundInfo(id, build(c, SENT, title, "").setOngoing(true).setProgress(0, 0, true).build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
}

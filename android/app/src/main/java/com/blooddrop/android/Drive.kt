package com.blooddrop.android

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONException
import org.json.JSONObject

/** Panne expliquée à l'utilisateur. retry : un nouvel essai plus tard peut réussir. */
class DriveError(val why: Why, message: String, val waitSeconds: Long = 0) : IOException(message) {
    enum class Why { BUSY, SIGN_IN, QUOTA, MISSING, REFUSED, GARBLED, CORRUPT }
}

/** Un drop présent sur Drive. */
data class Remote(val fileId: String, val name: String, val size: Long, val sha256: String, val id: String, val kind: Kind?, val version: String, val created: String = "")

/** Ce que l'appelant garde entre deux utilisations. */
interface Memory {
    var folderId: String
}

/**
 * Client Google Drive bloquant, à utiliser hors du fil principal.
 * token(refused) : rend un jeton d'accès ; refused est le jeton que Google vient de rejeter.
 */
class Drive(private val base: String, private val memory: Memory, private val token: (refused: String?) -> String) {
    private val api = "$base/drive/v3/files"
    private val upload = "$base/upload/drive/v3/files"

    // ---------------------------------------------------------- Réception

    fun inbox(from: String): List<Remote> = search(Protocol.inboxQuery(from))

    /** Contenu d'une note. Vérifie qu'elle correspond à ses métadonnées. */
    fun readNote(f: Remote): Note {
        val max = Protocol.NOTE_MAX * 6L + 4096 // les échappements JSON peuvent multiplier la taille par six
        if (f.size > max) throw garbled()
        val text = call(Request.Builder().url("$api/${f.fileId}?alt=media")) { it.body!!.source().apply { request(max) }.buffer.readUtf8() }
        val note = Note.decode(text) ?: throw garbled()
        val sound = note.id == f.id && note.kind == f.kind && note.content.toByteArray().size <= Protocol.NOTE_MAX &&
            (note.kind != Kind.URL || Protocol.isWebUrl(note.content))
        return if (sound) note else throw garbled()
    }

    /** Écrit le fichier dans out et contrôle son empreinte. */
    fun download(fileId: String, size: Long, sha256: String, out: OutputStream) {
        val hash = MessageDigest.getInstance("SHA-256")
        var at = 0L
        while (at < size) {
            val end = minOf(at + CHUNK, size)
            val part = call(Request.Builder().url("$api/$fileId?alt=media").header("Range", "bytes=$at-${end - 1}")) { it.body!!.bytes() }
            if (part.size.toLong() != end - at) throw corrupt()
            out.write(part)
            hash.update(part)
            at = end
        }
        val sum = hash.digest().joinToString("") { "%02x".format(it) }
        if (sha256.isNotEmpty() && sum != sha256) throw corrupt()
    }

    fun markReceived(fileId: String) {
        try {
            val body = """{"appProperties":{"consumed":"true"}}""".toRequestBody(JSON)
            call(Request.Builder().url("$api/$fileId?fields=id").patch(body)) {}
        } catch (e: DriveError) {
            if (e.why != DriveError.Why.MISSING) throw e // supprimé entre-temps : rien à marquer
        }
    }

    private fun search(q: String): List<Remote> {
        val all = mutableListOf<Remote>()
        var page: String? = null
        do {
            val url = api.toHttpUrl().newBuilder().addQueryParameter("q", q).addQueryParameter("orderBy", "createdTime")
                .addQueryParameter("pageSize", "100")
                .addQueryParameter("fields", "nextPageToken,files(id,name,mimeType,size,createdTime,sha256Checksum,appProperties)")
            page?.let { url.addQueryParameter("pageToken", it) }
            val o = call(Request.Builder().url(url.build()), ::json)
            val files = o.optJSONArray("files") ?: throw garbled()
            for (i in 0 until files.length()) {
                val f = files.getJSONObject(i)
                val p = f.optJSONObject("appProperties") ?: continue
                all += Remote(f.optString("id"), f.optString("name"), f.optString("size").toLongOrNull() ?: 0, f.optString("sha256Checksum"),
                    p.optString("id"), Kind.of(p.optString("type")), p.optString("v"), f.optString("createdTime"))
            }
            page = o.optString("nextPageToken").ifEmpty { null }
        } while (page != null)
        return all
    }

    // -------------------------------------------------------------- Envoi

    fun sendNote(note: Note) = sendSmall(note.id, Protocol.noteName(note.createdAt, note.id), "application/json", note.kind, note.encode().toByteArray().toRequestBody())

    /** resume : adresse d'un envoi interrompu, ou "". onAddress la reçoit pour pouvoir reprendre plus tard. */
    fun sendFile(id: String, name: String, mime: String, file: File, resume: String = "", onAddress: (String) -> Unit = {}, onProgress: (Long) -> Unit = {}) {
        if (file.length() <= SMALL) sendSmall(id, name, mime, Kind.FILE, file.asRequestBody())
        else sendLarge(id, name, mime, file, resume, onAddress, onProgress)
    }

    private fun folder(): String {
        if (memory.folderId.isEmpty()) {
            val found = search("mimeType='$FOLDER' and trashed=false and " + Protocol.has("app", Protocol.APP) + " and " + Protocol.has("type", "folder"))
            memory.folderId = found.firstOrNull()?.fileId ?: run {
                val meta = JSONObject().put("name", "BloodDrop").put("mimeType", FOLDER)
                    .put("appProperties", JSONObject().put("app", Protocol.APP).put("type", "folder"))
                attempt(Request.Builder().url("$api?fields=id").post(meta.toString().toRequestBody(JSON)), ::json).getString("id")
            }
        }
        return memory.folderId
    }

    private fun meta(id: String, name: String, mime: String, kind: Kind) = JSONObject()
        .put("name", name).put("mimeType", mime).put("parents", org.json.JSONArray().put(folder()))
        .put("appProperties", JSONObject().put("app", Protocol.APP).put("v", Protocol.VERSION).put("id", id)
            .put("source", Protocol.ME).put("type", kind.wire).put("consumed", "false"))
        .toString()

    private fun alreadySent(id: String) = search("trashed=false and " + Protocol.has("id", id)).isNotEmpty()

    /** Faux si le dossier BloodDrop a été mis à la corbeille : l'envoi est à refaire. */
    private fun landed(o: JSONObject): Boolean {
        if (!o.optBoolean("trashed")) return true
        memory.folderId = ""
        return false
    }

    private fun sendSmall(id: String, name: String, mime: String, kind: Kind, content: RequestBody) {
        var tries = 0
        var moved = false
        while (true) {
            try {
                val body = MultipartBody.Builder("blooddrop-$id").setType(RELATED)
                    .addPart(meta(id, name, mime, kind).toRequestBody(JSON))
                    .addPart(typed(content, mime)).build()
                if (attempt(Request.Builder().url("$upload?uploadType=multipart&fields=id,trashed").post(body)) { landed(json(it)) }) return
                if (moved) throw missing()
                moved = true
            } catch (e: IOException) {
                if (e is DriveError && e.why == DriveError.Why.MISSING && !moved) {
                    memory.folderId = ""
                    moved = true
                    continue
                }
                pause(e, tries++)
                if (alreadySent(id)) return // la réponse s'était perdue après un envoi réussi
            }
        }
    }

    private fun sendLarge(id: String, name: String, mime: String, file: File, resume: String, onAddress: (String) -> Unit, onProgress: (Long) -> Unit) {
        val size = file.length()
        fun open(): String {
            val body = meta(id, name, mime, Kind.FILE).toRequestBody(JSON)
            val req = Request.Builder().url("$upload?uploadType=resumable&fields=id,trashed")
                .header("X-Upload-Content-Type", mime).header("X-Upload-Content-Length", size.toString()).post(body)
            return call(req) { it.header("Location") ?: throw garbled() }.also(onAddress)
        }
        var target = resume
        // Un essai précédent a pu aboutir sans que sa réponse arrive.
        if (target.isNotEmpty() && alreadySent(id)) return
        var ask = target.isNotEmpty() // demander d'abord à Google où il en est
        if (target.isEmpty()) {
            target = try { open() } catch (e: DriveError) {
                if (e.why != DriveError.Why.MISSING) throw e
                memory.folderId = ""
                open()
            }
        }
        var at = 0L
        var tries = 0
        var reopened = false
        while (true) {
            val end = minOf(at + CHUNK, size)
            val req = Request.Builder().url(target).run {
                if (ask) header("Content-Range", "bytes */$size").put(ByteArray(0).toRequestBody())
                else header("Content-Range", "bytes $at-${end - 1}/$size").put(slice(file, at, end - at))
            }.build()
            try {
                // L'adresse d'envoi vaut autorisation : le jeton n'est pas joint.
                val done = http.newCall(req).execute().use { r ->
                    when {
                        r.isSuccessful -> { if (!landed(json(r))) throw missing(); true }
                        r.code == 308 -> {
                            val next = r.header("Range")?.substringAfter('-')?.toLongOrNull()?.plus(1) ?: 0
                            if (next > at) tries = 0
                            at = next
                            ask = false
                            onProgress(at)
                            false
                        }
                        else -> throw errorOf(r)
                    }
                }
                if (done) return
            } catch (e: IOException) {
                // Adresse périmée (une semaine) : on repart de zéro une fois.
                if (e is DriveError && e.why == DriveError.Why.MISSING && !reopened) {
                    reopened = true
                    target = open()
                    at = 0
                    ask = false
                    continue
                }
                pause(e, tries++)
                ask = true
            }
        }
    }

    private fun typed(body: RequestBody, mime: String) = object : RequestBody() {
        override fun contentType(): MediaType = mime.toMediaTypeOrNull() ?: OCTETS
        override fun contentLength() = body.contentLength()
        override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
    }

    private fun slice(file: File, at: Long, count: Long) = object : RequestBody() {
        override fun contentType(): MediaType? = null
        override fun contentLength() = count
        override fun writeTo(sink: BufferedSink) = RandomAccessFile(file, "r").use { f ->
            f.seek(at)
            val buffer = ByteArray(64 * 1024)
            var left = count
            while (left > 0) {
                val n = f.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (n < 0) throw IOException("fichier raccourci")
                sink.write(buffer, 0, n)
                left -= n
            }
        }
    }

    // ----------------------------------------------------------- Requêtes

    /** Une tentative, avec un renouvellement de jeton si Google refuse le premier. */
    private fun <T> attempt(req: Request.Builder, read: (Response) -> T): T {
        val first = token(null)
        http.newCall(req.header("Authorization", "Bearer $first").build()).execute().use { if (it.code != 401) return take(it, read) }
        http.newCall(req.header("Authorization", "Bearer " + token(first)).build()).execute().use { return take(it, read) }
    }

    private fun <T> take(r: Response, read: (Response) -> T): T = if (r.isSuccessful) read(r) else throw errorOf(r)

    /** Requête sans danger si elle est répétée. */
    private fun <T> call(req: Request.Builder, read: (Response) -> T): T {
        var tries = 0
        while (true) try { return attempt(req, read) } catch (e: IOException) { pause(e, tries++) }
    }

    /** Relance l'erreur s'il ne sert à rien de réessayer. Sinon attend 1, 2, 4… secondes. */
    private fun pause(e: IOException, tries: Int) {
        if (tries >= RETRIES || (e is DriveError && e.why != DriveError.Why.BUSY) || Thread.interrupted()) throw e
        val asked = (e as? DriveError)?.waitSeconds ?: 0
        Thread.sleep(maxOf(asked, 1L shl tries) * 1000 + Random.nextLong(1000))
    }

    private fun json(r: Response) = try { JSONObject(r.body!!.string()) } catch (_: JSONException) { throw garbled() }

    private fun errorOf(r: Response): DriveError {
        val error = try { JSONObject(r.body!!.string()).optJSONObject("error") } catch (_: JSONException) { null }
        val reason = error?.optJSONArray("errors")?.optJSONObject(0)?.optString("reason") ?: error?.optString("status") ?: ""
        return when {
            r.code == 404 || r.code == 410 -> missing()
            r.code == 401 -> signIn()
            reason == "storageQuotaExceeded" -> DriveError(DriveError.Why.QUOTA, "Votre espace Google Drive est plein.")
            r.code == 429 || r.code >= 500 || reason == "rateLimitExceeded" || reason == "userRateLimitExceeded" ->
                DriveError(DriveError.Why.BUSY, "Google Drive est momentanément saturé.", minOf(r.header("Retry-After")?.toLongOrNull() ?: 0, 64))
            else -> DriveError(DriveError.Why.REFUSED, "Google Drive a refusé la demande (${r.code} $reason).")
        }
    }

    companion object {
        const val GOOGLE = "https://www.googleapis.com"
        private const val FOLDER = "application/vnd.google-apps.folder"
        private const val CHUNK = 8L * 1024 * 1024
        private const val SMALL = 5L * 1024 * 1024
        private const val RETRIES = 3
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val RELATED = "multipart/related".toMediaType()
        private val OCTETS = "application/octet-stream".toMediaType()
        // Pas de renvoi silencieux par OkHttp : il créerait des doublons. sendSmall et sendLarge savent reprendre.
        private val http = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).build()

        fun signIn() = DriveError(DriveError.Why.SIGN_IN, "Connexion à Google Drive requise.")
        private fun missing() = DriveError(DriveError.Why.MISSING, "Ce fichier n'existe plus sur Google Drive.")
        private fun garbled() = DriveError(DriveError.Why.GARBLED, "Réponse inattendue de Google Drive.")
        private fun corrupt() = DriveError(DriveError.Why.CORRUPT, "Le fichier reçu est abîmé.")
    }
}

package com.blooddrop.android

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.concurrent.CopyOnWriteArraySet

/** WAITING : à envoyer. REMOTE : fichier du PC encore sur Drive. LOADING : en téléchargement. DONE : envoyé, ou reçu. GONE : supprimé. */
enum class State { WAITING, FAILED, REMOTE, LOADING, DONE, GONE }

/**
 * Une ligne de l'historique.
 * path : copie à envoyer, ou adresse du fichier téléchargé. upload : adresse d'un envoi interrompu.
 */
data class Drop(
    val id: String, val sent: Boolean, val kind: Kind, val state: State, val content: String = "", val name: String = "", val mime: String = "",
    val size: Long = 0, val sha: String = "", val fileId: String = "", val path: String = "", val upload: String = "", val error: String = "",
    val at: Long = System.currentTimeMillis(),
)

class Store(context: Context) : SQLiteOpenHelper(context, "history.db", null, 1) {
    val listeners = CopyOnWriteArraySet<() -> Unit>()

    override fun onCreate(db: SQLiteDatabase) = db.execSQL(
        "CREATE TABLE drops(id TEXT PRIMARY KEY, sent INTEGER NOT NULL, kind TEXT NOT NULL, state TEXT NOT NULL, content TEXT NOT NULL, name TEXT NOT NULL, " +
            "mime TEXT NOT NULL, size INTEGER NOT NULL, sha TEXT NOT NULL, file_id TEXT NOT NULL, path TEXT NOT NULL, upload TEXT NOT NULL, error TEXT NOT NULL, at INTEGER NOT NULL)",
    )

    override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) = Unit

    /** Faux si l'id est déjà connu. */
    fun add(d: Drop): Boolean {
        val v = ContentValues().apply {
            put("id", d.id); put("sent", if (d.sent) 1 else 0); put("kind", d.kind.wire); put("state", d.state.name); put("content", d.content)
            put("name", d.name); put("mime", d.mime); put("size", d.size); put("sha", d.sha); put("file_id", d.fileId); put("path", d.path)
            put("upload", d.upload); put("error", d.error); put("at", d.at)
        }
        val fresh = writableDatabase.insertWithOnConflict("drops", null, v, SQLiteDatabase.CONFLICT_IGNORE) != -1L
        if (fresh) changed()
        return fresh
    }

    fun update(id: String, state: State, error: String = "", path: String? = null) {
        val v = ContentValues().apply { put("state", state.name); put("error", error); path?.let { put("path", it) } }
        // Un envoi qui se termine ne fait pas réapparaître un élément supprimé.
        writableDatabase.update("drops", v, "id=? AND state<>'GONE'", arrayOf(id))
        changed()
    }

    /** Efface le contenu mais garde l'id : sinon, un drop pas encore marqué sur Drive reviendrait. */
    fun delete(ids: List<String>) {
        val v = ContentValues().apply { put("state", State.GONE.name); for (k in listOf("content", "name", "path", "upload", "error")) put(k, "") }
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (id in ids) db.update("drops", v, "id=?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        changed()
    }

    fun setUpload(id: String, address: String) {
        writableDatabase.update("drops", ContentValues().apply { put("upload", address) }, "id=?", arrayOf(id))
    }

    /** Vrai aussi pour un élément supprimé. */
    fun has(id: String) = query("WHERE id=?", id).isNotEmpty()
    fun get(id: String) = query("WHERE id=? AND state<>'GONE'", id).firstOrNull()
    fun recent() = query("WHERE state<>'GONE' ORDER BY at DESC, rowid DESC LIMIT 200")

    /** Tout ce que « Tout effacer » retire : les transferts en cours restent. */
    fun settled() = query("WHERE state NOT IN ('GONE','WAITING','LOADING')")

    private fun query(tail: String, vararg args: String): List<Drop> =
        // content est borné : une ligne trop grande ferait échouer le curseur (2 Mo).
        readableDatabase.rawQuery("SELECT id,sent,kind,state,content,name,mime,size,sha,file_id,path,upload,error,at FROM drops $tail", args).use { c ->
            generateSequence { if (c.moveToNext()) row(c) else null }.toList()
        }

    private fun row(c: Cursor) = Drop(
        c.getString(0), c.getInt(1) == 1, Kind.of(c.getString(2))!!, State.valueOf(c.getString(3)), c.getString(4), c.getString(5), c.getString(6),
        c.getLong(7), c.getString(8), c.getString(9), c.getString(10), c.getString(11), c.getString(12), c.getLong(13),
    )

    private fun changed() = listeners.forEach { it() }
}

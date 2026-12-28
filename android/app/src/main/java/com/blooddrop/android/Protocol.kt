package com.blooddrop.android

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import org.json.JSONException
import org.json.JSONObject

/** Contrat partagé avec Windows (docs/PROTOCOL.md). Aucune dépendance à Android. */
object Protocol {
    const val APP = "blooddrop"
    const val VERSION = "1"
    const val ME = "android"
    const val PC = "windows"

    /** Au-delà, un texte part comme fichier .txt. */
    const val NOTE_MAX = 1_048_576

    private val STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)
    private val UUID_SHAPE = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    private val BAD_IN_URL = Regex("[\\x00-\\x20\\x7f\"<>]")
    private val BAD_IN_NAME = Regex("[\\x00-\\x1f\\x7f<>:\"/\\\\|?*\\x{202a}-\\x{202e}\\x{2066}-\\x{2069}]")

    fun newId(): String = UUID.randomUUID().toString()
    fun isUuid(s: String) = UUID_SHAPE.matches(s)
    fun stamp(at: Instant): String = STAMP.format(at)

    /** Une unique URL http(s), sans espace ni caractère de contrôle. */
    fun isWebUrl(s: String): Boolean {
        val host = when {
            s.startsWith("https://", ignoreCase = true) -> 8
            s.startsWith("http://", ignoreCase = true) -> 7
            else -> return false
        }
        return s.length > host && s[host] !in "/?#" && !BAD_IN_URL.containsMatchIn(s)
    }

    fun classify(content: String) = if (isWebUrl(content.trim())) Kind.URL else Kind.TEXT

    /** AAAAMMJJTHHMMSSZ_xxxxxxxx.json */
    fun noteName(createdAt: String, id: String) = createdAt.take(19).replace("-", "").replace(":", "") + "Z_" + id.take(8) + ".json"

    /** Nom de fichier sûr à partir d'un nom venu du réseau : 200 octets au plus, extension gardée. */
    fun safeName(raw: String): String {
        var name = BAD_IN_NAME.replace(raw, "_").trimEnd('.', ' ').trimStart()
        if (name.toByteArray().size > 200) {
            val dot = name.lastIndexOf('.')
            val ext = if (dot > 0 && name.length - dot <= 40) name.substring(dot) else ""
            var stem = name.removeSuffix(ext)
            while ((stem + ext).toByteArray().size > 200) stem = stem.dropLast(if (stem.last().isLowSurrogate()) 2 else 1)
            name = stem + ext
        }
        return name.ifEmpty { "fichier" }
    }

    fun inboxQuery(from: String) =
        "trashed=false and " + has("app", APP) + " and " + has("source", from) + " and " + has("consumed", "false")

    fun has(key: String, value: String) = "appProperties has { key='$key' and value='$value' }"
}

enum class Kind(val wire: String) {
    TEXT("text"), URL("url"), FILE("file");

    companion object { fun of(wire: String?) = entries.find { it.wire == wire } }
}

/** Un texte ou un lien, tel qu'écrit dans son fichier JSON. */
data class Note(val id: String, val kind: Kind, val content: String, val source: String, val createdAt: String) {
    fun encode(): String = JSONObject().put("id", id).put("type", kind.wire).put("content", content)
        .put("source", source).put("created_at", createdAt).toString()

    companion object {
        /** null si un champ manque ou n'a pas le bon type. */
        fun decode(json: String): Note? = try {
            val o = JSONObject(json)
            fun text(key: String) = o.opt(key) as? String
            Note(text("id")!!, Kind.of(text("type"))!!, text("content")!!, text("source")!!, text("created_at") ?: "")
        } catch (_: JSONException) { null } catch (_: NullPointerException) { null }
    }
}

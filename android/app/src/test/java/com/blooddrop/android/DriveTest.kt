package com.blooddrop.android

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Même faux Drive que les tests Windows : windows/e2e/fake_drive.mjs. Demande Node. */
class DriveTest : Memory {
    override var folderId = ""
    private var node: Process? = null
    private lateinit var base: String
    private lateinit var drive: Drive

    @Before fun start() {
        val script = File("../../windows/e2e/fake_drive.mjs").canonicalPath
        node = try { ProcessBuilder("node", script).redirectErrorStream(true).start() } catch (_: java.io.IOException) { null }
        assumeTrue("Node est absent", node != null)
        base = node!!.inputStream.bufferedReader().readLine()
        drive = Drive(base, this) { refused -> if (refused == null) "test" else "test2" }
    }

    @After fun stop() { node?.destroy() }

    private fun control(command: String): String = (URL("$base/test/$command").openConnection() as HttpURLConnection).inputStream.bufferedReader().readText()
    private fun note(text: String) = Note(Protocol.newId(), Protocol.classify(text), text, Protocol.ME, "2026-12-28T10:15:30.000Z")

    @Test fun texteEnvoyeUneSeuleFoisMalgreUneReponsePerdue() {
        control("lose?match=uploadType=multipart")
        val n = note("Été 🩸")
        drive.sendNote(n)
        val seen = drive.inbox(Protocol.ME)
        assertEquals(1, seen.size)
        assertEquals(n, drive.readNote(seen[0]))
        drive.markReceived(seen[0].fileId)
        assertEquals(0, drive.inbox(Protocol.ME).size)
    }

    @Test fun grosFichierRepris() {
        val f = File.createTempFile("bdrop", ".bin").apply { deleteOnExit(); writeBytes(Random.nextBytes(20_000_001)) }
        control("lose?match=PUT")
        var address = ""
        drive.sendFile(Protocol.newId(), "à b.mp4", "video/mp4", f, onAddress = { address = it })
        assertEquals(true, address.startsWith(base))
        val seen = drive.inbox(Protocol.ME).single()
        val out = ByteArrayOutputStream()
        drive.download(seen.fileId, seen.size, seen.sha256, out)
        assertArrayEquals(f.readBytes(), out.toByteArray())
        assertThrows(DriveError::class.java) { drive.download(seen.fileId, seen.size, "00", ByteArrayOutputStream()) }
    }

    @Test fun envoiTermineAvantReprise() {
        val f = File.createTempFile("bdrop", ".bin").apply { deleteOnExit(); writeBytes(ByteArray(6_000_000)) }
        val id = Protocol.newId()
        var address = ""
        drive.sendFile(id, "x", "x/y", f, onAddress = { address = it })
        drive.sendFile(id, "x", "x/y", f, address)
        assertEquals(1, drive.inbox(Protocol.ME).size)
    }

    @Test fun petitsFichiersEtDossierSupprime() {
        val f = File.createTempFile("bdrop", ".bin").apply { deleteOnExit() }
        drive.sendFile(Protocol.newId(), "vide", "x/y", f)
        control("trash-folder")
        drive.sendNote(note("https://a.b"))
        assertEquals(listOf(Kind.URL), drive.inbox(Protocol.ME).map { it.kind }) // le premier est parti avec le dossier
        folderId = "inconnu"
        drive.sendNote(note("c"))
        assertEquals(2, drive.inbox(Protocol.ME).size)
    }

    @Test fun jetonRefusePuisRenouvele() {
        control("refuse?token=test")
        drive.sendNote(note("a"))
        control("refuse?token=test2")
        assertEquals(DriveError.Why.SIGN_IN, assertThrows(DriveError::class.java) { drive.sendNote(note("b")) }.why)
    }

    @Test fun quotaPlein() {
        control("fail?match=upload&status=403&reason=storageQuotaExceeded")
        assertEquals(DriveError.Why.QUOTA, assertThrows(DriveError::class.java) { drive.sendNote(note("a")) }.why)
    }
}

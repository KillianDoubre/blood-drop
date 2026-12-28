package com.blooddrop.android

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    @Test fun liens() {
        for (s in listOf("https://a.b/c?d=1", "HTTP://a.b")) assertTrue(s, Protocol.isWebUrl(s))
        for (s in listOf("", "https://", "https:///x", "ftp://a", "javascript:alert(1)", "https://a b", "https://a\nb", "voir https://a.b")) assertFalse(s, Protocol.isWebUrl(s))
        assertEquals(Kind.URL, Protocol.classify("  https://a.b \n"))
        assertEquals(Kind.TEXT, Protocol.classify("Titre\nhttps://a.b"))
    }

    @Test fun noms() {
        assertEquals("20261228T101530Z_3f0c9f0e.json", Protocol.noteName("2026-12-28T10:15:30.000Z", "3f0c9f0e-6d0b-4c57-9a52-0d8a1c1b7e11"))
        assertEquals("2026-12-28T10:15:30.007Z", Protocol.stamp(Instant.parse("2026-12-28T10:15:30.007Z")))
        assertEquals(".._.._x.txt", Protocol.safeName("../../x.txt"))
        assertEquals("a_gpj.exe", Protocol.safeName("a" + 0x202e.toChar() + "gpj.exe"))
        assertEquals("fichier", Protocol.safeName(" .. "))
        val long = Protocol.safeName("é".repeat(300) + ".jpeg")
        assertTrue(long.endsWith("é.jpeg") && long.toByteArray().size in 199..200)
    }

    @Test fun notes() {
        val n = Note(Protocol.newId(), Kind.TEXT, "é\"\n🩸", Protocol.ME, "2026-12-28T10:15:30.000Z")
        assertTrue(Protocol.isUuid(n.id))
        assertEquals(n, Note.decode(n.encode()))
        for (bad in listOf("", "[]", "{}", """{"id":"a","type":"text","content":3,"source":"windows"}""", """{"id":"a","type":"x","content":"","source":"windows"}""")) assertNull(bad, Note.decode(bad))
    }
}

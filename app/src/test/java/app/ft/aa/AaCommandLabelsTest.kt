package app.ft.aa

import app.ft.aa.AaCommandLabels.Companion.ENGLISH_START
import app.ft.aa.AaCommandLabels.Companion.ENGLISH_STOP
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AaCommandLabelsTest {
    private class Table(private val names: Map<Int, String>, private val texts: Map<Int, String>) : AaCommandLabels.Strings {
        var textCalls = 0
        override fun type(id: Int): String? = names[id]
        override fun text(id: Int): String? {
            textCalls++
            return texts[id]
        }
    }

    private class Builder {
        val names = HashMap<Int, String>()
        val texts = HashMap<Int, String>()

        fun type(type: Int, name: String, entries: Iterable<Int>, text: (Int) -> String? = { "$name $it" }) {
            for (entry in entries) {
                val id = AaCommandLabels.resourceId(type, entry)
                names[id] = name
                text(entry)?.let { texts[id] = it }
            }
        }
    }

    private fun table(build: Builder.() -> Unit): Table = Builder().apply(build).let { Table(it.names, it.texts) }

    private fun id(type: Int, entry: Int) = AaCommandLabels.resourceId(type, entry)

    private val targets = setOf(ENGLISH_START, ENGLISH_STOP)

    @Test fun findsTheCommandsOnlyInTheStringTable() {
        val strings = table {
            type(1, "attr", 0..9) { if (it == 3) ENGLISH_START else "attr $it" }
            type(2, "drawable", 0..4)
            type(3, "string", 0..2999) {
                when (it) {
                    1234, 2999 -> ENGLISH_START
                    2001 -> ENGLISH_STOP
                    else -> "string $it"
                }
            }
            type(4, "plurals", 0..2)
        }
        val found = AaCommandLabels.find(strings, targets)
        assertEquals(listOf(id(3, 1234), id(3, 2999)), found[ENGLISH_START])
        assertEquals(listOf(id(3, 2001)), found[ENGLISH_STOP])
    }

    @Test fun gapsAndTextsMissingInEnglishDoNotEndTheScan() {
        val strings = table {
            type(1, "string", 0..99)
            type(1, "string", 400..449) { null }
            type(1, "string", 450..450) { ENGLISH_STOP }
        }
        assertEquals(listOf(id(1, 450)), AaCommandLabels.find(strings, targets)[ENGLISH_STOP])
    }

    @Test fun theScanEndsSoonAfterTheLastString() {
        val strings = table { type(1, "string", 0..999) }
        assertTrue(AaCommandLabels.find(strings, targets).isEmpty())
        assertEquals(1000 + 512, strings.textCalls)
    }

    @Test fun aStringTableMissingItsFirstEntriesIsStillRead() {
        val strings = table { type(1, "string", 10..20) { if (it == 15) ENGLISH_START else "string $it" } }
        assertEquals(listOf(id(1, 15)), AaCommandLabels.find(strings, targets)[ENGLISH_START])
    }

    @Test fun typesAfterAShortGapAreStillRead() {
        val strings = table {
            type(1, "attr", 0..0)
            type(5, "string", 0..0) { ENGLISH_START }
        }
        assertEquals(listOf(id(5, 0)), AaCommandLabels.find(strings, targets)[ENGLISH_START])
    }

    @Test fun translationsCoverEveryLanguageAndKeepTheBuiltInNames() {
        val a = id(3, 7)
        val b = id(3, 8)
        val german = Table(emptyMap(), mapOf(a to "Haupteinheit-Server starten", b to "Haupteinheit-Server starten"))
        val french = Table(emptyMap(), mapOf(a to "Démarrer le serveur de l'unité principale"))
        val blank = Table(emptyMap(), mapOf(a to "  ", b to ""))
        val start = AaCommandLabels.translations(listOf(a, b), listOf(german, french, blank))
        assertEquals(setOf("Haupteinheit-Server starten", "Démarrer le serveur de l'unité principale"), start)

        val labels = AaCommandLabels.combine(start, setOf("Haupteinheit-Server beenden"))
        assertEquals(AaCommandLabels.BUILT_IN.start + start, labels.start)
        assertEquals(AaCommandLabels.BUILT_IN.stop + "Haupteinheit-Server beenden", labels.stop)
    }

    @Test fun aTextUsedForBothCommandsIsLeftOut() {
        val labels = AaCommandLabels.combine(setOf("Server", "Server starten"), setOf("Server", "Server beenden"))
        assertEquals(AaCommandLabels.BUILT_IN.start + "Server starten", labels.start)
        assertEquals(AaCommandLabels.BUILT_IN.stop + "Server beenden", labels.stop)
    }
}

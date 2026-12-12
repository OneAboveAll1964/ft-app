package app.ft.core

import android.content.Context
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.RETURNS_SELF
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class PhoneStyleTest {
    private fun realPrefs(initial: Map<String, Any> = emptyMap()): Pair<Prefs, MutableMap<String, Any>> {
        val values = initial.toMutableMap()
        val context = mock(Context::class.java)
        val shared = mock(SharedPreferences::class.java)
        `when`(context.getSharedPreferences("ft", Context.MODE_PRIVATE)).thenReturn(shared)
        `when`(shared.all).thenAnswer { values.toMap() }
        `when`(shared.getInt(anyString(), anyInt())).thenAnswer { values[it.getArgument<String>(0)] ?: it.getArgument<Int>(1) }
        `when`(shared.getString(anyString(), anyString())).thenAnswer { values[it.getArgument<String>(0)] ?: it.getArgument<String>(1) }
        `when`(shared.getBoolean(anyString(), anyBoolean())).thenAnswer { values[it.getArgument<String>(0)] ?: it.getArgument<Boolean>(1) }
        `when`(shared.edit()).thenAnswer {
            val pending = mutableMapOf<String, Any?>()
            val editor = mock(SharedPreferences.Editor::class.java, RETURNS_SELF)
            doAnswer { pending[it.getArgument(0)] = it.getArgument<Boolean>(1); editor }.`when`(editor).putBoolean(anyString(), anyBoolean())
            doAnswer {
                pending.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
                null
            }.`when`(editor).apply()
            editor
        }
        return Prefs(context) to values
    }

    @Test
    fun modernAndGlassToggleIndependently() {
        val (prefs, store) = realPrefs()
        PhoneStyle.init(prefs)
        assertFalse(PhoneStyle.modern.value)
        assertFalse(PhoneStyle.glass.value)

        PhoneStyle.setGlass(true)
        assertFalse(PhoneStyle.modern.value)
        assertTrue(PhoneStyle.glass.value)
        assertEquals(true, store["glassPhoneUi"])

        PhoneStyle.setModern(true)
        assertTrue(PhoneStyle.modern.value)
        assertTrue(PhoneStyle.glass.value)
        assertEquals(true, store["modernPhoneUi"])

        PhoneStyle.setModern(false)
        assertFalse(PhoneStyle.modern.value)
        assertTrue(PhoneStyle.glass.value)
    }

    @Test
    fun backupPreservesGlassPhoneUi() {
        val portable = Backup.portableValues(mapOf("modernPhoneUi" to false, "glassPhoneUi" to true))
        assertEquals(mapOf("modernPhoneUi" to false, "glassPhoneUi" to true), portable)
    }
}

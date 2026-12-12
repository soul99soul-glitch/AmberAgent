package app.amber.feature.ui.pages.setting

import java.io.ByteArrayInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleServiceAccountImportTest {
    private class Input(text: String) : ByteArrayInputStream(text.toByteArray()) {
        var closed = false
        override fun close() {
            closed = true
            super.close()
        }
    }

    @Test
    fun opensOffCallerThreadClosesAndKeepsOnlyImportedFields() = runBlocking {
        val caller = Thread.currentThread()
        val input = Input("""{"client_email":" a@b.test ","private_key":"key","project_id":"project"}""")
        val result = readGoogleServiceAccount {
            assertNotSame(caller, Thread.currentThread())
            input
        }
        assertTrue(input.closed)
        assertEquals(GoogleServiceAccount("a@b.test", "key", "project"), result)
        val noProject = readGoogleServiceAccount { Input("""{"client_email":"a@b.test","private_key":"key"}""") }
        assertEquals("", noProject.projectId)
    }

    @Test
    fun invalidOrPartialAccountsNeverReachEdit() = runBlocking {
        var edits = 0
        for (text in listOf("bad", "{}", """{"client_email":"a"}""", """{"private_key":"key"}""",
            """{"client_email":"a","private_key":" "}""", """{"client_email":"a","private_key":123}""")) {
            val input = Input(text)
            assertTrue(runCatching { readGoogleServiceAccount { input }.also { edits++ } }.isFailure)
            assertTrue(input.closed)
        }
        assertEquals(0, edits)
    }
}

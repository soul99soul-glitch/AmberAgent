package app.amber.feature.prompts

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentPersonaAvatarStoreTest {
    private fun minimalGifBytes(tag: Byte = 1): ByteArray = byteArrayOf(
        'G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(),
        '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte(),
        1, 0, 1, 0, 0, 0, 0, tag,
    )

    @Test
    fun failedManifestWriteKeepsThePreviouslySelectedSlot() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val tempRoot = File(context.cacheDir, "persona_avatar_save_failure_${System.nanoTime()}")
        try {
            val store = AgentPersonaAvatarStore(context = context, baseDirProvider = { tempRoot })
            val original = store.saveSlot(
                PersonaAvatarSlot.IDLE,
                store.importSlotRawBytesForTest(minimalGifBytes(1)),
            )
            val slotsDir = File(original.filePath).parentFile!!
            assertTrue(File(slotsDir, "manifest.json.new").mkdir())

            val failure = runCatching {
                store.saveSlot(PersonaAvatarSlot.IDLE, store.importSlotRawBytesForTest(minimalGifBytes(2)))
            }.exceptionOrNull()

            assertTrue(failure is IOException)
            assertEquals(original, store.statePack.value.assetForSlot(PersonaAvatarSlot.IDLE))
            assertArrayEquals(minimalGifBytes(1), File(original.filePath).readBytes())
            assertEquals(listOf(File(original.filePath)), slotsDir.listFiles { file -> file.extension == "gif" }?.toList())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun persistsFourSlotsLocallyReloadsReplacesAndClearsCleanly() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val tempRoot = File(context.cacheDir, "persona_avatar_store_test_${System.nanoTime()}").apply { mkdirs() }
        try {
            val store = AgentPersonaAvatarStore(context = context, baseDirProvider = { tempRoot })
            store.awaitLoaded()
            assertFalse(store.statePack.value.hasAnyCustomAvatar)

            val idleImport = store.importSlotRawBytesForTest(minimalGifBytes(1))
            val workingImport = store.importSlotRawBytesForTest(minimalGifBytes(2))
            val handoffImport = store.importSlotRawBytesForTest(minimalGifBytes(3))
            val searchingImport = store.importSlotRawBytesForTest(minimalGifBytes(4))

            val savedIdle = store.saveSlot(PersonaAvatarSlot.IDLE, idleImport)
            val savedWorking = store.saveSlot(PersonaAvatarSlot.WORKING, workingImport)
            store.saveSlot(PersonaAvatarSlot.HANDOFF, handoffImport)
            store.saveSlot(PersonaAvatarSlot.SEARCHING, searchingImport)

            assertTrue(File(savedIdle.filePath).isFile)
            assertArrayEquals(minimalGifBytes(1), File(savedIdle.filePath).readBytes())
            assertTrue(savedIdle.isAnimated)
            assertEquals("image/gif", savedIdle.mimeType)
            assertEquals(4, store.statePack.value.assets.size)

            // Reload from disk in a fresh store instance -> manifest + files survive restart.
            val reloaded = AgentPersonaAvatarStore(context = context, baseDirProvider = { tempRoot })
            reloaded.awaitLoaded()
            assertEquals(4, reloaded.statePack.value.assets.size)
            assertEquals(savedWorking.filePath, reloaded.statePack.value.assetForSlot(PersonaAvatarSlot.WORKING)?.filePath)

            // Replacing a slot deletes the previous file and updates the manifest.
            val replacedIdle = reloaded.saveSlot(
                PersonaAvatarSlot.IDLE,
                reloaded.importSlotRawBytesForTest(minimalGifBytes(9)),
            )
            assertTrue(File(replacedIdle.filePath).isFile)
            assertArrayEquals(minimalGifBytes(9), File(replacedIdle.filePath).readBytes())
            if (replacedIdle.filePath != savedIdle.filePath) {
                assertFalse("Old replaced slot file should be removed", File(savedIdle.filePath).exists())
            }

            // Clearing one slot removes only that slot; fallback chain still works.
            reloaded.clearSlot(PersonaAvatarSlot.HANDOFF)
            assertNull(reloaded.statePack.value.assetForSlot(PersonaAvatarSlot.HANDOFF))
            assertEquals(
                PersonaAvatarSlot.WORKING,
                reloaded.statePack.value.resolveAsset(PersonaAvatarRuntimeState.HANDOFF)?.slot,
            )

            // Clearing all slots restores empty default pack.
            reloaded.clearAllSlots()
            assertFalse(reloaded.statePack.value.hasAnyCustomAvatar)
            assertNull(reloaded.avatar.value)
            assertNotNull(tempRoot)
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}

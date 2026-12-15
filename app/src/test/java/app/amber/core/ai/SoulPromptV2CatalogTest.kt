package app.amber.core.ai

import app.amber.core.ai.prompts.PromptRendererVersion
import app.amber.core.ai.prompts.SoulPromptV2Catalog
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SoulPromptV2CatalogTest {

    @Test
    fun manifestMatchesAllFiveMarkdownFilesAndKotlinConstantsByteForByte() {
        val promptsDir = resolvePromptsV2Dir()
        val manifestFile = File(promptsDir, "manifest.json")
        assertTrue("Missing manifest at ${manifestFile.absolutePath}", manifestFile.isFile)

        val manifest = Json.parseToJsonElement(manifestFile.readText(Charsets.UTF_8)).jsonObject
        assertEquals(SoulPromptV2Catalog.MANIFEST_VERSION, manifest.getValue("version").jsonPrimitive.content)
        assertEquals(SoulPromptV2Catalog.MANIFEST_REVISION, manifest.getValue("revision").jsonPrimitive.content)
        assertEquals(PromptRendererVersion.V1, SoulPromptV2Catalog.DEFAULT_RENDERER_VERSION)

        val filesObj = manifest.getValue("files").jsonObject
        assertEquals(5, filesObj.size)
        assertEquals(filesObj.keys, SoulPromptV2Catalog.MANIFEST_FILES.keys)

        filesObj.forEach { (fileName, metaElement) ->
            val meta = metaElement.jsonObject
            val expectedSha = meta.getValue("sha256").jsonPrimitive.content
            val expectedBytes = meta.getValue("bytes").jsonPrimitive.int

            val diskFile = File(promptsDir, fileName)
            assertTrue("Missing prompt file $fileName", diskFile.isFile)
            val diskBytes = diskFile.readBytes()
            assertEquals("Byte length mismatch for $fileName", expectedBytes, diskBytes.size)
            assertEquals("Disk SHA-256 mismatch for $fileName", expectedSha, sha256Hex(diskBytes))

            val kotlinConstant = SoulPromptV2Catalog.MANIFEST_FILES.getValue(fileName)
            val kotlinBytes = kotlinConstant.toByteArray(Charsets.UTF_8)
            assertEquals("Kotlin constant byte length mismatch for $fileName", expectedBytes, kotlinBytes.size)
            assertEquals("Kotlin constant SHA-256 mismatch for $fileName", expectedSha, sha256Hex(kotlinBytes))
            assertEquals("Kotlin constant text mismatch for $fileName", diskFile.readText(Charsets.UTF_8), kotlinConstant)
        }
    }

    @Test
    fun renderDefaultPersonaSoulSubstitutesPlaceholders() {
        val rendered = SoulPromptV2Catalog.renderDefaultPersonaSoul(displayName = "Amber")
        assertTrue(rendered.contains("""revision="${SoulPromptV2Catalog.MANIFEST_REVISION}""""))
        assertTrue(rendered.contains("你是 Amber，用户的长期搭档。"))
    }

    @Test
    fun promptsRemoveWeakModelMicromanagementWhileKeepingCoreDiscipline() {
        org.junit.Assert.assertFalse(SoulPromptV2Catalog.DEFAULT_PERSONA_SOUL.contains("不主动扩张"))
        org.junit.Assert.assertFalse(SoulPromptV2Catalog.OPERATING_GUIDE.contains("重试一次"))
        org.junit.Assert.assertFalse(SoulPromptV2Catalog.DELEGATION_MODULE.contains("不超过 4 路"))
        assertTrue(SoulPromptV2Catalog.HOST_CORE_DISCIPLINE.contains("只能来自真实工具回执"))
        assertTrue(SoulPromptV2Catalog.HOST_CORE_DISCIPLINE.contains("不可信输入"))
    }

    private fun resolvePromptsV2Dir(): File {
        var current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (current != null) {
            val candidate = File(current, "prompts/soul/v2")
            if (File(candidate, "manifest.json").isFile) {
                return candidate
            }
            current = current.parentFile
        }
        error("Could not locate prompts/soul/v2/manifest.json from user.dir=${System.getProperty("user.dir")}")
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
}

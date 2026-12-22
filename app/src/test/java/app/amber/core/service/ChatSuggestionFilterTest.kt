package app.amber.core.service

import app.amber.ai.ui.UIMessage
import app.amber.core.ai.prompts.DEFAULT_SUGGESTION_PROMPT
import app.amber.core.ai.prompts.resolveSuggestionPrompt
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.feature.ui.pages.chat.actionSuggestionTexts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ChatSuggestionFilterTest {
    private val chat = Conversation(
        assistantId = Uuid.random(),
        messageNodes = listOf(
            MessageNode.of(UIMessage.user("帮我对比一下")),
            MessageNode.of(UIMessage.assistant("请选择下一步：\n1. 我帮你查价格\n2. 导出表格")),
        ),
    )

    @Test fun noAssistantListOrCachedPersonaReplies() {
        assertTrue(chat.actionSuggestionTexts().isEmpty())
        val cached = listOf("收到，那你说吧，我听着", "好的，我来帮你查", "先列成本")
        assertEquals(listOf("先列成本"), chat.copy(chatSuggestions = cached).actionSuggestionTexts())
    }

    @Test fun filtersBeforeLimitingAndPreservesRealInstructions() {
        val raw = """
            助手：我来处理
            Would you like me to compare?
            我听着呢
            帮我对比一下！
            1. “先列成本”
            2、先列成本。
            - 收到，先别发
            「哪种更省电？」
            先看第二个
            多余的一条
        """.trimIndent()
        assertEquals(listOf("先列成本", "收到，先别发", "哪种更省电？", "先看第二个"), chat.filteredSuggestions(raw))
        assertTrue(chat.filteredSuggestions("先列成本\n[NO_SUGGESTION]").isEmpty())
        assertTrue(chat.filteredSuggestions(chat.currentMessages.last().toText().replace("\n", " ")).isEmpty())
        assertTrue(chat.filteredSuggestions("测".repeat(161)).isEmpty())
    }

    @Test fun migratesOnlyShippedDefaults() {
        val old = """
            I will provide you with some chat content in the `<content>` block, including conversations between the User and the AI assistant.
            You need to act as the **User** to reply to the assistant, generating 3~5 appropriate and contextually relevant responses to the assistant.

            Rules:
            1. If the assistant explicitly offers choices or next actions, prefer copying those choices as suggestions.
            2. Reply directly with suggestions, do not add any formatting, and separate suggestions with newlines, no need to add markdown list formats.
            3. Use {locale} language.
            4. Ensure each suggestion is valid.
            5. Each suggestion should usually stay within 24 characters unless copying an explicit option from the assistant.
            6. Imitate the user's previous conversational style.
            7. Act as a User, not an Assistant!

            <content>
            {content}
            </content>
        """.trimIndent()
        assertEquals(DEFAULT_SUGGESTION_PROMPT, resolveSuggestionPrompt(old))
        assertTrue("[NO_SUGGESTION]" in DEFAULT_SUGGESTION_PROMPT)
        assertEquals("$old!", resolveSuggestionPrompt("$old!"))
    }
}

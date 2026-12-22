package app.amber.feature.ui.pages.chat

import app.amber.ai.core.MessageRole
import app.amber.core.model.Conversation
import app.amber.core.service.filteredSuggestions

internal fun Conversation.actionSuggestionTexts(): List<String> {
    if (chatSuggestions.isEmpty() || messageNodes.lastOrNull()?.currentMessage?.role != MessageRole.ASSISTANT) {
        return emptyList()
    }
    // Existing conversations may still contain suggestions from the previous prompt.
    return filteredSuggestions(chatSuggestions.joinToString("\n"))
}

package app.amber.core.ai.tools

// Unicode 17 Emoji and Emoji_Modifier_Base ranges (excluding keycap bases, regional
// indicators and skin tones). Keep validation identical on API 26 and the JVM.
private const val EmojiBase = "[©®‼⁉™ℹ↔-↙↩-↪⌚-⌛⌨⏏⏩-⏳⏸-⏺Ⓜ▪-▫▶◀◻-◾☀-☄☎☑☔-☕☘☝☠☢-☣☦☪☮-☯☸-☺♀♂♈-♓♟-♠♣♥-♦♨♻♾-♿⚒-⚗⚙⚛-⚜⚠-⚡⚧⚪-⚫⚰-⚱⚽-⚾⛄-⛅⛈⛎-⛏⛑⛓-⛔⛩-⛪⛰-⛵⛷-⛺⛽✂✅✈-✍✏✒✔✖✝✡✨✳-✴❄❇❌❎❓-❕❗❣-❤➕-➗➡➰➿⤴-⤵⬅-⬇⬛-⬜⭐⭕〰〽㊗㊙🀄🃏🅰-🅱🅾-🅿🆎🆑-🆚🈁-🈂🈚🈯🈲-🈺🉐-🉑🌀-🌡🌤-🎓🎖-🎗🎙-🎛🎞-🏰🏳-🏵🏷-🏺🐀-📽📿-🔽🕉-🕎🕐-🕧🕯-🕰🕳-🕺🖇🖊-🖍🖐🖕-🖖🖤-🖥🖨🖱-🖲🖼🗂-🗄🗑-🗓🗜-🗞🗡🗣🗨🗯🗳🗺-🙏🚀-🛅🛋-🛒🛕-🛘🛜-🛥🛩🛫-🛬🛰🛳-🛼🟠-🟫🟰🤌-🤺🤼-🥅🥇-🧿🩰-🩼🪀-🪊🪎-🫆🫈🫍-🫜🫟-🫪🫯-🫸]"
private const val ModifierBase = "[☝⛹✊-✍🎅🏂-🏄🏇🏊-🏌👂-👃👆-👐👦-👸👼💁-💃💅-💇💏💑💪🕴-🕵🕺🖐🖕-🖖🙅-🙇🙋-🙏🚣🚴-🚶🛀🛌🤌🤏🤘-🤟🤦🤰-🤹🤼-🤾🥷🦵-🦶🦸-🦹🦻🧍-🧏🧑-🧝🫃-🫅🫰-🫸]"
private const val Component = "(?:$ModifierBase[🏻-🏿]|$EmojiBase\uFE0F?)"
private val singleEmoji = Regex(
    "[0-9#*]\uFE0F?\u20E3|[🇦-🇿]{2}|" +
        "🏴[\\x{E0020}-\\x{E007E}]+\\x{E007F}|" +
        "$Component(?:\u200D$Component)*",
)

internal fun isAgentEmoji(value: String): Boolean = singleEmoji.matches(value)

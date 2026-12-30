package app.amber.ai.ui

import kotlinx.serialization.Serializable

@Serializable
data class ImageGenerationResult(
    val items: List<ImageGenerationItem>, // 一个item代表一个图片
)

@Serializable
data class ImageGenerationItem(
    val data: String,
    val mimeType: String,
)

@Serializable
enum class ImageAspectRatio(val ratio: String) {
    SQUARE("1:1"), LANDSCAPE("16:9"), PORTRAIT("9:16"),
    FOUR_THREE("4:3"), THREE_FOUR("3:4"), THREE_TWO("3:2"), TWO_THREE("2:3"),
    FOUR_FIVE("4:5"), FIVE_FOUR("5:4"), ULTRAWIDE("21:9");

    internal val width = ratio.substringBefore(':').toInt()
    internal val height = ratio.substringAfter(':').toInt()

    fun size(longEdge: Int): String {
        val scale = longEdge / maxOf(width, height)
        return "${width * scale}x${height * scale}"
    }

    companion object {
        fun parse(value: String?): ImageAspectRatio {
            val raw = value?.trim()?.lowercase().orEmpty()
            return when (raw) {
                "", "square" -> SQUARE
                "landscape", "horizontal", "wide" -> LANDSCAPE
                "portrait", "vertical", "tall" -> PORTRAIT
                else -> requireNotNull(entries.find { it.ratio == raw.replace('x', ':') }) { "Unsupported aspect_ratio: $raw" }
            }
        }
    }
}

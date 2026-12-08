package app.amber.feature.subagent

import kotlin.math.floor
import kotlin.random.Random

/**
 * Code-native 16×16 Dragon-Quest RPG pixel sprite library (24 characters),
 * unified naming priority, and independent lightweight RPG persona catalog.
 *
 * Sprite symbols: `@` ink, `#` body, `+` accent, `*` highlight, `.` transparent.
 */
object SubAgentPixelSpriteCatalog {
    enum class MotionPattern(
        val stepSequence: List<Int>,
        val tempoScale: Double,
    ) {
        HOP(listOf(0, 1, 2, 0), 1.0),
        BREATHE(listOf(0, 1, 1, 0), 1.2),
        FLOAT(listOf(0, 2, 0, 2), 1.35),
    }

    data class Palette(
        val hue: Double,
        val saturation: Double,
        val accentHue: Double,
        val accentSaturation: Double,
    )

    data class SpriteArt(
        val name: String,
        val motion: MotionPattern,
        val palette: Palette,
        val rows: List<String>,
    )

    const val GRID_SIZE = 16
    const val ANIMATION_STEP_COUNT = 4

    val arts: List<SpriteArt> = listOf(
        SpriteArt(
            name = "勇者",
            motion = MotionPattern.HOP,
            palette = Palette(0.60, 0.62, 0.12, 0.85),
            rows = listOf(
                "................", "....@@@@@@....@.", "...@++++++@..@*@", "..@++++++++@.@*@",
                "..@@@@@@@@@@.@*@", "..@********@.@*@", "..@*@@**@@*@.@*@", "..@*@@**@@*@.@*@",
                "..@+******+@@+++", "...@@#@@#@@.@+@.", "..@##@@@@##@@@@.", ".@#@######@#@...",
                ".@@@##++##@@@...", "...@######@.....", "...@##@@##@.....", "...@@@..@@@.....",
            ),
        ),
        SpriteArt(
            name = "魔王",
            motion = MotionPattern.BREATHE,
            palette = Palette(0.78, 0.55, 0.99, 0.80),
            rows = listOf(
                "@..............@", "@@............@@", ".@*@..@@@@..@*@.", ".@**@@####@@**@.",
                "..@@########@@..", ".@############@.", ".@#@@@####@@@#@.", ".@##@+@##@+@##@.",
                ".@############@.", "..@##@*@@*@##@..", "..@@@######@@@..", ".@++@@####@@++@.",
                "@+++@######@+++@", "@++@##@##@##@++@", "@++@##@..@##@++@", "@@@.@@@..@@@.@@@",
            ),
        ),
        SpriteArt(
            name = "鸟人",
            motion = MotionPattern.HOP,
            palette = Palette(0.55, 0.60, 0.08, 0.85),
            rows = listOf(
                "......@@@@......", ".....@#@@#@.....", "....@@#@@#@@....", "...@########@...",
                "..@##########@..", "..@#@*####*@#@..", "..@#@@#@@#@@#@..", "@@.@###@@###@.@@",
                "@#@.@##@@##@.@#@", "@##@@######@@##@", ".@##@######@##@.", "..@@@#****#@@@..",
                "....@#****#@....", ".....@####@.....", ".....@+@@+@.....", "....@++..++@....",
            ),
        ),
        SpriteArt(
            name = "猪头人",
            motion = MotionPattern.BREATHE,
            palette = Palette(0.95, 0.40, 0.97, 0.60),
            rows = listOf(
                "................", "..@@........@@..", ".@+#@@@@@@@@#+@.", ".@##@######@##@.",
                ".@############@.", "@##############@", "@##@*######*@##@", "@##@@######@@##@",
                "@+##@@@@@@@@##+@", "@###@+@++@+@###@", ".@##@@++++@@##@.", "..@*@@@@@@@@*@..",
                ".@@@########@@@.", "@##@########@##@", ".@@@#@@##@@#@@@.", "...@@@.@@.@@@...",
            ),
        ),
        SpriteArt(
            name = "巫师",
            motion = MotionPattern.FLOAT,
            palette = Palette(0.70, 0.60, 0.13, 0.85),
            rows = listOf(
                "........@@......", ".......@##@.....", "......@###@.....", ".....@##+#@.....",
                ".....@#+###@....", "....@#######@...", "..@@++++++++@@..", ".@@@@@@@@@@@@@@.",
                "...@*@****@*@...", "...@*@****@*@...", "...@**+**+**@...", "..@#@******@#@..",
                ".@##@@****@@##@.", ".@###@@**@@###@.", ".@############@.", ".@@@@@@@@@@@@@@.",
            ),
        ),
        SpriteArt(
            name = "骑士",
            motion = MotionPattern.BREATHE,
            palette = Palette(0.58, 0.18, 0.00, 0.80),
            rows = listOf(
                ".......@@.......", "......@++@......", ".....@++++@.....", "....@@@++@@@....",
                "...@#*####*#@...", "..@##########@..", "..@@@@@@@@@@@@..", "..@#@**@@**@#@..",
                "..@@@@@@@@@@@@..", "..@##########@..", "...@@######@@...", ".@##@@++++@@##@.",
                ".@##@+****+@##@.", "..@@@@+**+@@@@..", "...@##@@@@##@...", "...@@@....@@@...",
            ),
        ),
        SpriteArt(
            name = "骷髅",
            motion = MotionPattern.HOP,
            palette = Palette(0.12, 0.10, 0.50, 0.80),
            rows = listOf(
                "................", ".....@@@@@@.....", "...@@******@@...", "..@**********@..",
                "..@**********@..", "..@*@@@**@@@*@..", "..@*@+@**@+@*@..", "..@*@@@**@@@*@..",
                "...@@******@@...", "....@*@**@*@....", ".....@@@@@@.....", "...@@*@**@*@@...",
                "..@*@@****@@*@..", "...@@*@**@*@@...", "....@*@..@*@....", "....@@@..@@@....",
            ),
        ),
        SpriteArt(
            name = "史莱姆",
            motion = MotionPattern.BREATHE,
            palette = Palette(0.33, 0.62, 0.95, 0.55),
            rows = listOf(
                "................", ".......@@.......", "......@##@......", ".....@####@.....",
                "....@#*####@....", "...@#*######@...", "..@##########@..", ".@###@*##@*###@.",
                ".@###@@##@@###@.", "@##+###@@###+##@", "@######@@######@", "@##############@",
                "@##############@", ".@############@.", "..@@@@@@@@@@@@..", "................",
            ),
        ),
        SpriteArt(
            name = "蘑菇怪",
            motion = MotionPattern.BREATHE,
            palette = Palette(0.00, 0.72, 0.10, 0.25),
            rows = listOf(
                "................", ".....@@@@@@.....", "...@@##**##@@...", "..@#**####**#@..",
                ".@##**####**##@.", ".@######**####@.", "@###**##**##*##@", "@###**######*##@",
                "@@@@@@@@@@@@@@@@", "...@++++++++@...", "...@+@*++@*+@...", "...@+@@++@@+@...",
                "...@++++++++@...", "...@+++@@+++@...", "....@++++++@....", "...@@@@..@@@@...",
            ),
        ),
        SpriteArt(
            name = "外星人",
            motion = MotionPattern.FLOAT,
            palette = Palette(0.25, 0.55, 0.90, 0.70),
            rows = listOf(
                ".++..........++.", ".++@........@++.", "...@..@@@@..@...", "....@@####@@....",
                "...@########@...", "..@##########@..", ".@############@.", ".@#@@@####@@@#@.",
                ".@#@*@@##@@*@#@.", ".@#@@@@##@@@@#@.", "..@##########@..", "...@###@@###@...",
                "....@@####@@....", "....@######@....", "....@#@..@#@....", "....@@@..@@@....",
            ),
        ),
        SpriteArt(
            name = "龙",
            motion = MotionPattern.BREATHE,
            palette = Palette(0.42, 0.60, 0.12, 0.80),
            rows = listOf(
                "..@..........@..", ".@+@........@+@.", ".@+@.@@@@@@.@+@.", "..@+@######@+@..",
                "..@##########@..", ".@##@*####*@##@.", ".@##@@####@@##@.", ".@############@.",
                "..@#@######@#@..", "@..@@@@@@@@@@..@", "@@.@#++++++#@.@@", "@#@@#++++++#@@#@",
                "@##@#++++++#@##@", ".@@@########@@@.", "...@#@@##@@#@...", "...@@@.@@.@@@...",
            ),
        ),
        SpriteArt(
            name = "猫妖",
            motion = MotionPattern.HOP,
            palette = Palette(0.80, 0.30, 0.93, 0.55),
            rows = listOf(
                "..@..........@..", "..@@........@@..", "..@+@......@+@..", "..@++@@@@@@++@..",
                "..@##########@..", ".@############@.", ".@##@*####*@##@.", "@@##@@####@@##@@",
                ".@+####@@####+@.", "..@##########@..", "...@@######@@...", "..@#@######@#@..",
                "..@#@######@#@..", "..@##########@..", "..@#@@####@@#@..", "..@@@.@@@@.@@@..",
            ),
        ),
        SpriteArt(
            name = "狐狸",
            motion = MotionPattern.HOP,
            palette = Palette(0.07, 0.80, 0.10, 0.10),
            rows = listOf(
                ".@@........@@...", ".@+@......@+@...", ".@++@@@@@@++@...", ".@##########@...",
                "@############@..", "@##@*####@*##@..", "@##@@####@@##@..", ".@++++@@++++@...",
                "..@++++++++@....", "...@@####@@...@.", "..@########@.@#@", "..@##++++##@@##@",
                "..@##++++##@##@.", "..@########@#@..", "..@##@..@##@@...", "..@@@....@@@....",
            ),
        ),
        SpriteArt(
            name = "南瓜怪",
            motion = MotionPattern.BREATHE,
            palette = Palette(0.07, 0.85, 0.15, 0.85),
            rows = listOf(
                "................", ".......@@@......", "......@#@.......", "....@@@@@@@@....",
                "..@@###@@###@@..", ".@###@####@###@.", "@###@######@###@", "@##@+@####@+@##@",
                "@#@+++@##@+++@#@", "@###@######@###@", "@##@++++++++@##@", "@##@+@++++@+@##@",
                "@###@#@##@#@###@", ".@###@####@###@.", "..@@@@@@@@@@@@..", "................",
            ),
        ),
        SpriteArt(
            name = "独眼巨人",
            motion = MotionPattern.BREATHE,
            palette = Palette(0.08, 0.40, 0.55, 0.70),
            rows = listOf(
                "................", ".......@@.......", "......@++@......", "....@@@@@@@@....",
                "...@########@...", "..@###@@@@###@..", "..@##@****@##@..", "..@##@*@@*@##@..",
                "..@###@@@@###@..", "..@##########@..", "..@###@@@@###@..", ".@@@########@@@.",
                "@##@########@##@", ".@@@########@@@.", "...@##@@@@##@...", "...@@@....@@@...",
            ),
        ),
        SpriteArt(
            name = "机器人",
            motion = MotionPattern.FLOAT,
            palette = Palette(0.52, 0.30, 0.00, 0.75),
            rows = listOf(
                ".......@@.......", ".......++.......", ".......@@.......", "..@@@@@@@@@@@@..",
                "..@##########@..", "..@#@@@@@@@@#@..", "..@#@*+@@+*@#@..", "..@#@@@@@@@@#@..",
                "..@##########@..", "..@@@@@@@@@@@@..", "....@######@....", ".@@@@+####+@@@@.",
                "@##@########@##@", ".@@@#@@##@@#@@@.", "...@#@....@#@...", "...@@@....@@@...",
            ),
        ),
        SpriteArt(
            name = "树精",
            motion = MotionPattern.BREATHE,
            palette = Palette(0.30, 0.55, 0.08, 0.50),
            rows = listOf(
                "....@@@@@@@@....", "..@@########@@..", ".@###*####*###@.", "@#####*##*#####@",
                "@##############@", ".@@@@@@@@@@@@@@.", "..@++++@@++++@..", "..@+@*++++*@+@..",
                "..@+@@++++@@+@..", "..@+++@++@+++@..", "@.@++++@@++++@.@", "@@@++++++++++@@@",
                "..@++@++++@++@..", "..@++++++++++@..", ".@+@@+@@@@+@@+@.", ".@@..@@..@@..@@.",
            ),
        ),
        SpriteArt(
            name = "幽灵",
            motion = MotionPattern.FLOAT,
            palette = Palette(0.66, 0.12, 0.95, 0.55),
            rows = listOf(
                "................", ".....@@@@@@.....", "...@@******@@...", "..@**********@..",
                "..@**********@..", "..@**@@**@@**@..", "..@**@@**@@**@..", "@@@*+**@@**+*@@@",
                "@**@***@@***@**@", ".@@@********@@@.", "...@********@...", "...@********@...",
                "...@********@...", "...@**@**@**@...", "...@@.@@.@@.@...", "................",
            ),
        ),
        SpriteArt(
            name = "石头人",
            motion = MotionPattern.BREATHE,
            palette = Palette(0.10, 0.12, 0.30, 0.55),
            rows = listOf(
                "................", "...@@@@@@@@@@...", "..@##########@..", "..@#+@####@+#@..",
                "..@#@*####*@#@..", "..@##########@..", "@@@@@@@@@@@@@@@@", "@###@######@###@",
                "@#+#@######@#+#@", "@###@######@###@", "@@@@#@####@#@@@@", "...@#@####@#@...",
                "...@########@...", "..@@@@@##@@@@@..", "..@###@..@###@..", "..@@@@@..@@@@@..",
            ),
        ),
        SpriteArt(
            name = "章鱼",
            motion = MotionPattern.FLOAT,
            palette = Palette(0.92, 0.55, 0.60, 0.40),
            rows = listOf(
                "................", ".....@@@@@@.....", "...@@######@@...", "..@##*####*##@..",
                "..@#*######*#@..", "..@##########@..", "..@#@*####*@#@..", "..@#@@####@@#@..",
                "..@+########+@..", "...@########@...", "..@#@##@@##@#@..", ".@#@@#@##@#@@#@.",
                "@#@.@#@##@#@.@#@", "@#@.@#@..@#@.@#@", ".@#@.@@..@@.@#@.", "..@..........@..",
            ),
        ),
        SpriteArt(
            name = "精灵",
            motion = MotionPattern.HOP,
            palette = Palette(0.35, 0.40, 0.14, 0.80),
            rows = listOf(
                "......@@@@......", ".....@++++@.....", "....@++++++@....", "...@++++++++@...",
                "@@@++++++++++@@@", "@*@**********@*@", ".@@*@@****@@*@@.", "..@*@@****@@*@..",
                "..@+********+@..", "...@@*@@@@*@@...", "...@########@...", "..@*@######@*@..",
                "..@@@######@@@..", "....@#@@@@#@....", "....@#@..@#@....", "....@@@..@@@....",
            ),
        ),
        SpriteArt(
            name = "忍者",
            motion = MotionPattern.HOP,
            palette = Palette(0.65, 0.35, 0.00, 0.80),
            rows = listOf(
                "................", ".....@@@@@@.....", "...@@######@@...", "..@##########@..",
                "..@++++++++++@@@", "..@@@@@@@@@@@@+@", "..@#*****@**#@.+", "..@#@****@@*#@..",
                "..@@@@@@@@@@@@..", "..@##########@..", "...@@######@@...", "..@##@@##@@##@..",
                ".@##@######@##@.", "..@@@##++##@@@..", "...@##@..@##@...", "...@@@....@@@...",
            ),
        ),
        SpriteArt(
            name = "天使",
            motion = MotionPattern.FLOAT,
            palette = Palette(0.13, 0.15, 0.14, 0.85),
            rows = listOf(
                ".....@@@@@@.....", "....@+....+@....", ".....@@@@@@.....", "......@@@@......",
                ".@@..@****@..@@.", "@**@@******@@**@", "@***@*@**@*@***@", "@****@@**@@****@",
                ".@***+****+***@.", "..@@**@@@@**@@..", "..@*@******@*@..", ".@**@******@**@.",
                "..@@@******@@@..", "....@******@....", "....@*@@@@*@....", "....@@@..@@@....",
            ),
        ),
        SpriteArt(
            name = "蝙蝠",
            motion = MotionPattern.FLOAT,
            palette = Palette(0.75, 0.35, 0.00, 0.85),
            rows = listOf(
                "................", "...@........@...", "...@@......@@...", "...@#@@@@@@#@...",
                "...@########@...", "@..@#@*##*@#@..@", "@@.@#@@##@@#@.@@", "@#@@###**###@@#@",
                "@##@@######@@##@", "@###@######@###@", "@#@#@######@#@#@", "@@.@@######@@.@@",
                "@...@@####@@...@", ".....@####@.....", "......@@@@......", "................",
            ),
        ),
    )

    val spriteCount: Int = arts.size
    val spriteNames: List<String> = arts.map { it.name }

    private val indexByName: Map<String, Int> = spriteNames.withIndex().associate { (index, name) -> name to index }
    private val namesByLengthDescending: List<Pair<String, Int>> = spriteNames
        .mapIndexed { index, name -> name to index }
        .sortedByDescending { it.first.length }
    private val knownIdentityPrefixes = listOf("dq:", "dynamic:", "role:", "reference:", "call:")
    private val trailingSequenceRegex = Regex("""(?:[_\-\s#]+)\d+$""")

    fun seed(identity: String): ULong {
        var hash = 14695981039346656037UL
        for (byte in identity.encodeToByteArray()) {
            hash = (hash xor byte.toUByte().toULong()) * 1099511628211UL
        }
        return hash
    }

    /** Exact lookup by DQ RPG sprite name (accepts `"魔王"`, `"@魔王"`, `"dq:魔王"`, `"dynamic:魔王"`, `"/root/魔王"`). */
    fun spriteIndexForName(name: String?): Int? {
        val token = cleanFallbackDisplayName(normalizedNameToken(name ?: return null))
        if (token.isEmpty()) return null
        return indexByName[token]
    }

    fun spriteIndex(identity: String): Int {
        spriteIndexForName(identity)?.let { return it }
        val trimmed = identity.trim()
        if (trimmed.lowercase().startsWith("dq:")) {
            val body = trimmed.drop(3)
            val head = body.split('|', ':', '/').firstOrNull().orEmpty().trim()
            indexByName[head]?.let { return it }
        }
        for ((name, index) in namesByLengthDescending) {
            if (trimmed.contains(name)) return index
        }
        val hash = seed(identity)
        val mixed = hash xor (hash shr 8) xor (hash shr 16) xor (hash shr 24) xor
            (hash shr 32) xor (hash shr 40) xor (hash shr 48) xor (hash shr 56)
        return (mixed % spriteCount.toULong()).toInt()
    }

    fun spriteName(identity: String): String = spriteNames[spriteIndex(identity)]

    /** Picks a random Dragon-Quest RPG nickname, avoiding [excluding] within the same parent/active set. */
    fun pickRandomNickname(
        excluding: Set<String> = emptySet(),
        random: Random = Random.Default,
    ): String {
        val normalizedExcluded = excluding.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val available = spriteNames.filterNot { it in normalizedExcluded }.ifEmpty { spriteNames }
        return available[random.nextInt(available.size)]
    }

    /**
     * Strips auto-generated trailing sequence suffixes such as `_2`, `-3`, ` 2`, `#4`
     * when falling back to an English/slug display name, preserving the core stem.
     */
    fun cleanFallbackDisplayName(raw: String): String {
        var working = raw.trim()
            .split('/', '\\')
            .lastOrNull()
            .orEmpty()
            .trim()
            .trim('@')
            .trim()
        if (working.isEmpty()) return ""
        while (true) {
            val match = trailingSequenceRegex.find(working) ?: break
            val candidate = working.substring(0, match.range.first).trim()
            if (candidate.isEmpty()) break
            working = candidate
        }
        return working
    }

    fun frameIntervalMs(identity: String): Long {
        val baseSec = 0.36 + ((seed(identity) shr 4) % 5UL).toDouble() * 0.05
        val tempo = arts[spriteIndex(identity)].motion.tempoScale
        return (baseSec * tempo * 1000.0).toLong().coerceAtLeast(180L)
    }

    fun animationPhase(identity: String): Int =
        ((seed(identity) shr 12) % ANIMATION_STEP_COUNT.toULong()).toInt()

    fun hueDrift(identity: String): Double =
        (((seed(identity) shr 20) % 61UL).toInt() - 30) / 1000.0

    fun wrappedHue(hue: Double): Double = hue - floor(hue)

    private fun normalizedNameToken(raw: String): String {
        var token = raw.trim()
        val lower = token.lowercase()
        for (prefix in knownIdentityPrefixes) {
            if (lower.startsWith(prefix)) {
                token = token.drop(prefix.length)
                break
            }
        }
        token = token.split('/', '\\').lastOrNull().orEmpty()
        return token.trim().trim('@').trim()
    }
}

data class SubAgentResolvedIdentity(
    val displayName: String,
    val avatarIdentity: String,
    val debugIdentifier: String?,
)

/**
 * Unified display-name priority across dispatch card, activity dock, and return capsule:
 * 1) Explicit DQ RPG nickname (e.g. "魔王", "勇者", "史莱姆") -> 100% sprite-name aligned.
 * 2) Explicit meaningful Chinese role name (e.g. "来源核查") -> preserved with random sprite.
 * 3) English/slug identifier (e.g. `explorer_2`) or empty/generic -> mapped to its DQ sprite name,
 *    stripping trailing numbers and demoting raw English identifiers to [SubAgentResolvedIdentity.debugIdentifier].
 */
object SubAgentPixelNaming {
    private val genericNames = setOf(
        "子代理", "主代理", "助手", "帮手", "小帮手", "代理", "任务",
        "subagent", "agent", "assistant", "worker", "helper",
    )

    fun resolve(
        nickname: String? = null,
        roleName: String? = null,
        rawIdentifier: String? = null,
        fallbackIdentity: String,
    ): SubAgentResolvedIdentity {
        val trimmedIdentity = fallbackIdentity.trim()
        val rawToken = listOfNotNull(
            extractedPathTail(rawIdentifier),
            extractedPathTail(roleName),
            extractedPathTail(nickname),
        ).firstOrNull()

        // 1. Explicit Dragon-Quest RPG nickname -> figure & name 100% aligned.
        for (candidate in listOf(nickname, roleName, rawIdentifier)) {
            val idx = SubAgentPixelSpriteCatalog.spriteIndexForName(candidate) ?: continue
            val dqName = SubAgentPixelSpriteCatalog.spriteNames[idx]
            val alignedIdentity = when {
                trimmedIdentity.isNotEmpty() &&
                    SubAgentPixelSpriteCatalog.spriteIndex(trimmedIdentity) == idx -> trimmedIdentity
                trimmedIdentity.isNotEmpty() -> "dq:$dqName|$trimmedIdentity"
                else -> "dq:$dqName"
            }
            return SubAgentResolvedIdentity(
                displayName = dqName,
                avatarIdentity = alignedIdentity,
                debugIdentifier = diagnosticIdentifier(rawToken, excluding = dqName),
            )
        }

        // 2. Explicit meaningful Chinese role name (keeps random sprite freedom).
        for (candidate in listOf(nickname, roleName)) {
            if (candidate == null) continue
            val cleaned = SubAgentPixelSpriteCatalog.cleanFallbackDisplayName(candidate)
            if (isMeaningfulChineseName(cleaned)) {
                val effectiveIdentity = trimmedIdentity.ifEmpty { "dynamic:$cleaned" }
                return SubAgentResolvedIdentity(
                    displayName = cleaned,
                    avatarIdentity = effectiveIdentity,
                    debugIdentifier = diagnosticIdentifier(rawToken, excluding = cleaned),
                )
            }
        }

        // 3. English/slug or generic/empty -> DQ sprite name matching its avatar.
        val effectiveIdentity = when {
            trimmedIdentity.isNotEmpty() -> trimmedIdentity
            !rawToken.isNullOrEmpty() -> "dynamic:${rawToken.lowercase()}"
            else -> "dynamic:subagent"
        }
        val dqName = SubAgentPixelSpriteCatalog.spriteName(effectiveIdentity)
        return SubAgentResolvedIdentity(
            displayName = dqName,
            avatarIdentity = effectiveIdentity,
            debugIdentifier = diagnosticIdentifier(rawToken, excluding = dqName),
        )
    }

    fun isMeaningfulChineseName(candidate: String): Boolean {
        val trimmed = candidate.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.lowercase() in genericNames) return false
        return trimmed.any { ch ->
            val code = ch.code
            code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF || code in 0xF900..0xFAFF
        }
    }

    private fun extractedPathTail(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val tail = trimmed.split('/', '\\').lastOrNull().orEmpty().trim().trim('@').trim()
        return tail.ifEmpty { null }
    }

    private fun diagnosticIdentifier(rawToken: String?, excluding: String): String? {
        if (rawToken.isNullOrEmpty()) return null
        val cleaned = SubAgentPixelSpriteCatalog.cleanFallbackDisplayName(rawToken)
        if (rawToken == excluding || cleaned == excluding || rawToken.lowercase() in genericNames) {
            return null
        }
        return rawToken
    }
}

/**
 * Independent, restrained RPG persona flavors for all 24 Dragon-Quest pixel helpers.
 * Sub-agents NEVER inherit the main agent's intimate `AgentSoul` persona; each helper
 * adopts a lightweight flavor matching its sprite under the joint command of the user
 * and the main agent.
 */
object SubAgentPixelPersonaCatalog {
    val flavorsBySpriteName: Map<String, String> = linkedMapOf(
        "勇者" to "热血爽朗、直击重点，带着冒险小队领队的利落干劲汇报进展。",
        "魔王" to "略带傲娇霸气但严守指令，言辞干脆笃定，重效率与硬核结论。",
        "鸟人" to "轻盈敏锐、视野开阔，擅长居高临下快速梳理全局脉络。",
        "猪头人" to "实在坦率、皮实肯干，不绕弯子，把干货和坑位实打实摊开。",
        "巫师" to "沉稳条理、思虑缜密，善用清晰结构归纳因果与关键依据。",
        "骑士" to "忠恳严谨、守诺可靠，重核实与边界，汇报条分缕析。",
        "骷髅" to "带一点克制冷幽默、干练精简，去冗留精，直给核心事实。",
        "史莱姆" to "软萌勤快、灵活百搭，语气轻快友善但不失条理与准确。",
        "蘑菇怪" to "细心耐性、慢工出细活，擅长在细节角落里挖出容易遗漏的线索。",
        "外星人" to "好奇客观、视角新奇，习惯用冷静理性的外部观察提炼规律。",
        "龙" to "沉厚威严、格局稳健，语气从容有分量，直指本质与关键取舍。",
        "猫妖" to "机灵敏锐、灵巧跳脱，嗅觉准、出手快，三言两语点中要害。",
        "狐狸" to "聪慧机变、洞察细腻，善于发现隐藏关联并给出巧思建议。",
        "南瓜怪" to "俏皮明快、活力清爽，汇报生动清晰、不拖泥带水。",
        "独眼巨人" to "专注盯紧单一目标、实诚有力，认准要点一查到底。",
        "机器人" to "冷静精准、零废话，按数据与事实结构化输出执行结果。",
        "树精" to "温和稳重、耐心周全，条理柔和舒缓，照顾上下文连贯性。",
        "幽灵" to "轻快悄然、神出鬼没但办事靠谱，摸清情报后利落回传。",
        "石头人" to "憨厚扎实、稳如磐石，一步一印核对事实，结论经得起检验。",
        "章鱼" to "多线并进、手脚利落，善于同时理顺多头信息并规整汇总。",
        "精灵" to "清雅细致、审慎敏锐，注重措辞清透与细节准确性。",
        "忍者" to "极简直给、隐秘迅捷，省去多余铺垫，直呈关键发现与结论。",
        "天使" to "温和细致、体贴清晰，表达有序安稳，把复杂情况讲得明白。",
        "蝙蝠" to "敏锐果断如夜间雷达，擅长在繁杂信息中迅速捕捉关键信号。",
    )

    const val FALLBACK_FLAVOR = "干练务实、条理清晰，专注按指令核查并简洁交付结果。"

    fun flavor(nickname: String?): String {
        val trimmed = nickname?.trim().orEmpty()
        return flavorsBySpriteName[trimmed] ?: FALLBACK_FLAVOR
    }

    fun personaPrompt(
        nickname: String?,
        mainAgentName: String? = null,
    ): String {
        val resolvedNickname = nickname?.trim()?.takeIf { it.isNotEmpty() } ?: "像素帮手"
        val trimmedMain = mainAgentName?.trim().orEmpty()
        val commanderLabel = if (trimmedMain.isEmpty()) "主代理" else "主代理「$trimmedMain」"
        val flavorText = flavor(resolvedNickname)
        return """
            【像素小分队独立身份与统领层级】
            - 你是像素小分队成员「$resolvedNickname」，受用户与$commanderLabel 共同统领调遣。
            - 专属风格：$flavorText
            - 边界要求：只用自身形象的简练风格完成任务并向用户和$commanderLabel 汇报，绝不继承或模仿主代理的亲密人设口吻，也绝不使用「宝宝」等亲密昵称；保持克制自然，如实准确交付结果永远第一。
        """.trimIndent().replace("$commanderLabel 共同", "${commanderLabel}共同")
            .replace("$commanderLabel 汇报", "${commanderLabel}汇报")
    }
}

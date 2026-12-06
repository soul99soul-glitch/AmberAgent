package app.amber.feature.ui.adaptive

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import java.io.Serializable

/**
 * Unified right-side companion stage state machine for foldable / wide-screen Personal Agent.
 *
 * Pure Kotlin state transitions (directly testable on JVM without Android/Robolectric):
 * - Mutually exclusive stage content: `PERSONA | TASKS | NOTES | ARTIFACTS | RECAP | RUN | null`
 * - Restraint rule: background agent events NEVER auto-open the stage; when closed they only
 *   increment [unseenCount] / [unseenTarget] to light up the right-edge 2x28dp Amber Seam.
 * - Expanded-only (`widthDp >= 920`) pin persistence (`persona:<tab> | tasks | notes | artifacts | 0`).
 * - Lossless fold/unfold migration across `SHEET <-> OVERLAY <-> INLINE`, silently collapsing
 *   pin-only or `PERSONA` stages when folding back to narrow compact phone screens.
 */
enum class StageContentKind(val wireName: String) {
    PERSONA("persona"),
    TASKS("tasks"),
    NOTES("notes"),
    ARTIFACTS("artifacts"),
    RECAP("recap"),
    RUN("run"),
    ;

    val isPinnable: Boolean
        get() = this == PERSONA || this == TASKS || this == NOTES || this == ARTIFACTS
}

enum class PersonaStageTab(
    val wireName: String,
    val isDurable: Boolean = true,
) {
    TASKS("tasks"),
    NOTES("notes"),
    ARTIFACTS("artifacts"),
    VIRTUAL_SCREEN("virtual_screen", isDurable = false),
    ;

    companion object {
        fun fromWire(raw: String): PersonaStageTab? = entries.firstOrNull { it.wireName == raw }
    }
}

enum class StageArtifactSubKind {
    SHELF,
    DETAIL,
}

enum class StageRunSubKind {
    NONE,
    SANDBOX,
}

enum class StageBottomTab {
    CHAT,
    TASKS,
    CENTER,
}

@Immutable
data class StageMigrationSnapshot(
    val bottomTab: StageBottomTab = StageBottomTab.CHAT,
    val shelfOpen: Boolean = false,
    val recapOpen: Boolean = false,
    val sandboxOpen: Boolean = false,
    val workspaceOpen: Boolean = false,
)

@Immutable
data class StageMigrationResult(
    val nextBottomTab: StageBottomTab? = null,
    val clearPinOnlyOverlays: Boolean = false,
    val openedStage: StageContentKind? = null,
    val keepShelfOpen: Boolean = false,
    val keepRecapOpen: Boolean = false,
    val keepSandboxOpen: Boolean = false,
    val keepWorkspaceOpen: Boolean = false,
)

@Immutable
data class ChatStageState(
    val content: StageContentKind? = null,
    val openedByUser: Boolean = false,
    val pinnedOnExpanded: Boolean = false,
    val pinnedKind: StageContentKind = StageContentKind.TASKS,
    val personaTab: PersonaStageTab = PersonaStageTab.TASKS,
    val lastDurablePersonaTab: PersonaStageTab = PersonaStageTab.TASKS,
    val autoOpenedForVirtualScreen: Boolean = false,
    val lastAutoAttachedVirtualRunId: String? = null,
    val unseenCount: Int = 0,
    val unseenTarget: StageContentKind = StageContentKind.ARTIFACTS,
    val artifactSubKind: StageArtifactSubKind = StageArtifactSubKind.SHELF,
    val runSubKind: StageRunSubKind = StageRunSubKind.NONE,
    val lastStageMode: StageMode = StageMode.SHEET,
    val pinHydrated: Boolean = false,
    val drawerOpen: Boolean = false,
) : Serializable {
    val isOpen: Boolean get() = content != null

    val isArtifactShelfVisible: Boolean
        get() = (content == StageContentKind.ARTIFACTS ||
            (content == StageContentKind.PERSONA && personaTab == PersonaStageTab.ARTIFACTS)) &&
            artifactSubKind == StageArtifactSubKind.SHELF

    val canNavigateBackToArtifactShelf: Boolean
        get() = (content == StageContentKind.ARTIFACTS ||
            (content == StageContentKind.PERSONA && personaTab == PersonaStageTab.ARTIFACTS)) &&
            artifactSubKind == StageArtifactSubKind.DETAIL

    private fun resolvedDurablePersonaTab(): PersonaStageTab =
        if (personaTab.isDurable) personaTab else if (lastDurablePersonaTab.isDurable) lastDurablePersonaTab else PersonaStageTab.TASKS

    fun open(
        kind: StageContentKind,
        byUser: Boolean = true,
        stageMode: StageMode = lastStageMode,
    ): ChatStageState {
        val nextPinnedKind = if (pinnedOnExpanded && kind.isPinnable) kind else pinnedKind
        val safePersonaTab = if (kind == StageContentKind.PERSONA && !personaTab.isDurable) {
            resolvedDurablePersonaTab()
        } else {
            personaTab
        }
        return copy(
            content = kind,
            openedByUser = byUser,
            pinnedKind = nextPinnedKind,
            personaTab = safePersonaTab,
            lastDurablePersonaTab = if (safePersonaTab.isDurable) safePersonaTab else resolvedDurablePersonaTab(),
            autoOpenedForVirtualScreen = false,
            unseenCount = if (byUser) 0 else unseenCount,
            artifactSubKind = if (kind == StageContentKind.ARTIFACTS || (kind == StageContentKind.PERSONA && safePersonaTab == PersonaStageTab.ARTIFACTS)) {
                artifactSubKind
            } else {
                StageArtifactSubKind.SHELF
            },
            runSubKind = if (kind == StageContentKind.RUN) runSubKind else StageRunSubKind.NONE,
            drawerOpen = if (stageMode == StageMode.OVERLAY) false else drawerOpen,
        )
    }

    fun openPersona(
        tab: PersonaStageTab? = null,
        byUser: Boolean = true,
        stageMode: StageMode = lastStageMode,
    ): ChatStageState {
        val durable = resolvedDurablePersonaTab()
        val resolvedTab = when {
            tab != null -> tab
            personaTab.isDurable -> personaTab
            else -> durable
        }
        val nextArtifactSub = if (resolvedTab == PersonaStageTab.ARTIFACTS) {
            StageArtifactSubKind.SHELF
        } else {
            artifactSubKind
        }
        val nextPinnedKind = if (pinnedOnExpanded) StageContentKind.PERSONA else pinnedKind
        return copy(
            content = StageContentKind.PERSONA,
            openedByUser = byUser,
            pinnedKind = nextPinnedKind,
            personaTab = resolvedTab,
            lastDurablePersonaTab = if (resolvedTab.isDurable) resolvedTab else durable,
            autoOpenedForVirtualScreen = false,
            unseenCount = if (byUser) 0 else unseenCount,
            artifactSubKind = nextArtifactSub,
            runSubKind = StageRunSubKind.NONE,
            drawerOpen = if (stageMode == StageMode.OVERLAY) false else drawerOpen,
        )
    }

    fun selectPersonaTab(tab: PersonaStageTab): ChatStageState = copy(
        personaTab = tab,
        lastDurablePersonaTab = if (tab.isDurable) tab else resolvedDurablePersonaTab(),
        autoOpenedForVirtualScreen = false,
        artifactSubKind = StageArtifactSubKind.SHELF,
        openedByUser = true,
        unseenCount = 0,
    )

    fun openArtifact(
        subKind: StageArtifactSubKind = StageArtifactSubKind.SHELF,
        byUser: Boolean = true,
        stageMode: StageMode = lastStageMode,
    ): ChatStageState {
        if (content == StageContentKind.PERSONA && personaTab == PersonaStageTab.ARTIFACTS) {
            return copy(
                artifactSubKind = subKind,
                openedByUser = byUser,
                autoOpenedForVirtualScreen = false,
                unseenCount = if (byUser) 0 else unseenCount,
                drawerOpen = if (stageMode == StageMode.OVERLAY) false else drawerOpen,
            )
        }
        return copy(artifactSubKind = subKind, autoOpenedForVirtualScreen = false)
            .open(StageContentKind.ARTIFACTS, byUser = byUser, stageMode = stageMode)
    }

    fun backToArtifactShelf(): ChatStageState = copy(
        artifactSubKind = StageArtifactSubKind.SHELF,
    )

    fun openRun(
        subKind: StageRunSubKind = StageRunSubKind.SANDBOX,
        byUser: Boolean = true,
        stageMode: StageMode = lastStageMode,
    ): ChatStageState = copy(runSubKind = subKind, autoOpenedForVirtualScreen = false)
        .open(StageContentKind.RUN, byUser = byUser, stageMode = stageMode)

    fun close(): ChatStageState {
        val durable = resolvedDurablePersonaTab()
        return copy(
            content = null,
            openedByUser = false,
            personaTab = durable,
            lastDurablePersonaTab = durable,
            autoOpenedForVirtualScreen = false,
            artifactSubKind = StageArtifactSubKind.SHELF,
            runSubKind = StageRunSubKind.NONE,
        )
    }

    /**
     * Attaches a docked wide-screen virtual display run into the Persona 4th tab.
     * - Only opens or switches tab when closed or already on `PERSONA` (never hijacks `RECAP`/`RUN`/etc.).
     * - Deduplicates by [runId] so manual tab switches during the same run are respected.
     */
    fun attachVirtualScreen(
        runId: String,
        stageMode: StageMode = lastStageMode,
    ): ChatStageState {
        val cleanRunId = runId.trim()
        if (cleanRunId.isEmpty() || lastAutoAttachedVirtualRunId == cleanRunId) return this
        val durable = resolvedDurablePersonaTab()
        val canAttach = !isOpen || content == StageContentKind.PERSONA
        if (!canAttach) {
            return copy(
                lastDurablePersonaTab = durable,
                lastAutoAttachedVirtualRunId = cleanRunId,
            )
        }
        return copy(
            content = StageContentKind.PERSONA,
            personaTab = PersonaStageTab.VIRTUAL_SCREEN,
            lastDurablePersonaTab = durable,
            autoOpenedForVirtualScreen = if (!isOpen) true else autoOpenedForVirtualScreen,
            openedByUser = if (!isOpen) false else openedByUser,
            lastAutoAttachedVirtualRunId = cleanRunId,
            artifactSubKind = StageArtifactSubKind.SHELF,
            runSubKind = StageRunSubKind.NONE,
            drawerOpen = if (stageMode == StageMode.OVERLAY) false else drawerOpen,
        )
    }

    /**
     * Detaches the virtual display tab once the docked wide-screen run ends or leaves wide docked mode.
     * Restores [lastDurablePersonaTab] and collapses the sidebar only if it was auto-opened for the
     * virtual screen and is not pinned on expanded.
     */
    fun detachVirtualScreen(): ChatStageState {
        val durable = resolvedDurablePersonaTab()
        val restoredTab = if (personaTab == PersonaStageTab.VIRTUAL_SCREEN) durable else personaTab
        if (autoOpenedForVirtualScreen && !pinnedOnExpanded) {
            return copy(
                personaTab = restoredTab,
                lastDurablePersonaTab = durable,
                lastAutoAttachedVirtualRunId = null,
            ).close()
        }
        return copy(
            personaTab = restoredTab,
            lastDurablePersonaTab = durable,
            autoOpenedForVirtualScreen = false,
            lastAutoAttachedVirtualRunId = null,
        )
    }

    /**
     * Opens the left workspace drawer. In [StageMode.OVERLAY] (`medium`), the left drawer
     * and the right overlay stage are strictly mutually exclusive.
     */
    fun openDrawer(stageMode: StageMode = lastStageMode): ChatStageState {
        val base = if (stageMode == StageMode.OVERLAY && isOpen) close() else this
        return base.copy(drawerOpen = true)
    }

    fun closeDrawer(): ChatStageState = copy(drawerOpen = false)

    /**
     * Restraint rule: background events never auto-open the stage; when closed they only
     * accumulate on the right-edge Amber Seam.
     */
    fun markUnseen(kind: StageContentKind, countDelta: Int = 1): ChatStageState {
        if (countDelta <= 0 || isOpen) return this
        return copy(
            unseenTarget = kind,
            unseenCount = unseenCount + countDelta,
        )
    }

    fun clearUnseen(): ChatStageState = copy(unseenCount = 0)

    fun openFromSeam(stageMode: StageMode = lastStageMode): ChatStageState {
        val target = unseenTarget
        return clearUnseen().open(target, byUser = true, stageMode = stageMode)
    }

    fun serializePinPreference(): String {
        if (!pinnedOnExpanded) return "0"
        return when (pinnedKind) {
            StageContentKind.PERSONA -> "persona:${resolvedDurablePersonaTab().wireName}"
            StageContentKind.TASKS,
            StageContentKind.NOTES,
            StageContentKind.ARTIFACTS,
            -> pinnedKind.wireName
            else -> "1"
        }
    }

    fun hydratePinned(rawValue: String?, currentMode: StageMode): Pair<ChatStageState, Boolean> {
        if (pinHydrated) return this to false
        val clean = rawValue?.trim().orEmpty()
        var pinned = false
        var resolvedKind = pinnedKind
        var resolvedPersonaTab = resolvedDurablePersonaTab()

        when {
            clean == "1" || clean == "true" -> {
                pinned = true
                resolvedKind = StageContentKind.TASKS
            }
            clean == "persona" -> {
                pinned = true
                resolvedKind = StageContentKind.PERSONA
            }
            clean.startsWith("persona:") -> {
                pinned = true
                resolvedKind = StageContentKind.PERSONA
                val parsed = PersonaStageTab.fromWire(clean.removePrefix("persona:"))?.takeIf { it.isDurable }
                if (parsed != null && content != StageContentKind.PERSONA) {
                    resolvedPersonaTab = parsed
                }
            }
            clean == "tasks" -> {
                pinned = true
                resolvedKind = StageContentKind.TASKS
            }
            clean == "notes" -> {
                pinned = true
                resolvedKind = StageContentKind.NOTES
            }
            clean == "artifacts" -> {
                pinned = true
                resolvedKind = StageContentKind.ARTIFACTS
            }
        }

        val hydrated = copy(
            pinHydrated = true,
            pinnedOnExpanded = pinned,
            pinnedKind = resolvedKind,
            personaTab = if (personaTab.isDurable) resolvedPersonaTab else personaTab,
            lastDurablePersonaTab = resolvedPersonaTab,
            lastStageMode = currentMode,
        )
        if (pinned && currentMode == StageMode.INLINE && !hydrated.isOpen) {
            return hydrated.open(resolvedKind, byUser = false, stageMode = currentMode) to true
        }
        return hydrated to false
    }

    fun togglePinnedOnExpanded(): ChatStageState {
        val nextPinned = !pinnedOnExpanded
        val nextKind = if (nextPinned && content != null && content.isPinnable) content else pinnedKind
        return copy(
            pinHydrated = true,
            pinnedOnExpanded = nextPinned,
            pinnedKind = nextKind,
        )
    }

    fun rememberPinnedContent(): ChatStageState {
        if (!pinnedOnExpanded || content == null || !content.isPinnable) return this
        return copy(pinnedKind = content)
    }

    /**
     * Reconciles stage/sheet continuity across fold/unfold transitions (`SHEET <-> OVERLAY <-> INLINE`).
     */
    fun reconcileTransition(
        nextMode: StageMode,
        snapshot: StageMigrationSnapshot,
    ): Pair<ChatStageState, StageMigrationResult> {
        val prevMode = lastStageMode
        val tracked = copy(lastStageMode = nextMode)

        if (prevMode == nextMode) {
            return tracked to StageMigrationResult()
        }

        // 1. Folding back to compact phone (SHEET):
        //    User-opened Tasks/Notes/Artifacts/Recap/Run migrate losslessly to mobile overlays;
        //    pin-only stages and PERSONA stage collapse silently so no surprise modal covers the outer screen.
        if (nextMode == StageMode.SHEET) {
            if (tracked.drawerOpen) {
                return tracked.closeDrawer().close() to StageMigrationResult(
                    nextBottomTab = StageBottomTab.CHAT,
                    keepWorkspaceOpen = true,
                )
            }
            val activeKind = tracked.content ?: return tracked to StageMigrationResult(nextBottomTab = StageBottomTab.CHAT)
            val byUser = tracked.openedByUser
            val closed = tracked.close()

            if (!byUser) {
                return closed to StageMigrationResult(
                    nextBottomTab = StageBottomTab.CHAT,
                    clearPinOnlyOverlays = true,
                )
            }
            return when (activeKind) {
                StageContentKind.PERSONA -> closed to StageMigrationResult(
                    nextBottomTab = StageBottomTab.CHAT,
                    clearPinOnlyOverlays = true,
                )
                StageContentKind.TASKS -> closed to StageMigrationResult(
                    nextBottomTab = StageBottomTab.TASKS,
                )
                StageContentKind.NOTES -> closed to StageMigrationResult(
                    nextBottomTab = StageBottomTab.CENTER,
                )
                StageContentKind.ARTIFACTS -> closed to StageMigrationResult(
                    nextBottomTab = StageBottomTab.CHAT,
                    keepShelfOpen = true,
                )
                StageContentKind.RECAP -> closed to StageMigrationResult(
                    nextBottomTab = StageBottomTab.CHAT,
                    keepRecapOpen = true,
                )
                StageContentKind.RUN -> closed to StageMigrationResult(
                    nextBottomTab = StageBottomTab.CHAT,
                    keepSandboxOpen = true,
                )
            }
        }

        // 2. Unfolding from compact phone (SHEET) to OVERLAY or INLINE:
        //    Lift any open mobile overlay seamlessly into the right companion stage.
        if (prevMode == StageMode.SHEET) {
            if (snapshot.workspaceOpen) {
                return tracked.openDrawer(nextMode) to StageMigrationResult(nextBottomTab = StageBottomTab.CHAT)
            }
            if (snapshot.sandboxOpen) {
                val opened = tracked.openRun(StageRunSubKind.SANDBOX, byUser = true, stageMode = nextMode)
                return opened to StageMigrationResult(openedStage = StageContentKind.RUN)
            }
            if (snapshot.shelfOpen) {
                if (nextMode == StageMode.INLINE) {
                    val opened = tracked.openPersona(
                        tab = PersonaStageTab.ARTIFACTS,
                        byUser = true,
                        stageMode = nextMode,
                    )
                    return opened to StageMigrationResult(openedStage = StageContentKind.PERSONA)
                }
                val targetKind = if (tracked.pinnedOnExpanded &&
                    tracked.pinnedKind == StageContentKind.PERSONA &&
                    tracked.personaTab == PersonaStageTab.ARTIFACTS
                ) {
                    StageContentKind.PERSONA
                } else {
                    StageContentKind.ARTIFACTS
                }
                val opened = tracked
                    .copy(artifactSubKind = StageArtifactSubKind.SHELF)
                    .open(targetKind, byUser = true, stageMode = nextMode)
                return opened to StageMigrationResult(openedStage = targetKind)
            }
            if (snapshot.recapOpen) {
                val opened = tracked.open(StageContentKind.RECAP, byUser = true, stageMode = nextMode)
                return opened to StageMigrationResult(openedStage = StageContentKind.RECAP)
            }
            if (snapshot.bottomTab == StageBottomTab.TASKS) {
                if (nextMode == StageMode.INLINE) {
                    val opened = tracked.openPersona(
                        tab = PersonaStageTab.TASKS,
                        byUser = true,
                        stageMode = nextMode,
                    )
                    return opened to StageMigrationResult(
                        nextBottomTab = StageBottomTab.TASKS,
                        openedStage = StageContentKind.PERSONA,
                    )
                }
                val opened = tracked.open(StageContentKind.TASKS, byUser = true, stageMode = nextMode)
                return opened to StageMigrationResult(
                    nextBottomTab = StageBottomTab.TASKS,
                    openedStage = StageContentKind.TASKS,
                )
            }
            if (snapshot.bottomTab == StageBottomTab.CENTER) {
                if (nextMode == StageMode.INLINE) {
                    val opened = tracked.openPersona(
                        tab = PersonaStageTab.NOTES,
                        byUser = true,
                        stageMode = nextMode,
                    )
                    return opened to StageMigrationResult(
                        nextBottomTab = StageBottomTab.CENTER,
                        openedStage = StageContentKind.PERSONA,
                    )
                }
                val opened = tracked.open(StageContentKind.NOTES, byUser = true, stageMode = nextMode)
                return opened to StageMigrationResult(
                    nextBottomTab = StageBottomTab.CENTER,
                    openedStage = StageContentKind.NOTES,
                )
            }
            if (nextMode == StageMode.INLINE && tracked.pinnedOnExpanded) {
                val opened = tracked.open(tracked.pinnedKind, byUser = false, stageMode = nextMode)
                val tab = when (tracked.pinnedKind) {
                    StageContentKind.TASKS -> StageBottomTab.TASKS
                    StageContentKind.NOTES -> StageBottomTab.CENTER
                    else -> null
                }
                return opened to StageMigrationResult(
                    nextBottomTab = tab,
                    openedStage = tracked.pinnedKind,
                )
            }
            return tracked to StageMigrationResult()
        }

        // 3. Switching between EXPANDED (INLINE) and MEDIUM (OVERLAY):
        if (prevMode == StageMode.INLINE && nextMode == StageMode.OVERLAY) {
            if (tracked.isOpen && !tracked.openedByUser) {
                return tracked.close() to StageMigrationResult(
                    nextBottomTab = StageBottomTab.CHAT,
                    clearPinOnlyOverlays = true,
                )
            }
            // Enforce mutual exclusion if both drawer and user-opened inline stage were somehow open.
            val normalized = if (tracked.isOpen && tracked.drawerOpen) tracked.copy(drawerOpen = false) else tracked
            return normalized to StageMigrationResult()
        }

        if (prevMode == StageMode.OVERLAY && nextMode == StageMode.INLINE) {
            if (!tracked.isOpen && tracked.pinnedOnExpanded) {
                val opened = tracked.open(tracked.pinnedKind, byUser = false, stageMode = nextMode)
                val tab = when (tracked.pinnedKind) {
                    StageContentKind.TASKS -> StageBottomTab.TASKS
                    StageContentKind.NOTES -> StageBottomTab.CENTER
                    else -> null
                }
                return opened to StageMigrationResult(
                    nextBottomTab = tab,
                    openedStage = tracked.pinnedKind,
                )
            }
        }

        return tracked to StageMigrationResult()
    }
}

@Stable
class ChatStageController(initial: ChatStageState = ChatStageState()) {
    var state by mutableStateOf(initial)
        private set

    companion object {
        val Saver = Saver<ChatStageController, ChatStageState>(
            save = { it.state },
            restore = { ChatStageController(it) },
        )
    }

    fun update(transform: (ChatStageState) -> ChatStageState) {
        state = transform(state)
    }

    fun open(kind: StageContentKind, byUser: Boolean = true, stageMode: StageMode = state.lastStageMode) {
        state = state.open(kind, byUser = byUser, stageMode = stageMode)
    }

    fun openPersona(
        tab: PersonaStageTab? = null,
        byUser: Boolean = true,
        stageMode: StageMode = state.lastStageMode,
    ) {
        state = state.openPersona(tab = tab, byUser = byUser, stageMode = stageMode)
    }

    fun selectPersonaTab(tab: PersonaStageTab) {
        state = state.selectPersonaTab(tab)
    }

    fun openArtifact(
        subKind: StageArtifactSubKind = StageArtifactSubKind.SHELF,
        byUser: Boolean = true,
        stageMode: StageMode = state.lastStageMode,
    ) {
        state = state.openArtifact(subKind = subKind, byUser = byUser, stageMode = stageMode)
    }

    fun backToArtifactShelf() {
        state = state.backToArtifactShelf()
    }

    fun openRun(
        subKind: StageRunSubKind = StageRunSubKind.SANDBOX,
        byUser: Boolean = true,
        stageMode: StageMode = state.lastStageMode,
    ) {
        state = state.openRun(subKind = subKind, byUser = byUser, stageMode = stageMode)
    }

    fun close() {
        state = state.close()
    }

    fun attachVirtualScreen(runId: String, stageMode: StageMode = state.lastStageMode) {
        state = state.attachVirtualScreen(runId = runId, stageMode = stageMode)
    }

    fun detachVirtualScreen() {
        state = state.detachVirtualScreen()
    }

    fun openDrawer(stageMode: StageMode = state.lastStageMode) {
        state = state.openDrawer(stageMode = stageMode)
    }

    fun closeDrawer() {
        state = state.closeDrawer()
    }

    fun markUnseen(kind: StageContentKind, countDelta: Int = 1) {
        state = state.markUnseen(kind, countDelta)
    }

    fun clearUnseen() {
        state = state.clearUnseen()
    }

    fun openFromSeam(stageMode: StageMode = state.lastStageMode) {
        state = state.openFromSeam(stageMode = stageMode)
    }

    fun hydratePinned(rawValue: String?, currentMode: StageMode): Boolean {
        val (next, opened) = state.hydratePinned(rawValue, currentMode)
        state = next
        return opened
    }

    fun togglePinnedOnExpanded(): Boolean {
        state = state.togglePinnedOnExpanded()
        return state.pinnedOnExpanded
    }

    fun reconcileTransition(
        nextMode: StageMode,
        snapshot: StageMigrationSnapshot,
    ): StageMigrationResult {
        val (next, result) = state.reconcileTransition(nextMode, snapshot)
        state = next
        return result
    }
}

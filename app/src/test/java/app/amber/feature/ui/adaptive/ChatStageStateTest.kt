package app.amber.feature.ui.adaptive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatStageStateTest {
    @Test
    fun personaStageSwitchingAndArtifactBackNavigation() {
        var state = ChatStageState(lastStageMode = StageMode.INLINE)
        state = state.openPersona(byUser = true)
        assertTrue(state.isOpen)
        assertEquals(StageContentKind.PERSONA, state.content)
        assertEquals(PersonaStageTab.TASKS, state.personaTab)

        state = state.selectPersonaTab(PersonaStageTab.ARTIFACTS)
        assertEquals(PersonaStageTab.ARTIFACTS, state.personaTab)
        assertTrue(state.isArtifactShelfVisible)
        assertFalse(state.canNavigateBackToArtifactShelf)

        // Opening an artifact detail inside persona keeps persona host active and enables back-to-list.
        state = state.openArtifact(StageArtifactSubKind.DETAIL, byUser = true)
        assertEquals(StageContentKind.PERSONA, state.content)
        assertEquals(StageArtifactSubKind.DETAIL, state.artifactSubKind)
        assertTrue(state.canNavigateBackToArtifactShelf)

        state = state.backToArtifactShelf()
        assertEquals(StageArtifactSubKind.SHELF, state.artifactSubKind)
        assertFalse(state.canNavigateBackToArtifactShelf)
    }

    @Test
    fun pinPersistenceRoundTripsPersonaTabAndAutoOpensOnlyOnInline() {
        var state = ChatStageState(lastStageMode = StageMode.INLINE)
            .openPersona(PersonaStageTab.NOTES, byUser = true)
            .togglePinnedOnExpanded()
        assertTrue(state.pinnedOnExpanded)
        assertEquals("persona:notes", state.serializePinPreference())

        // Hydrating on INLINE auto-opens pinned persona:notes with openedByUser = false.
        val (inlineHydrated, inlineOpened) = ChatStageState().hydratePinned("persona:notes", StageMode.INLINE)
        assertTrue(inlineOpened)
        assertTrue(inlineHydrated.isOpen)
        assertFalse(inlineHydrated.openedByUser)
        assertEquals(StageContentKind.PERSONA, inlineHydrated.content)
        assertEquals(PersonaStageTab.NOTES, inlineHydrated.personaTab)

        // Second hydration call is idempotent.
        val (_, secondOpened) = inlineHydrated.hydratePinned("tasks", StageMode.INLINE)
        assertFalse(secondOpened)

        // Hydrating on OVERLAY remembers pin preference without auto-opening.
        val (overlayHydrated, overlayOpened) = ChatStageState().hydratePinned("persona:artifacts", StageMode.OVERLAY)
        assertFalse(overlayOpened)
        assertFalse(overlayHydrated.isOpen)
        assertTrue(overlayHydrated.pinnedOnExpanded)
        assertEquals(StageContentKind.PERSONA, overlayHydrated.pinnedKind)
        assertEquals(PersonaStageTab.ARTIFACTS, overlayHydrated.personaTab)

        // Unpinning serializes to "0".
        val unpinned = state.togglePinnedOnExpanded()
        assertFalse(unpinned.pinnedOnExpanded)
        assertEquals("0", unpinned.serializePinPreference())
    }

    @Test
    fun amberSeamRestraintNeverAutoOpensAndOpensTargetOnTap() {
        var state = ChatStageState(lastStageMode = StageMode.INLINE)
        state = state.markUnseen(StageContentKind.ARTIFACTS, 2)
        assertFalse("markUnseen must never auto-open the stage", state.isOpen)
        assertEquals(2, state.unseenCount)
        assertEquals(StageContentKind.ARTIFACTS, state.unseenTarget)

        state = state.openFromSeam(StageMode.INLINE)
        assertTrue(state.isOpen)
        assertTrue(state.openedByUser)
        assertEquals(StageContentKind.ARTIFACTS, state.content)
        assertEquals(0, state.unseenCount)

        // While stage is open, markUnseen is a no-op.
        val whileOpen = state.markUnseen(StageContentKind.TASKS, 3)
        assertEquals(0, whileOpen.unseenCount)
    }

    @Test
    fun mediumOverlayEnforcesMutualExclusionWithLeftWorkspaceDrawer() {
        var state = ChatStageState(lastStageMode = StageMode.OVERLAY)
            .open(StageContentKind.TASKS, byUser = true, stageMode = StageMode.OVERLAY)
        assertTrue(state.isOpen)
        assertFalse(state.drawerOpen)

        // Opening left drawer on MEDIUM closes right overlay stage.
        state = state.openDrawer(StageMode.OVERLAY)
        assertTrue(state.drawerOpen)
        assertFalse(state.isOpen)

        // Opening right overlay stage on MEDIUM closes left drawer.
        state = state.openPersona(byUser = true, stageMode = StageMode.OVERLAY)
        assertTrue(state.isOpen)
        assertFalse(state.drawerOpen)
    }

    @Test
    fun foldingBackToCompactSilentlyCollapsesPinnedAndPersonaStages() {
        // 1. Pin-only TASKS on INLINE -> fold to SHEET: silently collapses without popping Tasks sheet.
        val (pinnedTasks, _) = ChatStageState().hydratePinned("tasks", StageMode.INLINE)
        val (foldedPinned, pinnedResult) = pinnedTasks.reconcileTransition(
            nextMode = StageMode.SHEET,
            snapshot = StageMigrationSnapshot(bottomTab = StageBottomTab.TASKS),
        )
        assertFalse(foldedPinned.isOpen)
        assertTrue(pinnedResult.clearPinOnlyOverlays)
        assertEquals(StageBottomTab.CHAT, pinnedResult.nextBottomTab)

        // 2. User-opened PERSONA on INLINE -> fold to SHEET: silently collapses (never pops modal on outer screen).
        val userPersona = ChatStageState(lastStageMode = StageMode.INLINE)
            .openPersona(PersonaStageTab.TASKS, byUser = true)
        val (foldedPersona, personaResult) = userPersona.reconcileTransition(
            nextMode = StageMode.SHEET,
            snapshot = StageMigrationSnapshot(),
        )
        assertFalse(foldedPersona.isOpen)
        assertTrue(personaResult.clearPinOnlyOverlays)
        assertEquals(StageBottomTab.CHAT, personaResult.nextBottomTab)

        // 3. User-opened TASKS on INLINE -> fold to SHEET: losslessly migrates to mobile TASKS sheet.
        val userTasks = ChatStageState(lastStageMode = StageMode.INLINE)
            .open(StageContentKind.TASKS, byUser = true)
        val (foldedTasks, tasksResult) = userTasks.reconcileTransition(
            nextMode = StageMode.SHEET,
            snapshot = StageMigrationSnapshot(bottomTab = StageBottomTab.TASKS),
        )
        assertFalse(foldedTasks.isOpen)
        assertFalse(tasksResult.clearPinOnlyOverlays)
        assertEquals(StageBottomTab.TASKS, tasksResult.nextBottomTab)

        // 4. User-opened ARTIFACTS on OVERLAY -> fold to SHEET: preserves shelf overlay.
        val userArtifacts = ChatStageState(lastStageMode = StageMode.OVERLAY)
            .openArtifact(StageArtifactSubKind.SHELF, byUser = true)
        val (_, artifactsResult) = userArtifacts.reconcileTransition(
            nextMode = StageMode.SHEET,
            snapshot = StageMigrationSnapshot(bottomTab = StageBottomTab.TASKS),
        )
        assertTrue(artifactsResult.keepShelfOpen)
        assertEquals(StageBottomTab.CHAT, artifactsResult.nextBottomTab)
        assertFalse(artifactsResult.clearPinOnlyOverlays)
    }

    @Test
    fun unfoldingFromCompactLiftsMobileOverlaysAndRestoresPinOnExpanded() {
        // 1. Unfolding with mobile Center (Notes) sheet open lifts it into NOTES stage.
        val (liftedNotes, notesResult) = ChatStageState(lastStageMode = StageMode.SHEET)
            .reconcileTransition(
                nextMode = StageMode.OVERLAY,
                snapshot = StageMigrationSnapshot(bottomTab = StageBottomTab.CENTER),
            )
        assertEquals(StageContentKind.NOTES, liftedNotes.content)
        assertTrue(liftedNotes.openedByUser)
        assertEquals(StageContentKind.NOTES, notesResult.openedStage)

        // 2. Unfolding idle phone to EXPANDED restores pinned persona stage silently (openedByUser = false).
        val pinnedOnCompact = ChatStageState(
            lastStageMode = StageMode.SHEET,
            pinnedOnExpanded = true,
            pinnedKind = StageContentKind.PERSONA,
            personaTab = PersonaStageTab.ARTIFACTS,
            pinHydrated = true,
        )
        val (restored, restoredResult) = pinnedOnCompact.reconcileTransition(
            nextMode = StageMode.INLINE,
            snapshot = StageMigrationSnapshot(),
        )
        assertEquals(StageContentKind.PERSONA, restored.content)
        assertFalse(restored.openedByUser)
        assertEquals(StageContentKind.PERSONA, restoredResult.openedStage)

        // 3. Moving INLINE -> OVERLAY closes pin-only stage silently.
        val (shrunk, shrunkResult) = restored.reconcileTransition(
            nextMode = StageMode.OVERLAY,
            snapshot = StageMigrationSnapshot(),
        )
        assertNull(shrunk.content)
        assertTrue(shrunkResult.clearPinOnlyOverlays)
    }

    @Test
    fun unfoldingFromCompactToInlineSplitPaneLiftsTasksNotesAndShelfIntoPersonaTabs() {
        val (liftedTasks, tasksResult) = ChatStageState(lastStageMode = StageMode.SHEET)
            .reconcileTransition(
                nextMode = StageMode.INLINE,
                snapshot = StageMigrationSnapshot(bottomTab = StageBottomTab.TASKS),
            )
        assertEquals(StageContentKind.PERSONA, liftedTasks.content)
        assertEquals(PersonaStageTab.TASKS, liftedTasks.personaTab)
        assertTrue(liftedTasks.openedByUser)
        assertEquals(StageContentKind.PERSONA, tasksResult.openedStage)

        val (liftedNotes, notesResult) = ChatStageState(lastStageMode = StageMode.SHEET)
            .reconcileTransition(
                nextMode = StageMode.INLINE,
                snapshot = StageMigrationSnapshot(bottomTab = StageBottomTab.CENTER),
            )
        assertEquals(StageContentKind.PERSONA, liftedNotes.content)
        assertEquals(PersonaStageTab.NOTES, liftedNotes.personaTab)
        assertTrue(liftedNotes.openedByUser)
        assertEquals(StageContentKind.PERSONA, notesResult.openedStage)

        val (liftedShelf, shelfResult) = ChatStageState(lastStageMode = StageMode.SHEET)
            .reconcileTransition(
                nextMode = StageMode.INLINE,
                snapshot = StageMigrationSnapshot(shelfOpen = true),
            )
        assertEquals(StageContentKind.PERSONA, liftedShelf.content)
        assertEquals(PersonaStageTab.ARTIFACTS, liftedShelf.personaTab)
        assertTrue(liftedShelf.openedByUser)
        assertEquals(StageContentKind.PERSONA, shelfResult.openedStage)
    }

    @Test
    fun workspaceFoldsIntoTheCompactSheetAndReopensOnExpansion() {
        val opened = ChatStageState(lastStageMode = StageMode.INLINE).openPersona().openDrawer()
        val (folded, foldResult) = opened.reconcileTransition(StageMode.SHEET, StageMigrationSnapshot())
        assertFalse(folded.drawerOpen)
        assertFalse(folded.isOpen)
        assertTrue(foldResult.keepWorkspaceOpen)
        val (unfolded, _) = folded.reconcileTransition(StageMode.OVERLAY, StageMigrationSnapshot(workspaceOpen = true))
        assertTrue(unfolded.drawerOpen)
        assertFalse(unfolded.isOpen)
    }

    @Test
    fun virtualScreenTabAutoAttachesNeverHijacksRecapOrRunNeverPersistsAndDetachesCleanly() {
        // 1. Closed sidebar auto-opens on PERSONA / VIRTUAL_SCREEN and collapses back on detach when unpinned.
        val closed = ChatStageState(lastStageMode = StageMode.INLINE, personaTab = PersonaStageTab.NOTES, lastDurablePersonaTab = PersonaStageTab.NOTES)
        val attached = closed.attachVirtualScreen("run-1", StageMode.INLINE)
        assertEquals(StageContentKind.PERSONA, attached.content)
        assertEquals(PersonaStageTab.VIRTUAL_SCREEN, attached.personaTab)
        assertEquals(PersonaStageTab.NOTES, attached.lastDurablePersonaTab)
        assertTrue(attached.autoOpenedForVirtualScreen)
        assertEquals("run-1", attached.lastAutoAttachedVirtualRunId)

        // Pinning while viewing VIRTUAL_SCREEN must serialize lastDurablePersonaTab, never virtual_screen.
        val pinnedWhileVd = attached.togglePinnedOnExpanded()
        assertEquals("persona:notes", pinnedWhileVd.serializePinPreference())
        // Hydrating a corrupted/stale "persona:virtual_screen" falls back safely to durable tab.
        val (hydratedCorrupt, _) = ChatStageState().hydratePinned("persona:virtual_screen", StageMode.INLINE)
        assertEquals(PersonaStageTab.TASKS, hydratedCorrupt.personaTab)

        // Detaching unpinned auto-opened stage closes sidebar and restores durable tab.
        val detachedClosed = attached.detachVirtualScreen()
        assertFalse(detachedClosed.isOpen)
        assertEquals(PersonaStageTab.NOTES, detachedClosed.personaTab)
        assertFalse(detachedClosed.autoOpenedForVirtualScreen)
        assertNull(detachedClosed.lastAutoAttachedVirtualRunId)

        // Detaching pinned auto-opened stage keeps sidebar open on restored durable tab.
        val detachedPinned = pinnedWhileVd.detachVirtualScreen()
        assertTrue(detachedPinned.isOpen)
        assertEquals(PersonaStageTab.NOTES, detachedPinned.personaTab)
        assertFalse(detachedPinned.autoOpenedForVirtualScreen)

        // 2. Manual tab switch clears autoOpenedForVirtualScreen and same runId is NOT re-attached.
        val userSwitched = attached.selectPersonaTab(PersonaStageTab.TASKS)
        assertFalse(userSwitched.autoOpenedForVirtualScreen)
        assertEquals(PersonaStageTab.TASKS, userSwitched.personaTab)
        assertEquals(userSwitched, userSwitched.attachVirtualScreen("run-1", StageMode.INLINE))
        val detachedAfterManual = userSwitched.detachVirtualScreen()
        assertTrue("user took ownership via tab click, so detach must not auto-close", detachedAfterManual.isOpen)
        assertEquals(PersonaStageTab.TASKS, detachedAfterManual.personaTab)

        // 3. Open RECAP / RUN must NOT be hijacked by attachVirtualScreen.
        val recapOpen = ChatStageState(lastStageMode = StageMode.INLINE).open(StageContentKind.RECAP, byUser = true, stageMode = StageMode.INLINE)
        val afterAttachOnRecap = recapOpen.attachVirtualScreen("run-2", StageMode.INLINE)
        assertEquals(StageContentKind.RECAP, afterAttachOnRecap.content)
        val runOpen = ChatStageState(lastStageMode = StageMode.INLINE).openRun(StageRunSubKind.SANDBOX, byUser = true, stageMode = StageMode.INLINE)
        val afterAttachOnRun = runOpen.attachVirtualScreen("run-3", StageMode.INLINE)
        assertEquals(StageContentKind.RUN, afterAttachOnRun.content)
    }
}

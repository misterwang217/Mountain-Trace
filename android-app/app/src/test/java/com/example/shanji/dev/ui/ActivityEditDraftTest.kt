package com.example.shanji.dev.ui

import org.junit.Assert.*
import org.junit.Test

class ActivityEditDraftTest {
    @Test fun restoringAnotherActivityCreatesItsOwnNonNullCleanDraft() {
        val restored = activityEditDraftSaver("new", "当前标题", "当前备注")
            .restore(listOf("old", "旧草稿", "旧备注草稿", "旧标题", "旧备注"))!!
        assertEquals(ActivityEditDraft("当前标题", "当前备注", "当前标题", "当前备注"), restored)
        assertFalse(restored.hasChanges)
    }

    @Test fun restoringSameActivityPreservesBothUnsavedEdits() {
        val restored = activityEditDraftSaver("same", "保存标题", "保存备注")
            .restore(listOf("same", "标题草稿", "备注草稿", "保存标题", "保存备注"))!!
        assertEquals("标题草稿", restored.title)
        assertEquals("备注草稿", restored.notes)
        assertTrue(restored.hasChanges)
    }

    @Test fun incompleteRestoredDraftInitializesFromSavedActivity() {
        for (payload in listOf(emptyList(), listOf("same"), listOf("same", "draft", "notes"))) {
            assertEquals(ActivityEditDraft("", "", "", ""),
                activityEditDraftSaver("same", "", "").restore(payload))
        }
    }

    @Test fun blankNotesMatchSavedEmptyNotes() {
        val saved = ActivityEditDraft("标题草稿", " \n\t ", "原标题", "旧备注")
            .reconcile("原标题", "")
        assertFalse(saved.notesChanged)
        assertTrue(saved.titleChanged)
        assertEquals("标题草稿", saved.title)
        assertFalse(ActivityEditDraft("标题", " \n ", "标题", "").notesChanged)
        assertTrue(ActivityEditDraft("标题", "  内容  ", "标题", "内容").notesChanged)
    }

    @Test fun savingTitleKeepsUnsavedNotes() {
        val draft = ActivityEditDraft("新标题", "新备注", "旧标题", "旧备注")
            .reconcile("新标题", "旧备注")
        assertFalse(draft.titleChanged)
        assertTrue(draft.notesChanged)
        assertEquals("新备注", draft.notes)
        assertTrue(draft.hasChanges)
    }

    @Test fun savingNotesKeepsUnsavedTitle() {
        val draft = ActivityEditDraft("新标题", "新备注", "旧标题", "旧备注")
            .reconcile("旧标题", "新备注")
        assertTrue(draft.titleChanged)
        assertFalse(draft.notesChanged)
        assertEquals("新标题", draft.title)
    }

    @Test fun externalUpdateRefreshesCleanTitleAndKeepsDirtyNotes() {
        val draft = ActivityEditDraft("旧标题", "草稿备注", "旧标题", "旧备注")
            .reconcile("外部标题", "外部备注")
        assertEquals("外部标题", draft.title)
        assertEquals("草稿备注", draft.notes)
        assertEquals("外部备注", draft.savedNotes)
        assertFalse(draft.titleChanged)
        assertTrue(draft.notesChanged)
    }

    @Test fun externalUpdateRefreshesCleanNotesAndKeepsDirtyTitle() {
        val draft = ActivityEditDraft("草稿标题", "旧备注", "旧标题", "旧备注")
            .reconcile("外部标题", "外部备注")
        assertEquals("草稿标题", draft.title)
        assertEquals("外部备注", draft.notes)
        assertEquals("外部标题", draft.savedTitle)
        assertTrue(draft.titleChanged)
        assertFalse(draft.notesChanged)
    }

    @Test fun discardUsesLatestSavedValues() {
        val draft = ActivityEditDraft("草稿标题", "草稿备注", "旧标题", "旧备注")
            .reconcile("外部标题", "外部备注").discard()
        assertEquals("外部标题", draft.title)
        assertEquals("外部备注", draft.notes)
        assertFalse(draft.hasChanges)
    }

    @Test fun titleWhitespaceMatchesThePersistedTrimmedValue() {
        assertFalse(ActivityEditDraft("  标题  ", "", "标题", "").titleChanged)
        assertFalse(ActivityEditDraft("  \n ", "", "", "").hasChanges)
        assertTrue(ActivityEditDraft("  ", "", "原标题", "").titleChanged)
        val saved = ActivityEditDraft("  新标题  ", "备注", "旧标题", "备注")
            .reconcile("新标题", "备注")
        assertFalse(saved.hasChanges)
    }

    @Test fun successfulTitleSaveHasNoFailureMessage() {
        assertNull(titleSaveError(true))
        assertTrue(titleSaveError(false)?.contains("活动已变化") == true)
    }
}

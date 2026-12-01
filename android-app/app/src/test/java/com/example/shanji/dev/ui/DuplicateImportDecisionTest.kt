package com.example.shanji.dev.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DuplicateImportDecisionTest {
    @Test fun detectionOrUnavailableOriginalNeverStartsSave() {
        assertFalse(duplicateSaveCanStart(true, false, false, false))
        assertFalse(duplicateSaveCanStart(false, false, false, true))
    }

    @Test fun busyOrRefreshingBlocksConfirmedSave() {
        assertFalse(duplicateSaveCanStart(true, true, false, true))
        assertFalse(duplicateSaveCanStart(true, false, true, true))
    }

    @Test fun onlyAvailableIdleExplicitConfirmationStartsSave() {
        assertTrue(duplicateSaveCanStart(true, false, false, true))
    }

    @Test fun closingUnconfirmedSaveNeverClaimsNoNewActivity() {
        assertTrue(duplicateCancelMessage(false).contains("没有新增"))
        assertFalse(duplicateCancelMessage(true).contains("没有新增"))
        assertTrue(duplicateCancelMessage(true).contains("尚未确认"))
    }
}

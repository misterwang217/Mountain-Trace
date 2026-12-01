package com.example.shanji.dev.ui

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],manifest=Config.NONE)
class MemberReportControllerTest {
    private fun controller(h:ModerationHarness)=MemberReportController(h.client,h.worker,{h.main.execute(Runnable(it))},{})
    @Test fun prepareDoesNotSendAndCancelDiscardsFrozenBody() {
        val h=ModerationHarness();val c=controller(h);c.open(h.preview());c.prepare("privacy","private detail")
        assertTrue(c.state.confirmation);assertTrue(h.mutations().isEmpty());assertEquals(32,c.state.draft!!.reportId.length)
        c.cancelConfirmation();assertNull(c.state.draft)
    }
    @Test fun confirmedReportReturnsOnlyOwnReceipt() {
        val h=ModerationHarness();val c=controller(h);c.open(h.preview());c.prepare("privacy"," private detail ");val id=c.state.draft!!.reportId
        c.submit();h.drain();assertEquals(id,c.state.receipt?.id);assertEquals("private detail",c.state.receipt?.detail);assertFalse(c.state.uncertain)
        assertFalse(c.state.receipt.toString().contains("private detail"));assertEquals(1,h.mutations().size)
        h.member!!.put("state", "resolved");c.query();h.drain()
        assertEquals("resolved",c.state.receipt?.state);assertEquals(id,c.state.receipt?.id)
        assertEquals(1,h.mutations().size)
    }
    @Test fun lostResponseQueriesOriginalReportWithoutResending() {
        val h=ModerationHarness();val c=controller(h);c.open(h.preview());c.prepare("privacy","detail");val draft=c.state.draft
        h.failMutation=true;c.submit();h.drain();assertTrue(c.state.uncertain);c.prepare("danger","replacement");assertEquals(draft,c.state.draft)
        c.query();h.drain();assertEquals(draft!!.reportId,c.state.receipt?.id);assertFalse(c.state.uncertain);assertEquals(1,h.mutations().size)
    }
    @Test fun explicitRetryUsesSameIdAndSameBody() {
        val h=ModerationHarness();val c=controller(h);c.open(h.preview());c.prepare("danger","detail");h.failMutation=true;c.submit();h.drain()
        h.failMutation=false;c.submit();h.drain();val posts=h.mutations();assertEquals(2,posts.size);assertArrayEquals(posts[0].body,posts[1].body)
    }
    @Test fun closingBeforeDispatchSendsNothingAndClearsSensitiveDraft() {
        val h=ModerationHarness();val c=controller(h);c.open(h.preview());c.prepare("privacy","private detail");c.submit();c.close();h.drain()
        assertTrue(h.mutations().isEmpty());assertNull(c.state.target);assertNull(c.state.draft);assertNull(c.state.receipt)
    }
    @Test fun lateDeliveredReceiptCannotReopenClosedPage() {
        val h=ModerationHarness();val c=controller(h);c.open(h.preview());c.prepare("privacy","detail");c.submit();h.worker.drain();c.close();h.main.drain()
        assertFalse(c.state.active);assertNull(c.state.receipt);assertNull(c.state.draft)
    }
    @Test fun logoutWhileQueuedClearsDraftWithoutSubmitting() {
        val h=ModerationHarness();val c=controller(h);c.open(h.preview());c.prepare("privacy","detail");c.submit();h.client.beginLogout();h.drain()
        assertTrue(h.mutations().isEmpty());assertNull(c.state.draft);assertNotNull(c.state.error)
    }
    @Test fun unpublishedPreviewCannotPrepareReport() {
        val h=ModerationHarness();val c=controller(h);c.open(h.preview().copy(state="pending"));c.prepare("privacy","detail")
        assertNull(c.state.draft);assertTrue(h.mutations().isEmpty())
    }
    @Test fun historyPagesRetainOnFailureAndRefresh() {
        val h=ModerationHarness();h.reportCount=25;val c=controller(h);c.openHistory();h.drain()
        assertEquals(20,c.state.reports.size);assertTrue(c.state.canLoadMore)
        h.failQueue=true;c.loadHistory();h.drain();assertEquals(20,c.state.reports.size);assertNotNull(c.state.error)
        h.failQueue=false;c.loadHistory();h.drain();assertEquals(25,c.state.reports.size);assertFalse(c.state.canLoadMore)
        c.loadHistory(true);h.drain();assertEquals(20,c.state.reports.size)
    }
    @Test fun historyCloseRejectsLateResultAndReopenReadsAgain() {
        val h=ModerationHarness();val c=controller(h);c.openHistory();h.worker.drain();c.close();h.main.drain()
        assertTrue(c.state.reports.isEmpty());assertFalse(c.state.active)
        c.openHistory();h.drain();assertEquals(1,c.state.reports.size)
    }
    @Test fun historyLogoutClearsPrivateResults() {
        val h=ModerationHarness();val c=controller(h);c.openHistory();h.drain()
        c.loadHistory(true);h.client.beginLogout();h.drain();assertTrue(c.state.reports.isEmpty())
    }
    @Test fun historyExactRefreshBindsImmutableFields() {
        val h=ModerationHarness();val c=controller(h);c.openHistory();h.drain();val r=c.state.reports.single()
        h.member=org.json.JSONObject().put("id",r.id).put("version_id",r.versionId).put("category",r.category).put("detail",r.detail).put("state","resolved")
        c.queryHistory(r.id);h.drain();assertEquals("resolved",c.state.reports.single().state)
        h.member!!.put("detail","changed");c.queryHistory(r.id);h.drain();assertNotNull(c.state.error);assertEquals("resolved",c.state.reports.single().state)
    }
}

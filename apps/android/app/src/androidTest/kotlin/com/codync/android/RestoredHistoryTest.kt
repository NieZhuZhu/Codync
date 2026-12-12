package com.codync.android

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.codync.android.core.Bot
import com.codync.android.core.Computer
import com.codync.android.core.Entry
import com.codync.android.core.MirrorEvent
import com.codync.android.core.TaskCard
import com.codync.android.core.WireJson
import com.codync.android.core.WorkStatus
import com.codync.android.core.WorkTask
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoredHistoryTest {
    @Test fun aShortPageFromBeforeRestoreCannotRepopulateHistoryOrCompleteIt() {
        val asked = CompletableDeferred<JsonObject>()
        val reply = CompletableDeferred<JsonElement>()
        val retry = CompletableDeferred<JsonObject>()
        withStore(query = {
            if (asked.complete(it)) reply.await()
            else { retry.complete(it); page(row(219)) }
        }) {
            loadHistory()
            val reading = requireNotNull(actions[historyKey(BOT)])
            assertEquals(300L, asked.await().getValue("beforeSeq").jsonPrimitive.long)

            assertTrue(applyMirrorBatch(listOf(hello(220))))
            applyMirrorBatch(listOf(MirrorEvent.BotChanged(Bot(BOT, "Bot", rev = 1)), MirrorEvent.EntryChanged(row(220))))
            refresh()
            reply.complete(page(row(210, rev = 290)))
            reading.join()

            val (seqs, complete) = mirrorHistory()
            assertEquals(Triple(listOf(220L), false, null), Triple(seqs, complete, state.value.historyEnd[BOT]))
            assertTrue(reading.isCancelled)
            assertNull(state.value.error)

            loadHistory()
            requireNotNull(actions[historyKey(BOT)]).join()
            assertEquals(220L, retry.await().before())
            assertEquals(listOf(219L, 220L) to true, mirrorHistory())
            assertEquals(HistoryEnd.Complete, state.value.historyEnd[BOT])
        }
    }

    @Test fun ordinaryHelloKeepsTheInFlightPageAndFullPagesKeepPaging() {
        val asked = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<JsonElement>()
        val cursors = mutableListOf<Long>()
        withStore(query = {
            cursors += it.before()
            if (asked.complete(Unit)) reply.await() else page(row(199))
        }) {
            loadHistory()
            val reading = requireNotNull(actions[historyKey(BOT)])
            asked.await()
            loadHistory()
            assertSame(reading, actions[historyKey(BOT)])
            assertFalse(applyMirrorBatch(listOf(hello(301))))
            reply.complete(page(*(200L..299L).map { row(it) }.toTypedArray()))
            reading.join()

            assertEquals(listOf(300L), cursors)
            assertEquals((200L..300L).toList() to false, mirrorHistory())
            assertNull(state.value.historyEnd[BOT])
            loadHistory()
            requireNotNull(actions[historyKey(BOT)]).join()
            assertEquals(listOf(300L, 200L), cursors)
            assertEquals((199L..300L).toList() to true, mirrorHistory())
            assertEquals(HistoryEnd.Complete, state.value.historyEnd[BOT])
        }
    }

    @Test fun cancellingASuspendedPageReleasesTheKeyWithoutMarkingHistoryComplete() {
        val asked = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<JsonElement>()
        withStore(query = { if (asked.complete(Unit)) reply.await() else page(row(299)) }) {
            loadHistory()
            val reading = requireNotNull(actions[historyKey(BOT)])
            asked.await()
            reading.cancelAndJoin()
            reply.complete(page(row(298)))
            assertEquals(listOf(300L) to false, mirrorHistory())
            assertNull(state.value.historyEnd[BOT])
            assertNull(state.value.error)

            loadHistory()
            requireNotNull(actions[historyKey(BOT)]).join()
            assertEquals(listOf(299L, 300L) to true, mirrorHistory())
        }
    }

    @Test fun approvalJumpRetriesFromTheRestoredCursor() {
        val asked = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<JsonElement>()
        val cursors = mutableListOf<Long>()
        val approval = row(219).copy(kind = "permission")
        val task = waitingFor(approval)
        withStore(query = {
            cursors += it.before()
            if (asked.complete(Unit)) reply.await() else page(approval)
        }) {
            val request = startJump(task)
            val reading = requireNotNull(actions[historyKey(BOT)])
            asked.await()

            assertTrue(applyMirrorBatch(listOf(hello(220))))
            reply.complete(page(row(210, rev = 290)))
            yield()
            assertEquals(listOf(300L), cursors)
            applyMirrorBatch(listOf(MirrorEvent.BotChanged(Bot(BOT, "Bot", rev = 1, work = listOf(task))),
                MirrorEvent.EntryChanged(row(220))))
            refresh()
            reading.join()

            assertSame(request, state.value.cardRequest)
            assertEquals(listOf(300L, 220L), cursors)
            assertEquals(BOT, state.value.selectedBot)
            assertEquals(approval, state.value.requestedCard(request))
            assertEquals(listOf(219L, 220L) to true, mirrorHistory())
            assertNull(state.value.error)
            assertTrue(takeCardRequest(request, found = true))
            assertNull(state.value.cardRequest)
        }
    }

    @Test fun cancellingAnApprovalJumpDoesNotRetryIt() {
        val asked = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<JsonElement>()
        var calls = 0
        val task = waitingFor(row(299))
        withStore(query = { calls++; asked.complete(Unit); reply.await() }) {
            startJump(task)
            val reading = requireNotNull(actions[historyKey(BOT)])
            asked.await()

            reading.cancelAndJoin()
            assertNull(state.value.cardRequest)
            assertFalse(historyKey(BOT) in state.value.busy)
            assertEquals(1, calls)
            assertEquals(listOf(300L) to false, mirrorHistory())
            assertNull(state.value.error)
        }
    }

    @Test fun cancellingAnApprovalJumpDuringRestoreDoesNotRetryIt() {
        val asked = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<JsonElement>()
        var calls = 0
        withStore(query = { calls++; asked.complete(Unit); reply.await() }) {
            startJump(waitingFor(row(299)))
            val reading = requireNotNull(actions[historyKey(BOT)])
            asked.await()

            assertTrue(applyMirrorBatch(listOf(hello(220))))
            reading.cancelAndJoin()
            applyMirrorBatch(listOf(MirrorEvent.BotChanged(Bot(BOT, "Bot", rev = 1)), MirrorEvent.EntryChanged(row(220))))
            refresh()
            assertNull(state.value.cardRequest)
            assertFalse(historyKey(BOT) in state.value.busy)
            assertEquals(1, calls)
            assertEquals(listOf(220L) to false, mirrorHistory())
            assertNull(state.value.error)
        }
    }

    @Test fun aMissingApprovalStopsAtTheEndOfTheRestoredHistory() {
        val asked = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<JsonElement>()
        var calls = 0
        val task = waitingFor(row(299))
        withStore(query = { calls++; if (asked.complete(Unit)) reply.await() else page() }) {
            startJump(task)
            val reading = requireNotNull(actions[historyKey(BOT)])
            asked.await()

            assertTrue(applyMirrorBatch(listOf(hello(220))))
            applyMirrorBatch(listOf(MirrorEvent.BotChanged(Bot(BOT, "Bot", rev = 1)), MirrorEvent.EntryChanged(row(220))))
            refresh()
            reply.complete(page(row(210, rev = 290)))
            reading.join()
            assertNull(state.value.cardRequest)
            assertEquals(HistoryEnd.Complete, state.value.historyEnd[BOT])
            assertEquals(2, calls)
            assertNull(state.value.error)
        }
    }

    @Test fun aFailedApprovalLookupClearsTheRequestAndShowsItsError() {
        val asked = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<JsonElement>()
        var calls = 0
        val task = waitingFor(row(299))
        withStore(query = { calls++; asked.complete(Unit); reply.await() }) {
            startJump(task)
            val reading = requireNotNull(actions[historyKey(BOT)])
            asked.await()

            reply.completeExceptionally(IOException("History unavailable"))
            reading.join()
            assertNull(state.value.cardRequest)
            assertEquals("History unavailable", state.value.error)
            assertEquals(1, calls)
        }
    }

    @Test fun aSecondTapOnTheSameApprovalSurvivesTheOldJump() {
        val cursors = mutableListOf<Long>()
        val asked = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<JsonElement>()
        val approval = row(219).copy(kind = "permission")
        val task = waitingFor(approval)
        withStore(query = {
            cursors += it.before()
            if (asked.complete(Unit)) reply.await() else page(approval)
        }) {
            val first = startJump(task)
            val old = requireNotNull(actions[historyKey(BOT)])
            asked.await()
            assertTrue(applyMirrorBatch(listOf(hello(220))))

            openCard(BOT, task)
            val next = requireNotNull(state.value.cardRequest)
            assertTrue(first !== next)
            reply.complete(page(row(210, rev = 290)))
            applyMirrorBatch(listOf(MirrorEvent.BotChanged(Bot(BOT, "Bot", rev = 1, work = listOf(task))),
                MirrorEvent.EntryChanged(row(220))))
            refresh()
            old.join()

            assertSame(next, state.value.cardRequest)
            assertEquals(listOf(300L), cursors)
            pageToCard(next)
            actions[historyKey(BOT)]?.join()
            assertEquals(listOf(300L, 220L), cursors)
            assertEquals(approval, state.value.requestedCard(next))
            assertFalse(takeCardRequest(first, found = true))
            assertTrue(takeCardRequest(next, found = true))
        }
    }

    @Test fun aRestoreInterruptedJumpCannotTakeOverAnotherChat() {
        val asked = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<JsonElement>()
        var calls = 0
        val otherApproval = row(219).copy(botId = "other", kind = "permission")
        withStore(query = { calls++; asked.complete(Unit); reply.await() }) {
            val first = startJump(waitingFor(row(299)))
            val old = requireNotNull(actions[historyKey(BOT)])
            asked.await()
            assertTrue(applyMirrorBatch(listOf(hello(220))))
            applyMirrorBatch(listOf(MirrorEvent.BotChanged(Bot(BOT, "Bot", rev = 1)),
                MirrorEvent.BotChanged(Bot("other", "Other", rev = 2)), MirrorEvent.EntryChanged(otherApproval)))
            openCard("other", waitingFor(otherApproval))
            val next = requireNotNull(state.value.cardRequest)
            refresh()
            reply.complete(page(row(210, rev = 290)))
            old.join()

            assertEquals(1, calls)
            assertEquals("other", state.value.selectedBot)
            assertFalse(takeCardRequest(first, found = false))
            assertSame(next, state.value.cardRequest)
            assertEquals(otherApproval, state.value.requestedCard(next))
        }
    }

    private fun AppStore.startJump(task: WorkTask): CardRequest {
        openCard(BOT, task)
        return requireNotNull(state.value.cardRequest).also { pageToCard(it) }
    }

    private suspend fun AppStore.mirrorHistory(): Pair<List<Long>, Boolean> = withContext(Dispatchers.IO) {
        val mirror = requireNotNull(database)
        mirror.snapshot(residency()).entries.map { it.seq } to mirror.historyComplete(BOT)
    }

    private fun withStore(query: suspend (JsonObject) -> JsonElement, test: suspend AppStore.() -> Unit) = runBlocking {
        withContext(Dispatchers.Main) {
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val local = LocalStore(app, "history-test-" + UUID.randomUUID())
            val computer = Computer("AAAAAAAAAAAAAAAAAAAAAA", "Computer", "")
            val parent = Job()
            val store = AppStore(app, local, computer, local.contextId, 0, parent, {}, {}, historyQuery = { query(it) })
            try {
                withTimeout(10_000) {
                    store.open()
                    store.applyMirrorBatch(listOf(hello(300), MirrorEvent.BotChanged(Bot(BOT, "Bot", rev = 1)),
                        MirrorEvent.EntryChanged(row(300))))
                    store.openBot(BOT)
                    store.refresh()
                    store.test()
                }
            } finally {
                store.retire(unregister = false)
                parent.cancel()
                withContext(Dispatchers.IO) { local.directory.deleteRecursively() }
            }
        }
    }

    private fun hello(rev: Long) = MirrorEvent.Hello("same-host", rev, JsonObject(emptyMap()), null)
    private fun JsonObject.before() = getValue("beforeSeq").jsonPrimitive.long
    private fun row(seq: Long, rev: Long = seq) = Entry("e-$seq", seq, BOT, rev = rev, kind = "user")
    private fun waitingFor(entry: Entry) = WorkTask("task", status = WorkStatus.NeedsYou, card = TaskCard(entry.id))
    private fun page(vararg rows: Entry) = buildJsonObject { put("entries", WireJson.encodeToJsonElement(rows.toList())) }

    private companion object {
        const val BOT = "bot"
    }
}

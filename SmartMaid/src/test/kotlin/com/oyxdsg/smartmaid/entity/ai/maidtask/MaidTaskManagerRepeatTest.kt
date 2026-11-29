package com.oyxdsg.smartmaid.entity.ai.maidtask

import com.google.gson.JsonObject
import com.oyxdsg.smartmaid.entity.SmartMaidEntity
import com.oyxdsg.smartmaid.entity.ai.maidtask.QueuedTask.QueueKind
import com.oyxdsg.smartmaid.entity.ai.maidtask.QueuedTask.State
import net.minecraft.nbt.CompoundTag
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MaidTaskManagerRepeatTest {
    private class Round(private val onStop: () -> Unit = {}) : MaidAITask("collect") {
        var stops = 0
        override fun canStart(maid: SmartMaidEntity) = true
        override fun start(maid: SmartMaidEntity) = Unit
        override fun tick(maid: SmartMaidEntity) = Unit
        override fun isDone() = true
        override fun result() = "done"
        override fun forceStop(maid: SmartMaidEntity?) { stops++; onStop() }
    }

    private fun restored(factory: MaidTaskManager.TaskFactory): MaidTaskManager {
        val original = MaidTaskManager(null)
        assertTrue(original.enqueueTask(Round(), "repeat", "collect", JsonObject(), QueueKind.LONG, false, "Collect").ok)
        val manager = MaidTaskManager(null)
        val tag = CompoundTag().also(original::saveToTag)
        assertEquals(1, manager.loadFromTag(tag, factory))
        return manager
    }

    @Test
    fun `completed long round retains the same entry and schedules a fresh runtime`() {
        val initial = Round()
        val fresh = Round()
        var creations = 0
        val manager = restored { _, _, _, _ -> if (++creations == 1) initial else fresh }
        val entry = manager.queue().peekNext()!!
        entry.runAttempts = 1
        entry.progress = JsonObject().apply { addProperty("cursor", 9) }
        manager.queue().startNext(1)
        val short = QueuedTask("short", QueueKind.SHORT, "test")
        val otherLong = QueuedTask("other", QueueKind.LONG, "test")
        manager.queue().enqueue(short, false)
        manager.queue().enqueue(otherLong, false)

        manager.completeCurrent(initial, entry, State.DONE, "done")

        assertTrue(manager.hasRuntimeTask("repeat"), "a completed long item must still have its next runtime")
        assertEquals(1, initial.stops)
        assertEquals(2, creations)
        assertSame(short, manager.queue().peekNext())
        assertEquals(listOf(entry, otherLong), manager.queue().longItems())
        assertEquals(1, entry.runAttempts())
        assertNull(entry.progress())
        manager.tick() // Real scheduler discards the synthetic short item (no runtime), then selects the long round.
        assertSame(entry, manager.queue().current())
        assertSame(fresh, manager.currentTask())
        assertEquals(2, entry.runAttempts())
    }

    @Test
    fun `stop callback cannot finish a different current item`() {
        lateinit var manager: MaidTaskManager
        lateinit var initial: Round
        initial = Round {
            if (initial.stops == 1) {
                manager.cancel()
                manager.queue().startNext(2)
            }
        }
        manager = restored { _, _, _, _ -> initial }
        val entry = manager.queue().startNext(1)!!
        val next = Round()
        assertTrue(manager.enqueueTask(next, "following", "test", JsonObject(), QueueKind.SHORT, false, null).ok)
        manager.completeCurrent(initial, entry, State.DONE, "done")
        assertEquals(1, initial.stops)
        assertEquals(State.CANCELLED, entry.state())
        assertEquals("following", manager.queue().current()?.id())
        assertSame(next, manager.currentTask())
    }

    @Test
    fun `failed stop ends the round once and does not rebuild`() {
        val initial = Round { error("ordinary stop failure") }
        var creations = 0
        val manager = restored { _, _, _, _ -> creations++; initial }
        val entry = manager.queue().startNext(1)!!
        manager.executeTaskTick(initial, entry) {
            manager.completeCurrent(initial, entry, State.DONE, "done")
        }
        assertEquals(State.FAILED, entry.state())
        assertEquals(1, initial.stops)
        assertEquals(1, creations)
        assertFalse(manager.hasRuntimeTask("repeat"))
    }

    @Test
    fun `a missing replacement fails rather than publishing a dead queue entry`() {
        val initial = Round()
        var creations = 0
        val manager = restored { _, _, _, _ -> if (++creations == 1) initial else null }
        val entry = manager.queue().startNext(1)!!
        manager.completeCurrent(initial, entry, State.DONE, "done")
        assertEquals(State.FAILED, entry.state())
        assertFalse(manager.hasRuntimeTask("repeat"))
        assertTrue(manager.queue().longItems().isEmpty())
    }

    @Test
    fun `the fourth non-resumable round remains ineligible`() {
        val manager = restored { _, _, _, _ -> Round() }
        val entry = manager.queue().startNext(1)!!
        entry.runAttempts = 3
        manager.completeCurrent(manager.currentTask()!!, entry, State.DONE, "done")
        assertTrue(manager.hasRuntimeTask("repeat"), "the repeat must reach the retry-limit check with a runtime")
        manager.tick()
        assertEquals(State.SKIPPED, entry.state())
        assertEquals(4, entry.runAttempts())
        assertFalse(manager.hasRuntimeTask("repeat"))
    }
}

package com.oyxdsg.smartmaid.entity.ai.maidtask

import com.google.gson.JsonObject
import com.oyxdsg.smartmaid.entity.SmartMaidEntity
import com.oyxdsg.smartmaid.entity.ai.maidtask.QueuedTask.QueueKind
import com.oyxdsg.smartmaid.entity.ai.maidtask.QueuedTask.State
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MaidTaskManagerRepeatTest {
    private class Round(private val done: Boolean = true, private val onStop: () -> Unit = {}) : MaidAITask("collect") {
        var stops = 0
        var starts = 0
        override fun canStart(maid: SmartMaidEntity) = true
        override fun start(maid: SmartMaidEntity) { starts++ }
        override fun tick(maid: SmartMaidEntity) = Unit
        override fun isDone() = done
        override fun result() = "done"
        override fun forceStop(maid: SmartMaidEntity?) { stops++; onStop() }
    }

    private fun restored(
        driver: MaidTaskManager.TaskDriver? = null,
        factory: MaidTaskManager.TaskFactory
    ): MaidTaskManager {
        val original = MaidTaskManager(null)
        val originalTask = Round(done = false)
        assertTrue(original.enqueueTask(originalTask, "repeat", "collect", JsonObject(), QueueKind.LONG, false, "Collect").ok)
        original.tick()
        val manager = MaidTaskManager(null, driver)
        val tag = CompoundTag().also(original::saveToTag)
        assertEquals(1, manager.loadFromTag(tag, factory))
        return manager
    }

    @Test
    fun `completed long round retains the same entry and schedules a fresh runtime`() {
        val initial = Round(done = false)
        val fresh = Round(done = false)
        var creations = 0
        val events = mutableListOf<String>()
        val started = mutableListOf<MaidAITask>()
        val driver = object : MaidTaskManager.TaskDriver {
            override fun canStart(task: MaidAITask): Boolean {
                events.add("check:${task.taskId()}")
                return true
            }
            override fun start(task: MaidAITask) {
                events.add("start:${task.taskId()}")
                started.add(task)
            }
            override fun tick(task: MaidAITask) { events.add("tick:${task.taskId()}") }
        }
        creations = 1 // Initial runtime is supplied directly; the first rebuild must return fresh.
        val manager = MaidTaskManager(null, driver)
        assertTrue(manager.enqueueTask(
            initial, "repeat", "collect", JsonObject(), QueueKind.LONG, false, "Collect",
            null, null, MaidTaskManager.PRIORITY_DEFAULT
        ) { if (++creations == 1) initial else fresh }.ok)
        val entry = manager.queue().peekNext()!!
        entry.runAttempts = 1
        entry.progress = JsonObject().apply { addProperty("cursor", 9) }
        manager.queue().startNext(1)
        val shortTask = Round(done = false)
        val otherLong = QueuedTask("other", QueueKind.LONG, "test")
        assertTrue(manager.enqueueTask(shortTask, "short", "test", JsonObject(), QueueKind.SHORT, false, null).ok)
        manager.queue().enqueue(otherLong, false)

        manager.completeCurrent(initial, entry, State.DONE, "done")

        assertTrue(manager.hasRuntimeTask("repeat"), "a completed long item must still have its next runtime")
        assertEquals(1, initial.stops)
        assertEquals(2, creations)
        assertEquals("short", manager.queue().peekNext()?.id())
        assertEquals(listOf(entry, otherLong), manager.queue().longItems())
        assertEquals(1, entry.runAttempts())
        assertNull(entry.progress())
        manager.tick() // The real scheduler gives SHORT priority, then the next tick starts the fresh LONG runtime.
        assertSame(shortTask, manager.currentTask())
        manager.cancel()
        manager.tick()
        assertSame(entry, manager.queue().current())
        assertSame(fresh, manager.currentTask())
        assertSame(fresh, started.last(), "the replacement must be started through the real scheduler")
        assertEquals(2, entry.runAttempts())
        assertEquals(
            listOf("check:collect", "start:collect", "tick:collect", "check:collect", "start:collect", "tick:collect"),
            events
        )
    }

    @Test
    fun `reentrant pause during completion cannot strand the long entry`() {
        lateinit var manager: MaidTaskManager
        val fresh = Round(done = false)
        lateinit var initial: Round
        initial = Round(onStop = { manager.pauseCurrent() })
        var factoryCalls = 0
        manager = restored { _, _, _, _ ->
            factoryCalls++
            if (factoryCalls == 1) initial else fresh
        }
        val entry = manager.queue().startNext(1)!!

        manager.completeCurrent(initial, entry, State.DONE, "done")

        assertNull(manager.queue().current())
        assertEquals(State.QUEUED, entry.state())
        assertSame(entry, manager.queue().longItems().first())
        assertTrue(manager.hasRuntimeTask(entry.id()))
        manager.tick()
        assertSame(fresh, manager.currentTask())
    }

    @Test
    fun `immediate task id allocation skips queued caller ids`() {
        val manager = MaidTaskManager(null)
        assertTrue(manager.enqueueTask(Round(), "solo-1", "collect", JsonObject(), QueueKind.SHORT, false, null).ok)

        assertEquals("solo-2", manager.allocateSoloId())
    }

    @Test
    fun `restore preserves the saved current plus full short queue capacity`() {
        val saved = CompoundTag().apply {
            putInt("version", MaidTaskManager.TASKS_VERSION)
            put("longTerm", ListTag())
            put("shortTerm", ListTag().apply {
                repeat(MaidTaskQueue.SHORT_CAPACITY + 1) { index ->
                    add(CompoundTag().apply {
                        putString("id", "saved-$index")
                        putString("cmd", "collect")
                        putString("params", "{}")
                    })
                }
            })
        }
        val manager = MaidTaskManager(null)

        assertEquals(MaidTaskQueue.SHORT_CAPACITY + 1, manager.loadFromTag(saved) { _, _, _, _ -> Round(done = false) })

        assertEquals("saved-0", manager.queue().current()?.id())
        assertEquals(MaidTaskQueue.SHORT_CAPACITY, manager.queue().shortSize())
        val roundTrip = CompoundTag().also(manager::saveToTag)
        assertEquals(MaidTaskQueue.SHORT_CAPACITY + 1, roundTrip.getListOrEmpty("shortTerm").size)
    }

    @Test
    fun `restore remaps duplicate legacy ids instead of discarding reconstructible tasks`() {
        val saved = CompoundTag().apply {
            putInt("version", MaidTaskManager.TASKS_VERSION)
            put("longTerm", ListTag())
            put("shortTerm", ListTag().apply {
                repeat(2) {
                    add(CompoundTag().apply {
                        putString("id", "menu")
                        putString("cmd", "collect")
                        putString("params", "{}")
                    })
                }
            })
        }
        val manager = MaidTaskManager(null)

        assertEquals(2, manager.loadFromTag(saved) { _, _, _, _ -> Round(done = false) })

        val entries = manager.queue().shortItems()
        assertEquals(2, entries.map { it.id() }.distinct().size)
        assertTrue(entries.all { manager.hasRuntimeTask(it.id()) })
    }

    @Test
    fun `restore isolates ordinary factory exceptions to their own entry`() {
        val saved = CompoundTag().apply {
            putInt("version", MaidTaskManager.TASKS_VERSION)
            put("longTerm", ListTag())
            put("shortTerm", ListTag().apply {
                for (cmd in listOf("bad", "collect")) add(CompoundTag().apply {
                    putString("id", cmd)
                    putString("cmd", cmd)
                    putString("params", "{}")
                })
            })
        }
        val manager = MaidTaskManager(null)

        assertEquals(1, manager.loadFromTag(saved) { _, cmd, _, _ ->
            if (cmd == "bad") error("invalid saved parameters")
            Round(done = false)
        })

        assertEquals(listOf("collect"), manager.queue().shortItems().map { it.id() })
        assertTrue(manager.hasRuntimeTask("collect"))
    }

    @Test
    fun `duplicate id is rejected and cannot replace the original runtime`() {
        val manager = MaidTaskManager(null)
        val first = Round()
        val second = Round()
        assertTrue(manager.enqueueTask(first, "menu", "collect", JsonObject(), QueueKind.SHORT, false, null).ok)
        val rejected = manager.enqueueTask(second, "menu", "test", JsonObject(), QueueKind.SHORT, false, null)
        assertFalse(rejected.ok)
        assertEquals("duplicate_id", rejected.reason)
        assertEquals(1, manager.queue().shortSize())
        manager.queue().startNext(1)
        assertSame(first, manager.currentTask())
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

package com.oyxdsg.smartmaid.entity.ai.maidtask

import com.google.gson.JsonObject
import com.oyxdsg.smartmaid.entity.SmartMaidEntity
import com.oyxdsg.smartmaid.entity.ai.maidtask.QueuedTask.QueueKind
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MaidTaskManagerLifecycleTest {
    private class Task(id: String, private val throwOnStop: Boolean = false) : MaidAITask(id) {
        var stops = 0
        var suspends = 0
        override fun canStart(maid: SmartMaidEntity) = true
        override fun start(maid: SmartMaidEntity) = Unit
        override fun tick(maid: SmartMaidEntity) = Unit
        override fun isDone() = false
        override fun result() = "ok"
        override fun forceStop(maid: SmartMaidEntity?) {
            stops++
            if (throwOnStop) error("stop failed")
        }
        override fun onSuspend() { suspends++ }
    }

    private fun MaidTaskManager.add(task: Task, kind: QueueKind, group: String = "test") {
        val id = task.taskId()
        assertTrue(enqueueTask(task, id, id, JsonObject(), kind, false, null, group, null, 0).ok)
    }

    @Test
    fun `stopping an unstarted entry has no global stop side effect`() {
        val manager = MaidTaskManager(null)
        val running = Task("running")
        val waiting = Task("waiting", throwOnStop = true)
        manager.add(running, QueueKind.SHORT)
        manager.add(waiting, QueueKind.LONG)
        manager.queue().startNext(1)

        assertTrue(manager.stopTask("waiting"))
        assertEquals(0, waiting.stops)
        assertFalse(manager.stopTask("waiting"))
        assertEquals("running", manager.queue().current()?.id())
        assertEquals(0, running.stops)
    }

    private class Driver(private val events: MutableList<String> = mutableListOf(), private val refuse: String? = null) : MaidTaskManager.TaskDriver {
        override fun canStart(task: MaidAITask): Boolean {
            events.add("check:${task.taskId()}")
            return task.taskId() != refuse
        }
        override fun start(task: MaidAITask) { events.add("start:${task.taskId()}") }
        override fun tick(task: MaidAITask) { events.add("tick:${task.taskId()}") }
    }

    @Test
    fun `promotion suspends current before starting and resumes the same runtime`() {
        val events = mutableListOf<String>()
        val manager = MaidTaskManager(null, Driver(events))
        val a = Task("a")
        val b = Task("b")
        manager.add(a, QueueKind.LONG)
        manager.add(b, QueueKind.LONG)
        manager.tick()
        val aEntry = manager.queue().current()!!
        assertEquals("b", manager.promoteTask("b")?.id())
        assertEquals(1, a.suspends)
        assertSame(b, manager.currentTask())
        assertSame(aEntry, manager.promoteTask("a"))
        assertSame(a, manager.currentTask())
        manager.tick()
        assertEquals(listOf("check:a", "start:a", "tick:a", "check:b", "start:b", "tick:a"), events)
        assertEquals(1, b.suspends)
    }

    @Test
    fun `rejected promotion restores the interrupted task without dispatching other work`() {
        val events = mutableListOf<String>()
        val manager = MaidTaskManager(null, Driver(events, refuse = "bad"))
        val a = Task("a")
        manager.add(a, QueueKind.SHORT)
        manager.add(Task("other"), QueueKind.SHORT)
        manager.add(Task("bad"), QueueKind.LONG)
        manager.tick()
        val original = manager.queue().current()
        assertNull(manager.promoteTask("bad"))
        assertSame(original, manager.queue().current())
        assertEquals(listOf("other"), manager.queue().shortItems().map { it.id() })
        assertEquals(listOf("check:a", "start:a", "tick:a", "check:bad"), events)
    }

    @Test
    fun `stop group removes matching paused and current runtimes even when a stop fails`() {
        val manager = MaidTaskManager(null, Driver())
        val paused = Task("paused")
        val current = Task("current", throwOnStop = true)
        val pending = Task("pending", throwOnStop = true)
        val other = Task("other")
        manager.add(paused, QueueKind.SHORT)
        manager.add(current, QueueKind.LONG)
        manager.add(pending, QueueKind.LONG)
        manager.add(other, QueueKind.SHORT, "different")
        manager.tick()
        assertNotNull(manager.promoteTask("current"))
        assertEquals(3, manager.stopGroup("test"))
        assertEquals(0, manager.stopGroup("test"))
        assertEquals(1, paused.stops)
        assertEquals(1, current.stops)
        assertEquals(0, pending.stops)
        manager.tick()
        assertSame(other, manager.currentTask())
        assertEquals(0, other.stops)
    }

    @Test
    fun `promotion without a start context does not replace the current entry`() {
        val manager = MaidTaskManager(null)
        val running = Task("running")
        val waiting = Task("waiting")
        manager.add(running, QueueKind.SHORT)
        manager.add(waiting, QueueKind.LONG)
        val original = manager.queue().startNext(1)

        assertNull(manager.promoteTask("waiting"))
        assertSame(original, manager.queue().current())
        assertEquals(listOf("waiting"), manager.queue().longItems().map { it.id() })
    }
}

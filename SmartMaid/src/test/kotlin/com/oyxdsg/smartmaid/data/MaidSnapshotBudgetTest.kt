package com.oyxdsg.smartmaid.data

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.oyxdsg.smartmaid.entity.ai.maidtask.MaidTaskQueue
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.NbtAccounter
import net.minecraft.nbt.NbtIo
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class MaidSnapshotBudgetTest {
    @TempDir lateinit var dir: Path

    @Test
    fun measuresFullComponentInventoryAndPersistedQueues() {
        val fixture = dir.resolve("full.dat")
        val expected = fullSnapshot()
        NbtIo.writeCompressed(expected, fixture)
        val accounter = NbtAccounter.create(MaidDataFiles.SNAPSHOT_NBT_BUDGET)
        assertEquals(expected, MaidDataFiles.readSnapshot(fixture, accounter))
        println("SmartMaid representative full snapshot NbtAccounter usage: ${accounter.usage} bytes")
        assertTrue(accounter.usage <= MaidDataFiles.SNAPSHOT_NBT_BUDGET / 2, "Keep at least 2× headroom")
    }

    @Test
    fun rejectsCompressedSnapshotOverAllocationBudget() {
        val file = dir.resolve("oversized.dat")
        NbtIo.writeCompressed(CompoundTag().apply {
            put("equipment", ListTag())
            put("inventory", ListTag())
            putByteArray("padding", ByteArray(MaidDataFiles.SNAPSHOT_NBT_BUDGET.toInt()))
        }, file)
        assertThrows(RuntimeException::class.java) { MaidDataFiles.readSnapshot(file) }
    }

    @Test
    fun rejectsWrongSectionTypeWithoutDecodingItems() {
        val file = dir.resolve("wrong-section.dat")
        NbtIo.writeCompressed(CompoundTag().apply {
            put("equipment", ListTag())
            putString("inventory", "not a list")
        }, file)
        assertThrows(IOException::class.java) { MaidDataFiles.readSnapshot(file) }
    }

    @Test
    fun vanishedOrCorruptSelectedSourceIsNotAnEmptySummon() {
        val owner = java.util.UUID.randomUUID()
        val old = java.util.UUID.randomUUID()
        val fresh = java.util.UUID.randomUUID()
        val source = java.nio.file.Files.writeString(MaidDataFiles.dataFile(dir, owner, old), "not gzip")
        java.nio.file.Files.writeString(dir.resolve("$owner.dat"), "stale world legacy")
        MaidDataFiles.selectSnapshot(dir, owner, old)
        val plan = MaidDataFiles.resolveSummon(dir, dir, owner, fresh)
        MaidDataFiles.stageSummon(plan).use { prepared ->
            assertThrows(IOException::class.java) { MaidDataFiles.readSnapshot(prepared.readPath!!) }
        }
        MaidDataFiles.stageSummon(plan) { _, _ ->
            java.nio.file.Files.delete(source)
            throw IOException("source removed before copy")
        }.use { prepared ->
            assertEquals(source, prepared.readPath)
            assertThrows(IOException::class.java) { MaidDataFiles.readSnapshot(prepared.readPath!!) }
        }
        assertTrue(java.nio.file.Files.notExists(MaidDataFiles.dataFile(dir, owner, fresh)))
        assertEquals(old.toString(), java.nio.file.Files.readString(dir.resolve("$owner.latest")))
    }

    @Test
    fun incompleteRootDoesNotReachInsertionOrAdvanceSelection() {
        val owner = java.util.UUID.randomUUID()
        val old = java.util.UUID.randomUUID()
        val fresh = java.util.UUID.randomUUID()
        val source = MaidDataFiles.dataFile(dir, owner, old)
        val pointer = dir.resolve("$owner.latest")
        NbtIo.writeCompressed(CompoundTag(), source)
        MaidDataFiles.selectSnapshot(dir, owner, old)
        for (incomplete in listOf(CompoundTag(), CompoundTag().apply { put("equipment", ListTag()) })) {
            NbtIo.writeCompressed(incomplete, source)
            var inserted = false
            val plan = MaidDataFiles.resolveSummon(dir, dir, owner, fresh)
            MaidDataFiles.stageSummon(plan).use { prepared ->
                assertThrows(IOException::class.java) {
                    MaidDataFiles.summonTransaction(
                        prepared,
                        read = { path -> MaidDataFiles.readSnapshot(path) },
                        insert = { inserted = true; true },
                        rollback = {},
                        commit = { error("unexpected commit") }
                    )
                }
            }
            assertTrue(!inserted)
            assertEquals(old.toString(), java.nio.file.Files.readString(pointer))
            assertTrue(java.nio.file.Files.notExists(MaidDataFiles.dataFile(dir, owner, fresh)))
        }
    }

    @Test
    fun invalidNewCandidateLeavesReadablePredecessorAndRollsBackInsertion() {
        val owner = java.util.UUID.randomUUID()
        val old = java.util.UUID.randomUUID()
        val fresh = java.util.UUID.randomUUID()
        val source = MaidDataFiles.dataFile(dir, owner, old)
        val pointer = dir.resolve("$owner.latest")
        val expected = CompoundTag().apply { put("equipment", ListTag()); put("inventory", ListTag()) }
        NbtIo.writeCompressed(expected, source)
        MaidDataFiles.selectSnapshot(dir, owner, old)
        val originalBytes = java.nio.file.Files.readAllBytes(source)
        val plan = MaidDataFiles.resolveSummon(dir, dir, owner, fresh)
        val writers: List<(Path) -> Unit> = listOf(
            { java.nio.file.Files.writeString(it, "not gzip") },
            { scratch -> NbtIo.writeCompressed(expected.copy().apply {
                putByteArray("padding", ByteArray(MaidDataFiles.SNAPSHOT_NBT_BUDGET.toInt()))
            }, scratch) }
        )
        for (write in writers) {
            var active = 0
            MaidDataFiles.stageSummon(plan) { _, _ -> throw IOException("force fresh candidate") }.use { prepared ->
                assertThrows(Exception::class.java) {
                    MaidDataFiles.summonTransaction(
                        prepared,
                        read = { path -> MaidDataFiles.readSnapshot(path) },
                        insert = { active++; true },
                        rollback = { active-- },
                        commit = {
                            MaidDataFiles.publishSummon(owner, fresh, prepared, write = write)
                        }
                    )
                }
            }
            assertEquals(0, active)
            assertEquals(old.toString(), java.nio.file.Files.readString(pointer))
            assertEquals(expected, MaidDataFiles.readSnapshot(source))
            assertTrue(originalBytes.contentEquals(java.nio.file.Files.readAllBytes(source)))
            assertEquals(setOf(source, pointer), java.nio.file.Files.list(dir).use { it.toList().toSet() })
        }
    }

    @Test
    fun routineSnapshotReplacementRejectsOversizeAndPreservesPreviousBytes() {
        val owner = java.util.UUID.randomUUID()
        val target = MaidDataFiles.dataFile(dir, owner, java.util.UUID.randomUUID())
        val original = CompoundTag().apply { put("equipment", ListTag()); put("inventory", ListTag()) }
        NbtIo.writeCompressed(original, target)
        val before = java.nio.file.Files.readAllBytes(target)
        val oversized = original.copy().apply {
            putByteArray("padding", ByteArray(MaidDataFiles.SNAPSHOT_NBT_BUDGET.toInt()))
        }

        assertThrows(RuntimeException::class.java) {
            MaidDataFiles.replaceValidatedSnapshot(target) { candidate -> NbtIo.writeCompressed(oversized, candidate) }
        }

        assertTrue(before.contentEquals(java.nio.file.Files.readAllBytes(target)))
        assertEquals(original, MaidDataFiles.readSnapshot(target))
    }

    private fun fullSnapshot(): CompoundTag {
        fun stack(type: String, fixtureId: String, count: Int = 1, contents: ListTag? = null) = CompoundTag().apply {
            putString("id", "minecraft:$type")
            putInt("count", count)
            put("components", CompoundTag().apply {
                put("minecraft:custom_data", CompoundTag().apply {
                    putString("fixtureId", fixtureId)
                    putString("notes", "A sample entry from a mapmaker's expedition journal. ".repeat(20))
                })
                contents?.let { put("minecraft:container", it) }
            })
        }
        fun inventoryStack(slot: Int): CompoundTag = when (slot) {
            36 -> stack("diamond_helmet", "helmet")
            37 -> stack("diamond_chestplate", "chestplate")
            38 -> stack("diamond_leggings", "leggings")
            39 -> stack("diamond_boots", "boots")
            40 -> stack("shield", "shield")
            else -> stack("shulker_box", "box-$slot", contents = ListTag().apply {
                repeat(27) { index -> add(CompoundTag().apply {
                    putInt("slot", index)
                    put("item", stack("paper", "box-$slot-entry-$index", 64))
                }) }
            })
        }
        val inventory = ListTag()
        val equipment = ListTag()
        val equipmentSlots = mapOf(0 to "mainhand", 36 to "head", 37 to "chest", 38 to "legs", 39 to "feet", 40 to "offhand")
        for (slot in 0..40) {
            val encoded = inventoryStack(slot)
            inventory.add(CompoundTag().apply { putInt("slot", slot); put("item", encoded) })
            equipmentSlots[slot]?.let { name ->
                equipment.add(CompoundTag().apply { putString("slot", name); put("item", encoded) })
            }
        }
        fun queue(count: Int, cmd: String) = ListTag().apply {
            repeat(count) { index ->
                val positions = JsonArray().apply {
                    repeat(64) { y -> add(JsonObject().apply { addProperty("x", index); addProperty("y", y); addProperty("z", 0) }) }
                }
                add(CompoundTag().apply {
                    putString("id", "$cmd-$index")
                    putString("cmd", cmd)
                    putString("name", "$cmd/$index")
                    putString("params", if (cmd == "build") "{\"x\":$index,\"y\":64,\"z\":0,\"height\":64}" else "{\"range\":32}")
                    putInt("priority", 0)
                    putInt("interrupts", 1)
                    putInt("attempts", 2)
                    if (cmd == "build") putString("progress", "{\"version\":1,\"index\":16,\"outOfBlock\":false,\"positions\":$positions}")
                })
            }
        }
        return CompoundTag().apply {
            put("equipment", equipment)
            put("inventory", inventory)
            put("tasks", CompoundTag().apply {
                putInt("version", 1)
                putLong("lastTick", 1200)
                put("shortTerm", queue(MaidTaskQueue.SHORT_CAPACITY + 1, "build"))
                put("longTerm", queue(MaidTaskQueue.LONG_CAPACITY, "guard"))
            })
        }
    }
}

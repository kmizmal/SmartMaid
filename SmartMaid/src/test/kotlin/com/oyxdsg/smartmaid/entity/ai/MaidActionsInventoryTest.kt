package com.oyxdsg.smartmaid.entity.ai

import net.minecraft.SharedConstants
import net.minecraft.core.Holder
import net.minecraft.core.component.DataComponentMap
import net.minecraft.core.component.DataComponents
import net.minecraft.server.Bootstrap
import net.minecraft.world.SimpleContainer
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test

class MaidActionsInventoryTest {
    companion object {
        @JvmStatic
        @BeforeAll
        fun bootstrap() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }
    }

    // Bind only the fixture holders' real stack-size components: registry holders have
    // no components in a plain JVM test before the server loads its data packs.
    private fun stack(item: Item, count: Int = 1, max: Int = 64): ItemStack =
        ItemStack(Holder.direct(item, DataComponentMap.builder()
            .set(DataComponents.MAX_STACK_SIZE, max).build()), count)

    private fun fullInventory(): SimpleContainer = SimpleContainer(41).also { inv ->
        inv.setItem(0, stack(Items.STONE, 32))
        inv.setItem(1, stack(Items.STONE, 64))
        for (i in 2 until 36) inv.setItem(i, stack(Items.IRON_SWORD, max = 1))
    }

    private fun stoneCount(inv: SimpleContainer): Int = (0 until 36).sumOf {
        val stack = inv.getItem(it)
        if (stack.`is`(Items.STONE)) stack.count else 0
    }

    @Test
    fun `full backpack store preserves the source stack and total count`() {
        val inv = fullInventory()
        MaidActions.storeMainHand(inv) { start ->
            MaidInventoryTidy.tidy(inv, start) { error("No junk expected") }.freed()
        }
        assertEquals(96, stoneCount(inv), "storing must not overwrite stones merged into source slot 0")
        assertEquals(32, inv.getItem(0).count)
        assertEquals(64, inv.getItem(1).count)
    }

    @Test
    fun `empty slot insertion never uses the excluded main hand`() {
        val inv = fullInventory()
        inv.setItem(0, ItemStack.EMPTY)
        val left = MaidActions.storeToBackpack(inv, stack(Items.STONE, 32), 1) { false }
        assertEquals(32, left.count)
        assertTrue(inv.getItem(0).isEmpty)
        assertEquals(64, inv.getItem(1).count)
    }

    @Test
    fun `store retries after destination stacks merge without touching source`() {
        val inv = fullInventory()
        inv.setItem(0, stack(Items.STONE, 32))
        inv.setItem(1, stack(Items.DIRT, 32))
        inv.setItem(2, stack(Items.DIRT, 32))
        var tidyCalls = 0
        MaidActions.storeMainHand(inv) { start ->
            tidyCalls++
            assertEquals(1, start)
            assertEquals(32, inv.getItem(0).count)
            val result = MaidInventoryTidy.tidy(inv, start) { error("No junk expected") }
            assertEquals(32, inv.getItem(0).count)
            result.freed()
        }
        assertEquals(1, tidyCalls)
        assertTrue(inv.getItem(0).isEmpty)
        assertEquals(64, inv.getItem(1).count)
        assertTrue(inv.getItem(2).`is`(Items.STONE))
        assertEquals(32, inv.getItem(2).count)
        assertEquals(32, stoneCount(inv))
    }

    @Test
    fun `partial store leaves exactly the uninserted source count`() {
        val inv = fullInventory()
        inv.setItem(1, stack(Items.STONE, 48))
        MaidActions.storeMainHand(inv) { false }
        assertEquals(80, stoneCount(inv))
        assertEquals(16, inv.getItem(0).count)
        assertEquals(64, inv.getItem(1).count)
    }

    @Test
    fun `ordinary insertion still uses slot zero`() {
        val inv = SimpleContainer(41)
        val left = MaidActions.storeToBackpack(inv, stack(Items.STONE, 32), 0) { false }
        assertTrue(left.isEmpty)
        assertEquals(32, inv.getItem(0).count)
    }
}

package com.oyxdsg.smartmaid.data

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.NbtAccounter
import net.minecraft.nbt.NbtIo
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/** World-local snapshots, not durable claims that an entity is alive. Called on the server thread. */
object MaidDataFiles {
    @JvmStatic
    fun dataFile(dir: Path, owner: UUID, maidId: UUID): Path = dir.resolve("$owner-$maidId.dat")

    private fun selection(dir: Path, owner: UUID): Path = dir.resolve("$owner.latest")

    private fun attributesOrAbsent(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    internal fun hasData(file: Path): Boolean = attributesOrAbsent(file)?.let { it.isRegularFile && it.size() > 0L } == true

    // The 26.2 full component-inventory/queue fixture accounts for 3,357,198 bytes in
    // MaidSnapshotBudgetTest. 8 MiB is ~2.5× that; this is accounted NBT, not compressed size.
    internal const val SNAPSHOT_NBT_BUDGET = 8L * 1024 * 1024

    internal fun readSnapshot(path: Path, accounter: NbtAccounter = NbtAccounter.create(SNAPSHOT_NBT_BUDGET)): CompoundTag {
        val tag = NbtIo.readCompressed(path, accounter)
        fun requireRecords(compound: CompoundTag, name: String): ListTag {
            val list = compound.get(name) ?: throw IOException("Missing snapshot section: $name")
            if (list !is ListTag || list.any { it !is CompoundTag }) throw IOException("Invalid snapshot section: $name")
            return list
        }
        // Both sections are always written by MaidDataManager.writeSnapshot; a file without them
        // cannot reconstruct a maid and must fail closed instead of producing an empty entity.
        requireRecords(tag, "equipment")
        requireRecords(tag, "inventory")
        val tasks = tag.get("tasks")
        if (tasks != null) {
            if (tasks !is CompoundTag) throw IOException("Invalid snapshot section: tasks")
            requireRecords(tasks, "longTerm")
            requireRecords(tasks, "shortTerm")
        }
        return tag
    }

    internal fun selectedSnapshotId(dir: Path, owner: UUID): UUID? {
        val index = selection(dir, owner)
        val attrs = attributesOrAbsent(index) ?: return null
        if (!attrs.isRegularFile || attrs.size() > 128) throw IOException("Invalid maid snapshot selection: $index")
        val maidId = try {
            val raw = Files.readString(index).trim()
            UUID.fromString(raw).also { require(it.toString().equals(raw, ignoreCase = true)) }
        } catch (e: IllegalArgumentException) {
            throw IOException("Invalid maid snapshot selection", e)
        }
        val selected = dataFile(dir, owner, maidId)
        if (!hasData(selected)) throw IOException("Missing selected maid snapshot: $selected")
        return maidId
    }

    internal data class SummonPlan(val target: Path, val previous: UUID?, val source: Path?)

    internal data class PreparedSummon(
        val plan: SummonPlan, val staged: Path?, val copyFailure: IOException?
    ) : AutoCloseable {
        val readPath: Path? get() = staged ?: plan.source

        override fun close() {
            staged?.let { Files.deleteIfExists(it) }
        }
    }

    internal fun resolveSummon(dir: Path, legacyDir: Path, owner: UUID, maidId: UUID): SummonPlan {
        val previous = selectedSnapshotId(dir, owner)
        val source = if (previous != null) dataFile(dir, owner, previous) else legacySource(dir, legacyDir, owner)
        if (source != null && !hasData(source)) throw IOException("Unreadable maid snapshot: $source")
        return SummonPlan(dataFile(dir, owner, maidId), previous, source)
    }

    internal fun stageSummon(
        plan: SummonPlan,
        copy: (Path, Path) -> Unit = { source, staged -> Files.copy(source, staged, REPLACE_EXISTING) }
    ): PreparedSummon {
        val source = plan.source ?: return PreparedSummon(plan, null, null)
        var staged: Path? = null
        try {
            Files.createDirectories(plan.target.parent)
            staged = Files.createTempFile(plan.target.parent, plan.target.fileName.toString(), ".tmp")
            copy(source, staged)
            return PreparedSummon(plan, staged, null)
        } catch (e: IOException) {
            staged?.let {
                try { Files.deleteIfExists(it) } catch (cleanup: IOException) { e.addSuppressed(cleanup) }
            }
            return PreparedSummon(plan, null, e)
        }
    }

    /** Read/validate the pinned source before any entity insertion, then run the insert/commit transaction. */
    internal fun summonTransaction(
        prepared: PreparedSummon,
        read: (Path) -> Unit,
        insert: () -> Boolean,
        rollback: () -> Unit,
        commit: () -> Unit
    ): Boolean {
        prepared.readPath?.let(read)
        return finishSummon(insert, rollback, commit)
    }

    internal fun finishSummon(insert: () -> Boolean, rollback: () -> Unit, commit: () -> Unit): Boolean {
        try {
            if (insert()) {
                commit()
                return true
            }
        } catch (e: Exception) {
            try { rollback() } catch (cleanup: Exception) { e.addSuppressed(cleanup) }
            throw e
        }
        rollback()
        return false
    }

    /** Commit only after insertion. Never replace a pre-existing UUID target or roll back the pointer. */
    internal fun publishSummon(
        owner: UUID, maidId: UUID, prepared: PreparedSummon,
        write: (Path) -> Unit,
        publish: (Path, UUID, UUID) -> Unit = ::selectSnapshot
    ) {
        val (target, previous) = prepared.plan
        val dir = target.parent
        if (selectedSnapshotId(dir, owner) != previous) throw IOException("Maid snapshot selection changed")
        val staged = prepared.staged
        var fresh: Path? = null
        var installed = false
        try {
            val candidate = staged ?: run {
                Files.createDirectories(dir)
                Files.createTempFile(dir, target.fileName.toString(), ".tmp").also {
                    fresh = it
                    write(it)
                }
            }
            if (!hasData(candidate)) throw IOException("Cannot publish an empty maid snapshot")
            // A copied candidate was already read by the summon flow; a freshly written candidate has
            // not. Read it back under the same bounded account before it can replace history.
            if (staged == null) readSnapshot(candidate)
            // Same-directory move without REPLACE_EXISTING: an unrelated UUID collision is not ours to delete.
            Files.move(candidate, target)
            installed = true
            if (selectedSnapshotId(dir, owner) != previous) throw IOException("Maid snapshot selection changed")
            publish(dir, owner, maidId)
        } catch (e: Exception) {
            if (installed) {
                try { Files.deleteIfExists(target) } catch (cleanup: Exception) { e.addSuppressed(cleanup) }
            }
            fresh?.let {
                try { Files.deleteIfExists(it) } catch (cleanup: Exception) { e.addSuppressed(cleanup) }
            }
            throw e
        }
    }

    internal fun pruneSupersededSnapshots(
        dir: Path, owner: UUID, selected: UUID, previous: UUID?, protected: Set<UUID>
    ): List<Path> = pruneSupersededSnapshots(dir, owner, selected, previous, protected) { Files.deleteIfExists(it) }

    internal fun pruneSupersededSnapshots(
        dir: Path, owner: UUID, selected: UUID, previous: UUID?, protected: Set<UUID>, delete: (Path) -> Unit
    ): List<Path> {
        if (selectedSnapshotId(dir, owner) != selected ||
            !Files.isRegularFile(dataFile(dir, owner, selected), NOFOLLOW_LINKS)
        ) return emptyList()

        val failed = mutableListOf<Path>()
        Files.newDirectoryStream(dir, "$owner-*.dat").use { entries ->
            for (entry in entries) {
                val maidId = snapshotId(entry, owner) ?: continue
                if (maidId == selected || maidId == previous || maidId in protected ||
                    !Files.isRegularFile(entry, NOFOLLOW_LINKS)
                ) continue
                try {
                    delete(entry)
                } catch (_: IOException) {
                    failed.add(entry)
                } catch (_: SecurityException) {
                    failed.add(entry)
                }
            }
        }
        return failed
    }

    private fun snapshotId(file: Path, owner: UUID): UUID? {
        val name = file.fileName.toString()
        val rawId = name.removePrefix("$owner-").removeSuffix(".dat")
        if (rawId.length != 36) return null
        val id = try {
            UUID.fromString(rawId)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return id.takeIf { name == "$owner-$id.dat" }
    }

    private fun legacySource(dir: Path, legacyDir: Path, owner: UUID): Path? =
        sequenceOf(dir.resolve("$owner.dat"), legacyDir.resolve("$owner.dat"))
            .firstOrNull { attributesOrAbsent(it) != null }

    @JvmStatic
    fun migrateLegacy(dir: Path, legacyDir: Path, owner: UUID, maidId: UUID): Path =
        prepare(dataFile(dir, owner, maidId)) { legacySource(dir, legacyDir, owner) }

    @JvmStatic
    fun prepareSummon(dir: Path, legacyDir: Path, owner: UUID, maidId: UUID): Path {
        val plan = resolveSummon(dir, legacyDir, owner, maidId)
        return prepare(plan.target) { plan.source }
    }

    private inline fun prepare(target: Path, source: () -> Path?): Path {
        if (hasData(target)) return target
        val previous = source() ?: return target
        if (!hasData(previous)) throw IOException("Unreadable maid snapshot: $previous")
        replaceFile(target) { Files.copy(previous, it, REPLACE_EXISTING) }
        return target
    }

    @JvmStatic
    fun selectSnapshot(dir: Path, owner: UUID, maidId: UUID) {
        require(hasData(dataFile(dir, owner, maidId))) { "Cannot select an empty maid snapshot" }
        replaceFile(selection(dir, owner), requireAtomic = true) { Files.writeString(it, maidId.toString()) }
    }

    /** Validate a candidate snapshot under the bounded reader before replacing the selected file. */
    internal fun replaceValidatedSnapshot(target: Path, write: (Path) -> Unit) {
        replaceFile(target) { temp ->
            write(temp)
            readSnapshot(temp)
        }
    }

    internal inline fun replaceFile(target: Path, requireAtomic: Boolean = false, write: (Path) -> Unit) {
        Files.createDirectories(target.parent)
        val temp = Files.createTempFile(target.parent, target.fileName.toString(), ".tmp")
        try {
            write(temp)
            try {
                Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (e: AtomicMoveNotSupportedException) {
                // A failed non-atomic move leaves the destination state unspecified. Do not risk that for .latest.
                if (requireAtomic) throw e
                Files.move(temp, target, REPLACE_EXISTING)
            }
        } catch (e: Exception) {
            try { Files.deleteIfExists(temp) } catch (cleanup: Exception) { e.addSuppressed(cleanup) }
            throw e
        }
    }
}

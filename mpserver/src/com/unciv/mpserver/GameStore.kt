package com.unciv.mpserver

import com.unciv.logic.GameInfo
import com.unciv.logic.files.UncivFiles
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Durable state for one game, in data/games/<id>/:
 * - meta.json: request + seat tokens (rewritten when a seat is given out)
 * - save.txt: the Unciv save at the start of the current round, replaced atomically after each resolution
 * - result.json and result.previous.json: results on either side of the atomic save replacement
 * - frames.jsonl: one replay frame per round
 * - closed: present once the host gave the game up; it is not restored any more
 * - plans.jsonl: intents and commits for the open round, fsynced before they are acknowledged
 *
 * Recovery = load save.txt, re-apply plans.jsonl entries for that turn. A crash mid-resolution
 * therefore re-resolves the round from the pre-round save with every acknowledged plan intact.
 */
class GameStore(val dir: File) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val metaFile = File(dir, "meta.json")
    private val saveFile = File(dir, "save.txt")
    private val plansFile = File(dir, "plans.jsonl")
    private val resultFile = File(dir, "result.json")
    private val previousResultFile = File(dir, "result.previous.json")
    private val framesFile = File(dir, "frames.jsonl")

    init { dir.mkdirs() }

    fun writeMeta(meta: GameMeta) = atomicWrite(metaFile, json.encodeToString(GameMeta.serializer(), meta))

    /** Returns the save size in bytes. */
    fun writeSave(game: GameInfo): Int {
        val save = UncivFiles.gameInfoToString(game, forceZip = true)
        atomicWrite(saveFile, save)
        return save.length
    }

    fun appendPlan(entry: PlanLogEntry) {
        FileOutputStream(plansFile, true).use { out ->
            out.write((json.encodeToString(PlanLogEntry.serializer(), entry) + "\n").toByteArray())
            out.fd.sync()
        }
    }

    /** Keep the result matching save.txt until the new save is durable. A retry must not rotate it away. */
    fun writeResult(result: LastRound) {
        if (resultFor(resultFile, result.turn) != null)
            Files.move(resultFile.toPath(), previousResultFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        atomicWrite(resultFile, json.encodeToString(LastRound.serializer(), result))
    }

    fun readResult(gameTurn: Int): LastRound? =
        resultFor(resultFile, gameTurn) ?: resultFor(previousResultFile, gameTurn)

    private fun resultFor(file: File, gameTurn: Int): LastRound? =
        readable(file) { json.decodeFromString(LastRound.serializer(), it.readText()) }?.takeIf { it.turn == gameTurn - 1 }

    /** The save already advanced. Optional replay storage must never interrupt round cleanup. */
    fun appendFrame(frame: ReplayFrame) {
        try {
            RandomAccessFile(framesFile, "rw").use { file ->
                // A failed append can leave a partial line even without a server restart.
                if (file.length() > 0) {
                    file.seek(file.length() - 1)
                    if (file.read() != '\n'.code) file.write('\n'.code)
                }
                file.write((json.encodeToString(ReplayFrame.serializer(), frame) + "\n").toByteArray())
            }
        } catch (e: IOException) {
            System.err.println("Could not save replay frame ${frame.turn} in $dir: $e")
        }
    }

    /** Frames up to [gameTurn]. The replay is not worth failing a restart for, so damaged lines are skipped. */
    fun readFrames(gameTurn: Int): List<ReplayFrame> {
        val lines = readable(framesFile) { it.readText() } ?: return emptyList()
        return lines.lineSequence().filter { it.isNotBlank() }
            .mapNotNull { runCatching { json.decodeFromString(ReplayFrame.serializer(), it) }.getOrNull() }
            .filter { it.turn <= gameTurn }.associateBy { it.turn }.values.sortedBy { it.turn }
    }

    private fun <T> readable(file: File, read: (File) -> T): T? =
        if (!file.exists()) null else runCatching { read(file) }.onFailure { println("Ignoring unreadable $file: $it") }.getOrNull()

    fun markClosed() = atomicWrite(File(dir, CLOSED), "")

    companion object {
        private const val CLOSED = "closed"
        fun isClosed(dir: File) = File(dir, CLOSED).exists()
    }

    /** Called after the next round's save is on disk; stale entries are also filtered by turn on load. */
    fun clearPlans() { plansFile.delete() }

    fun load(): Triple<GameMeta, GameInfo, List<PlanLogEntry>>? {
        if (!metaFile.exists() || !saveFile.exists()) return null
        val meta = json.decodeFromString(GameMeta.serializer(), metaFile.readText())
        val game = UncivFiles.gameInfoFromString(saveFile.readText())
        val plans = readPlans().filter { it.turn == game.turns }
        return Triple(meta, game, plans)
    }

    /** Newline is the record boundary. Only an unfinished tail may be discarded after a crash. */
    private fun readPlans(): List<PlanLogEntry> {
        if (!plansFile.exists()) return emptyList()
        val bytes = plansFile.readBytes()
        val completeLength = bytes.indexOfLast { it == '\n'.code.toByte() } + 1
        val complete = bytes.copyOf(completeLength).toString(Charsets.UTF_8)
        val entries = complete.lineSequence().filter { it.isNotBlank() }.mapIndexed { index, line ->
            try {
                json.decodeFromString(PlanLogEntry.serializer(), line)
            } catch (e: Exception) {
                throw IllegalStateException("Corrupt plan journal at line ${index + 1}", e)
            }
        }.toList()
        // Repair before any future append, otherwise the next acknowledged record joins the torn tail.
        if (completeLength != bytes.size) RandomAccessFile(plansFile, "rw").use {
            it.setLength(completeLength.toLong())
            it.fd.sync()
        }
        return entries
    }

    private fun atomicWrite(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray())
            out.fd.sync()
        }
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
}

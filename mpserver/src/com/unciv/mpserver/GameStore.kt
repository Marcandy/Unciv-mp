package com.unciv.mpserver

import com.unciv.logic.GameInfo
import com.unciv.logic.files.UncivFiles
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Durable state for one game, in data/games/<id>/:
 * - meta.json: request + seat tokens (written once)
 * - save.txt: the Unciv save at the start of the current round, replaced atomically after each resolution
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

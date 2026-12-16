package com.softstudio.softdialbasiclite

import android.content.Context
import java.io.File

/** One plain local call-history row. */
data class RecentEntry(
    val timeMs: Long,
    val number: String,
    val durationSec: Long,
    val type: String, // OUT, IN, MISSED
    val server: Int,
)

/**
 * Call history in one local file, newest first when read.
 * Entries are never trimmed or expired by the app; only the user
 * deletes them (one by one, or clear-all).
 */
object RecentsStore {
    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "recents.tsv")

    @Synchronized
    fun add(ctx: Context, e: RecentEntry) {
        try {
            val line = listOf(
                e.timeMs.toString(),
                e.number.replace('\t', ' ').replace('\n', ' '),
                e.durationSec.toString(),
                e.type,
                e.server.toString(),
            ).joinToString("\t") + "\n"
            file(ctx).appendText(line)
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    fun load(ctx: Context): List<RecentEntry> {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        return try {
            f.readLines().mapNotNull { line ->
                val p = line.split('\t')
                if (p.size < 5) null else RecentEntry(
                    timeMs = p[0].toLongOrNull() ?: return@mapNotNull null,
                    number = p[1],
                    durationSec = p[2].toLongOrNull() ?: 0L,
                    type = p[3],
                    server = p[4].toIntOrNull() ?: 1,
                )
            }.reversed()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    @Synchronized
    fun delete(ctx: Context, entry: RecentEntry) {
        val kept = load(ctx).reversed().toMutableList()
        val idx = kept.indexOfFirst {
            it.timeMs == entry.timeMs && it.number == entry.number && it.server == entry.server
        }
        if (idx >= 0) kept.removeAt(idx)
        rewrite(ctx, kept)
    }

    @Synchronized
    fun clear(ctx: Context) {
        try {
            file(ctx).delete()
        } catch (_: Throwable) {
        }
    }

    private fun rewrite(ctx: Context, entriesOldestFirst: List<RecentEntry>) {
        try {
            val text = entriesOldestFirst.joinToString("") { e ->
                "${e.timeMs}\t${e.number}\t${e.durationSec}\t${e.type}\t${e.server}\n"
            }
            file(ctx).writeText(text)
        } catch (_: Throwable) {
        }
    }
}

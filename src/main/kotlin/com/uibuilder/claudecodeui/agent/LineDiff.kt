package com.uibuilder.claudecodeui.agent

import com.intellij.util.diff.Diff
import com.intellij.util.diff.FilesTooBigForDiffException

/** Line-based unified diff used for tool summaries and inline diff previews. */
object LineDiff {
    enum class Kind { HUNK, CONTEXT, ADDED, REMOVED }

    data class Line(val kind: Kind, val text: String)

    data class Stats(val added: Int, val removed: Int) {
        override fun toString() = "+$added −$removed"
    }

    private data class Change(val oldStart: Int, val deleted: Int, val newStart: Int, val inserted: Int)

    fun stats(before: String, after: String): Stats {
        val changes = changes(split(before), split(after))
        return Stats(changes.sumOf { it.inserted }, changes.sumOf { it.deleted })
    }

    fun unified(before: String, after: String, context: Int = 3): List<Line> {
        val old = split(before)
        val new = split(after)
        val changes = changes(old, new)
        if (changes.isEmpty()) return emptyList()

        val groups = mutableListOf<MutableList<Change>>()
        for (change in changes) {
            val last = groups.lastOrNull()?.last()
            if (last != null && change.oldStart - (last.oldStart + last.deleted) <= context * 2) groups.last().add(change)
            else groups.add(mutableListOf(change))
        }

        val out = mutableListOf<Line>()
        for (group in groups) {
            val first = group.first()
            val last = group.last()
            val oldFrom = (first.oldStart - context).coerceAtLeast(0)
            val oldTo = (last.oldStart + last.deleted + context).coerceAtMost(old.size)
            val newFrom = first.newStart - (first.oldStart - oldFrom)
            val newTo = last.newStart + last.inserted + (oldTo - (last.oldStart + last.deleted))
            out += Line(Kind.HUNK, "@@ -${oldFrom + 1},${oldTo - oldFrom} +${newFrom + 1},${newTo - newFrom} @@")
            var i = oldFrom
            for (change in group) {
                while (i < change.oldStart) out += Line(Kind.CONTEXT, old[i++])
                for (k in 0 until change.deleted) out += Line(Kind.REMOVED, old[change.oldStart + k])
                for (k in 0 until change.inserted) out += Line(Kind.ADDED, new[change.newStart + k])
                i = change.oldStart + change.deleted
            }
            while (i < oldTo) out += Line(Kind.CONTEXT, old[i++])
        }
        return out
    }

    private fun split(text: String): Array<String> = if (text.isEmpty()) emptyArray() else text.removeSuffix("\n").split('\n').toTypedArray()

    private fun changes(old: Array<String>, new: Array<String>): List<Change> {
        val result = mutableListOf<Change>()
        try {
            var change = Diff.buildChanges(old, new)
            while (change != null) {
                result += Change(change.line0, change.deleted, change.line1, change.inserted)
                change = change.link
            }
        } catch (_: FilesTooBigForDiffException) {
            result.clear()
            result += Change(0, old.size, 0, new.size)
        }
        return result
    }
}

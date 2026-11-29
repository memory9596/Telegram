package org.telegram.messenger

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.SQLite.SQLiteException
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RecoveredFolderTest {
    private val first = 301L
    private val target = -10000000001L
    private val third = 201L
    private val included = 101L
    private val original = listOf(first, third, target)
    private val reordered = listOf(first, target, third)

    private fun folder(order: List<Long>) = MessagesController.DialogFilter().apply {
        id = 7
        name = "Pin order"
        flags = MessagesController.DIALOG_FILTER_FLAG_GROUPS
        neverShow.add(501L)
        alwaysShow.addAll(original + included)
        order.forEachIndexed { rank, peer -> pinnedDialogs.put(peer, rank) }
    }

    private fun withFolderDatabase(block: (SQLiteDatabase) -> Unit, verify: (SQLiteDatabase) -> Unit) {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("folder-pins", ".db", dir)
        try {
            val db = SQLiteDatabase(file.path)
            try {
                MessagesStorage.createTables(db)
                MessagesStorage.writeDialogFilter(db, folder(original), true)
                block(db)
            } finally {
                db.close()
            }
            val reopened = SQLiteDatabase(file.path)
            try {
                verify(reopened)
            } finally {
                reopened.close()
            }
        } finally {
            file.delete()
        }
    }

    private fun pendingSaves(db: SQLiteDatabase, filter: MessagesController.DialogFilter) =
        arrayListOf<MessagesController.DialogFilter>().also {
            // No other definition changes: only a difference in stored pins can queue a save.
            MessagesStorage.collectFilterForSave(db, filter, false, it)
        }

    private fun saveIfChanged(db: SQLiteDatabase, filter: MessagesController.DialogFilter) {
        val pending = pendingSaves(db, filter)
        assertEquals(listOf(filter), pending)
        for (item in pending) MessagesStorage.writeDialogFilter(db, item, true)
    }

    private fun assertPins(db: SQLiteDatabase, order: List<Long>) {
        val filter = folder(order)
        assertTrue(pendingSaves(db, filter).isEmpty())
        fun rank(peer: Long) = db.executeInt("SELECT pin FROM dialog_filter_pin_v2 WHERE id = ? AND peer = ?", filter.id, peer)
        order.forEachIndexed { index, peer -> assertEquals(index, rank(peer)) }
        assertEquals(Int.MIN_VALUE, rank(included))
    }

    @Test
    fun reorderWithoutChangingMembershipSurvivesReopen() {
        withFolderDatabase({ db ->
            assertPins(db, original)
            saveIfChanged(db, folder(reordered))
        }, { db -> assertPins(db, reordered) })
    }

    @Test
    fun missingAndUnpinnedRowsAreRepairedEvenWhenMemoryAlreadyMatches() {
        withFolderDatabase({ db ->
            val remote = folder(reordered)
            saveIfChanged(db, remote)
            db.executeFast("UPDATE dialog_filter_pin_v2 SET pin = ${Int.MIN_VALUE} WHERE peer = $target").stepThis().dispose()
            saveIfChanged(db, remote)
            assertPins(db, reordered)
            db.executeFast("DELETE FROM dialog_filter_pin_v2 WHERE peer = $target").stepThis().dispose()
            saveIfChanged(db, remote)
        }, { db -> assertPins(db, reordered) })
    }

    private fun assertOriginal(db: SQLiteDatabase) {
        assertPins(db, original)
        assertEquals(1, db.executeInt("SELECT count(*) FROM dialog_filter WHERE id = 7 AND title = 'Pin order' AND flags = ?",
            MessagesController.DIALOG_FILTER_FLAG_GROUPS))
        assertEquals(1, db.executeInt("SELECT count(*) FROM dialog_filter_ep WHERE id = 7"))
        assertEquals(501, db.executeInt("SELECT peer FROM dialog_filter_ep WHERE id = 7"))
    }

    private fun interruptReplacement(db: SQLiteDatabase) {
        db.executeFast("CREATE TEMP TRIGGER reject_pin BEFORE INSERT ON dialog_filter_pin_v2 " +
            "WHEN NEW.peer = $target BEGIN SELECT RAISE(ABORT, 'interrupted write'); END").stepThis().dispose()
        val changed = folder(reordered).apply {
            name = "New title"
            flags = MessagesController.DIALOG_FILTER_FLAG_CHANNELS
            neverShow.clear()
            neverShow.add(502L)
        }
        assertFailsWith<SQLiteException> { MessagesStorage.writeDialogFilter(db, changed, true) }
        assertOriginal(db)
    }

    @Test
    fun failedReplacementKeepsPreviousMetadataPinsAndExclusions() {
        withFolderDatabase(::interruptReplacement, ::assertOriginal)
    }

    @Test
    fun failedReplacementAllowsRetryOnTheSameConnection() {
        withFolderDatabase({ db ->
            interruptReplacement(db)
            db.executeFast("DROP TRIGGER reject_pin").stepThis().dispose()
            saveIfChanged(db, folder(reordered))
        }, { db -> assertPins(db, reordered) })
    }
}

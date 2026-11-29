package org.telegram.tgnet.test

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.DialogFetchManager
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MediaDataController
import org.telegram.messenger.MessagesController
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC
import org.telegram.tlgen.*
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TestDialogRecovery {
    @Test
    fun testFolderNotificationScopeAndRecentCoverage() {
        val account = (0 until UserConfig.MAX_ACCOUNT_COUNT).firstOrNull { !UserConfig.getInstance(it).isClientActivated }
        org.junit.Assume.assumeNotNull(account)
        val task = FutureTask {
            val controller = MessagesController.getInstance(account!!)
            val managerClass = DialogFetchManager::class.java
            val manager = managerClass.getDeclaredConstructor(MessagesController::class.java)
                .apply { isAccessible = true }.newInstance(controller)
            val workClass = Class.forName("org.telegram.messenger.DialogFetchManager\$Work")
            val work = workClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            fun field(name: String) = workClass.getDeclaredField(name).apply { isAccessible = true }
            val scope = field("categoryFlags")
            val startedFetch = field("startedFetch")
            val failed = field("failed")
            val reused = workClass.getDeclaredMethod("reusesResults").apply { isAccessible = true }
            fun reusesResults() = reused.invoke(work) as Boolean
            @Suppress("UNCHECKED_CAST")
            val processed = field("processed").get(work) as MutableSet<Long>
            val coverage = managerClass.getDeclaredField("coveredUntil").apply { isAccessible = true }.get(manager) as LongArray
            coverage.fill(Long.MAX_VALUE) // No RPC is issued by the sources in this test.
            @Suppress("UNCHECKED_CAST")
            val definitions = managerClass.getDeclaredField("definitions").apply { isAccessible = true }
                .get(manager) as android.util.SparseArray<TLGen_DialogFilter>
            val addFolder = managerClass.getDeclaredMethod("addFolder", workClass, Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            val summary = Class.forName("org.telegram.messenger.DialogFetchNotifications")
                .getDeclaredMethod("categorySummary", Int::class.javaPrimitiveType).apply { isAccessible = true }
            val folderIds = mutableListOf<Int>()
            fun add(filter: TLGen_DialogFilter_dialogFilter) {
                var id = Int.MAX_VALUE
                while (controller.dialogFiltersById[id] != null) {
                    id--
                }
                filter.id = id
                folderIds.add(id)
                definitions.put(id, filter)
                controller.dialogFiltersById.put(id, MessagesController.DialogFilter().also { it.id = id })
                addFolder.invoke(manager, work, id)
            }
            try {
                assertEquals(0, scope.getInt(work))
                assertEquals("", summary.invoke(null, 0))
                assertFalse(reusesResults()) // An empty result alone is not a cache hit.
                add(TLGen_DialogFilter_dialogFilter().apply {
                    exclude_muted = true
                    exclude_read = true
                    exclude_archived = true
                })
                assertEquals(0, scope.getInt(work)) // Exclusion-only/explicit folders add no categories.
                assertFalse(reusesResults())
                val first = TLGen_DialogFilter_dialogFilter().apply { contacts = true; groups = true }
                add(first)
                assertEquals(MessagesController.DIALOG_FILTER_FLAG_CONTACTS or MessagesController.DIALOG_FILTER_FLAG_GROUPS, scope.getInt(work))
                assertTrue(reusesResults())
                processed.add(1L) // Local explicit peers do not imply a new network scan.
                assertTrue(reusesResults())
                first.contacts = false
                first.groups = false
                add(TLGen_DialogFilter_dialogFilter().apply { non_contacts = true; groups = true; broadcasts = true; bots = true })
                assertEquals(MessagesController.DIALOG_FILTER_FLAG_ALL_CHATS, scope.getInt(work)) // Snapshot and union, not the later edited definition.
                val labels = listOf(R.string.FilterContacts, R.string.FilterNonContacts, R.string.FilterGroups, R.string.FilterChannels, R.string.FilterBots)
                    .map { LocaleController.getString(it) }
                val expected = LocaleController.formatString(R.string.DialogFetchCategories,
                    labels.joinToString(LocaleController.getString(R.string.DialogFetchCategorySeparator)))
                val exclusions = MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_MUTED or
                    MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_READ or MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED
                assertEquals("", summary.invoke(null, exclusions))
                assertEquals(expected, summary.invoke(null, scope.getInt(work) or exclusions))
                processed.clear()
                startedFetch.setBoolean(work, true)
                assertFalse(reusesResults()) // Fresh empty scans and partial cache hits still report their actual count.
                startedFetch.setBoolean(work, false)
                failed.setBoolean(work, true)
                assertFalse(reusesResults()) // A failure cannot be presented as successful cache reuse.
            } finally {
                folderIds.forEach { controller.dialogFiltersById.remove(it) }
            }
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync(task)
        task.get(30, TimeUnit.SECONDS)
    }

    @Test
    fun testPeerRecoveryPreservesStoredHistory() {
        val account = (0 until UserConfig.MAX_ACCOUNT_COUNT).firstOrNull { !UserConfig.getInstance(it).isClientActivated }
        org.junit.Assume.assumeNotNull(account)
        val storage = MessagesStorage.getInstance(account!!)
        val did = (1L shl 52) or (UUID.randomUUID().leastSignificantBits ushr 16)
        val peer = TLGen_Peer_peerUser().apply { user_id = did }
        fun onStorage(block: (SQLiteDatabase) -> Unit) {
            val task = FutureTask { block(storage.database) }
            storage.storageQueue.postRunnable(task)
            task.get(30, TimeUnit.SECONDS)
        }
        fun recover(mid: Int, unread: Int, withMessage: Boolean = true) {
            val page = TLGen_messages_Dialogs_dialogs()
            page.dialogs.add(TLGen_Dialog_dialog().also {
                it.peer = peer
                it.top_message = mid
                it.unread_count = unread
                it.read_inbox_max_id = mid - unread
            })
            if (withMessage) {
                page.messages.add(TLRPC.TL_message().also {
                    it.peer_id = peer
                    it.id = mid
                    it.date = mid
                    it.message = ""
                })
            }
            storage.putDialogs(page, 3)
        }
        try {
            recover(5, 1)
            onStorage { it.executeFast("UPDATE dialogs SET pinned = 17 WHERE did = $did").stepThis().dispose() }
            recover(100, 3)
            recover(1, 0, withMessage = false)
            onStorage { db ->
                assertEquals(1, db.executeInt("SELECT count(*) FROM dialogs WHERE did = $did AND last_mid = 100 AND unread_count = 3 AND inbox_max = 97 AND pinned = 17"))
                assertEquals(1, db.executeInt("SELECT count(*) FROM messages_holes WHERE uid = $did AND start = 0 AND end = 5"))
                assertEquals(MediaDataController.MEDIA_TYPES_COUNT, db.executeInt("SELECT count(*) FROM media_holes_v2 WHERE uid = $did AND start = 0 AND end = 5"))
            }
        } finally {
            onStorage { db ->
                for (table in listOf("messages_v2", "messages_holes", "media_holes_v2")) {
                    db.executeFast("DELETE FROM $table WHERE uid = $did").stepThis().dispose()
                }
                db.executeFast("DELETE FROM dialogs WHERE did = $did").stepThis().dispose()
            }
        }
    }
}

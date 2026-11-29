package org.telegram.messenger;

import android.os.SystemClock;
import android.util.SparseArray;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLMethod;
import org.telegram.tlgen.*;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** Manual dialog recovery. All mutable state belongs to one account and is driven on the UI thread. */
public final class DialogFetchManager {
    private static final int PAGE_SIZE = 100;
    private static final int MAIN = 0, ARCHIVE = 1;
    private static final long COVERAGE_TTL_MS = 60_000L;

    private final MessagesController controller;
    // Each server folder has two independent sources: ordinary pages and its authoritative pins.
    private final long[] coveredUntil = new long[4];
    private final int[] revisions = new int[4];
    private final SparseArray<TLGen_DialogFilter> definitions = new SparseArray<>();
    private long definitionsUntil;
    private Work current;

    private static final class Work {
        final int guid = ConnectionsManager.generateClassGuid();
        final boolean[] sources = new boolean[4];
        final HashSet<Integer> folders = new HashSet<>();
        final HashSet<Integer> waitingForDefinitions = new HashSet<>();
        final LinkedHashMap<Long, TLGen_InputPeer> explicit = new LinkedHashMap<>();
        final HashSet<Long> attempted = new HashSet<>();
        final HashSet<Long> definitionAttempts = new HashSet<>();
        final HashSet<Long> processed = new HashSet<>();
        final HashMap<Integer, HashSet<Long>> pinGaps = new HashMap<>();
        int pending;
        int categoryFlags;
        boolean reusedCoverage;
        boolean startedFetch;
        boolean failed;

        boolean reusesResults() {
            return reusedCoverage && !startedFetch && !failed;
        }
    }

    DialogFetchManager(MessagesController controller) {
        this.controller = controller;
    }

    /** Start from the head when coverage is stale. Fresh folder coverage is shared with All Chats. */
    public void fetchChats() {
        if (!controller.getUserConfig().isClientActivated()) {
            return;
        }
        Work work = begin();
        source(work, MAIN, false);
        advance(work);
    }

    public void fetchPins() {
        if (!controller.getUserConfig().isClientActivated()) {
            return;
        }
        Work work = begin();
        source(work, MAIN, true);
        advance(work);
    }

    public void reloadFolder(int filterId) {
        if (filterId == 0) {
            fetchChats();
            return;
        }
        if (!controller.getUserConfig().isClientActivated()) {
            return;
        }
        Work work = begin();
        if (!work.folders.add(filterId)) {
            return;
        }
        if (definitionsUntil > SystemClock.elapsedRealtime()) {
            // Hold the work open while all sources are registered, even on inline failure.
            work.pending++;
            try {
                addFolder(work, filterId);
            } finally {
                work.pending--;
            }
        } else {
            work.waitingForDefinitions.add(filterId);
            if (work.waitingForDefinitions.size() == 1) {
                work.pending++;
                controller.loadRemoteFilters(true, ok -> {
                    if (current != work) {
                        return;
                    }
                    for (int id : work.waitingForDefinitions) {
                        if (ok) {
                            addFolder(work, id);
                        } else {
                            work.failed = true;
                        }
                    }
                    work.waitingForDefinitions.clear();
                    work.pending--;
                    advance(work);
                });
            }
        }
        advance(work);
    }

    private Work begin() {
        if (current == null) {
            current = new Work();
            notify(current, false);
        }
        return current;
    }

    // Keep the actual InputPeers from the RPC. Native persisted filter lists contain only signed ids.
    void definitionsApplied(ArrayList<TLGen_DialogFilter> filters, HashSet<Long> requestedPeers) {
        if (current != null && !current.waitingForDefinitions.isEmpty()) {
            current.definitionAttempts.addAll(requestedPeers);
            current.startedFetch |= !requestedPeers.isEmpty();
        }
        definitions.clear();
        for (TLGen_DialogFilter filter : filters) {
            definitions.put(filter.id, filter);
        }
        definitionsUntil = SystemClock.elapsedRealtime() + COVERAGE_TTL_MS;
    }

    void invalidateDefinitions() {
        definitionsUntil = 0;
    }

    void invalidateFolder(int folderId) {
        if (folderId != MAIN && folderId != ARCHIVE) {
            return;
        }
        for (int slot = folderId * 2; slot < folderId * 2 + 2; slot++) {
            if (current != null && coveredUntil[slot] != 0) {
                current.sources[slot] = false;
            }
            coveredUntil[slot] = 0;
            revisions[slot]++;
        }
    }

    void invalidateCoverage() {
        invalidateFolder(MAIN);
        invalidateFolder(ARCHIVE);
    }

    void cleanup() {
        if (current != null) {
            controller.getConnectionsManager().cancelRequestsForGuid(current.guid);
            current = null;
        }
        definitions.clear();
        invalidateDefinitions();
        invalidateCoverage();
        DialogFetchNotifications.cancel(controller.currentAccount);
    }

    private void addFolder(Work work, int id) {
        TLGen_DialogFilter filter = definitions.get(id);
        if (filter == null || controller.dialogFiltersById.get(id) == null) {
            work.failed = true;
            return;
        }
        HashSet<Long> excluded = exclusions(filter);
        work.failed |= !collectPeers(work.explicit, filter.include_peers, excluded);
        work.failed |= !collectPeers(work.explicit, filter.pinned_peers, excluded);
        int categories = 0;
        if (filter.contacts) {
            categories |= MessagesController.DIALOG_FILTER_FLAG_CONTACTS;
        }
        if (filter.non_contacts) {
            categories |= MessagesController.DIALOG_FILTER_FLAG_NON_CONTACTS;
        }
        if (filter.groups) {
            categories |= MessagesController.DIALOG_FILTER_FLAG_GROUPS;
        }
        if (filter.broadcasts) {
            categories |= MessagesController.DIALOG_FILTER_FLAG_CHANNELS;
        }
        if (filter.bots) {
            categories |= MessagesController.DIALOG_FILTER_FLAG_BOTS;
        }
        // Snapshot the requested scope; concurrent folders share scans, not their filter rules.
        work.categoryFlags |= categories;
        if (categories != 0) {
            categorySources(work, MAIN);
            if (!filter.exclude_archived) {
                categorySources(work, ARCHIVE);
            }
        }
    }

    private void categorySources(Work work, int folderId) {
        source(work, folderId, false);
        source(work, folderId, true); // getDialogs(exclude_pinned) cannot cover these peers.
    }

    long peerId(TLGen_InputPeer peer) {
        return peer instanceof TLGen_InputPeer_inputPeerSelf ? controller.getUserConfig().getClientUserId() : DialogObject.getPeerDialogId(peer);
    }

    private HashSet<Long> exclusions(TLGen_DialogFilter filter) {
        HashSet<Long> ids = new HashSet<>();
        for (TLGen_InputPeer peer : filter.exclude_peers) {
            ids.add(peerId(peer));
        }
        return ids;
    }

    private boolean collectPeers(Map<Long, TLGen_InputPeer> targets, ArrayList<TLGen_InputPeer> peers, HashSet<Long> excluded) {
        boolean ok = true;
        for (TLGen_InputPeer peer : peers) {
            long id = peerId(peer);
            if (DialogObject.isEncryptedDialog(id) || DialogObject.isFolderDialogId(id) || excluded.contains(id)) {
                continue;
            }
            if (id == 0) {
                ok = false;
            } else if (!valid(targets.get(id))) {
                targets.put(id, peer);
            }
        }
        return ok;
    }

    // Storage may need to hydrate newly added filter pins before publishing the definitions.
    // Give that native path the same validated targets, not reconstructed signed ids.
    HashMap<Long, TLGen_InputPeer> definitionPins(ArrayList<TLGen_DialogFilter> filters) {
        HashMap<Long, TLGen_InputPeer> pins = new HashMap<>();
        for (TLGen_DialogFilter filter : filters) {
            collectPeers(pins, filter.pinned_peers, exclusions(filter));
        }
        for (Map.Entry<Long, TLGen_InputPeer> entry : pins.entrySet()) {
            entry.setValue(resolve(entry.getKey(), entry.getValue()));
        }
        return pins;
    }

    private void source(Work work, int folderId, boolean pins) {
        int slot = folderId * 2 + (pins ? 1 : 0);
        if (work.sources[slot]) {
            return;
        }
        if (coveredUntil[slot] > SystemClock.elapsedRealtime()) {
            work.reusedCoverage = true;
            return;
        }
        work.startedFetch = true;
        work.sources[slot] = true;
        coveredUntil[slot] = 0;
        work.pending++;
        if (pins) {
            controller.loadPinnedDialogs(folderId, ids -> {
                if (current == work) {
                    boolean ok = ids != null;
                    if (ok) {
                        for (long id : ids) {
                            if (!DialogObject.isEncryptedDialog(id) && !DialogObject.isFolderDialogId(id) && !recordPeer(work, id)) {
                                // Only recover identities actually present in the authoritative snapshot.
                                work.pinGaps.computeIfAbsent(slot, ignored -> new HashSet<>()).add(id);
                                if (!work.explicit.containsKey(id)) {
                                    work.explicit.put(id, null);
                                }
                            }
                        }
                    }
                    // The native pin loader reissues invalidated snapshots and completes on the UI
                    // thread only after its latest accepted generation is published and persisted.
                    finishSource(work, slot, revisions[slot], ok);
                }
            });
        } else {
            new Scan(work, folderId, slot).next();
        }
    }

    private void finishSource(Work work, int slot, int revision, boolean ok) {
        if (revision != revisions[slot]) {
            work.sources[slot] = false;
            ok = false;
        }
        if (ok) {
            coveredUntil[slot] = SystemClock.elapsedRealtime() + COVERAGE_TTL_MS;
        } else {
            work.failed = true;
        }
        work.pending--;
        advance(work);
    }

    private final class Scan {
        final Work work;
        final int folderId, slot, revision;
        final HashSet<Long> seen = new HashSet<>();
        final HashSet<String> visitedCursors = new HashSet<>();
        TLGen_InputPeer peer = new TLGen_InputPeer_inputPeerEmpty();
        int messageId, date;
        boolean resolved = true;

        Scan(Work work, int folderId, int slot) {
            this.work = work;
            this.folderId = folderId;
            this.slot = slot;
            revision = revisions[slot];
        }

        void next() {
            TLMethod_messages_getDialogs req = new TLMethod_messages_getDialogs();
            req.flags |= TLObject.FLAG_1;
            req.folder_id = folderId;
            req.exclude_pinned = true;
            req.limit = PAGE_SIZE;
            req.offset_peer = peer;
            req.offset_id = messageId;
            req.offset_date = date;
            send(work, req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                if (current != work) {
                    return;
                }
                if (revision != revisions[slot] || error != null || !(response instanceof TLGen_messages_Dialogs_dialogs || response instanceof TLGen_messages_Dialogs_dialogsSlice)) {
                    finishSource(work, slot, revision, false);
                    return;
                }
                TLGen_messages_Dialogs page = (TLGen_messages_Dialogs) response;
                if (page.dialogs.isEmpty()) {
                    finishSource(work, slot, revision, resolved);
                    return;
                }
                TLGen_Dialog tail = null;
                for (TLGen_Dialog dialog : page.dialogs) {
                    DialogObject.initDialog(dialog);
                    if (dialog.id != 0) {
                        seen.add(dialog.id);
                    }
                    if (dialog instanceof TLGen_Dialog_dialog) {
                        tail = dialog;
                    }
                }
                // A short slice is not necessarily final. Count unique dialogs, not page lengths.
                boolean complete = response instanceof TLGen_messages_Dialogs_dialogs || page.count > 0 && seen.size() >= page.count;
                final TLGen_Dialog last = tail;
                controller.mergeFetchedDialogs(page, folderId, () -> {
                    if (current != work) {
                        return;
                    }
                    for (TLGen_Dialog dialog : page.dialogs) {
                        if (!recordPeer(work, dialog.id) && dialog instanceof TLGen_Dialog_dialog &&
                                (dialog.id == 0 || controller.dialogs_dict.get(dialog.id) != null)) {
                            // A published dialog without its entity cannot be classified. Left or
                            // migrated chats deliberately omitted by the native merge are fine.
                            resolved = false;
                        }
                    }
                    if (complete || revision != revisions[slot] || last == null || !moveCursor(last, page)) {
                        finishSource(work, slot, revision, complete && resolved);
                    } else {
                        notifyProgress(work);
                        next();
                    }
                });
            }));
        }

        private boolean moveCursor(TLGen_Dialog tail, TLGen_messages_Dialogs page) {
            if (tail.peer == null || tail.top_message <= 0) {
                return false;
            }
            for (TLRPC.Message message : page.messages) {
                if (message.id == tail.top_message && message.date > 0 && MessageObject.getDialogId(message) == tail.id) {
                    // The page's entities are now in this account's cache. Only basic chats
                    // are addressable from a wire peer alone, without an access hash.
                    TLGen_InputPeer next;
                    if (tail.peer.chat_id != 0) {
                        next = new TLGen_InputPeer_inputPeerChat();
                        next.chat_id = tail.peer.chat_id;
                    } else {
                        next = cachedPeer(tail.id, tail.peer.channel_id != 0);
                    }
                    if (next == null || !visitedCursors.add(tail.id + ":" + message.id + ":" + message.date)) {
                        return false;
                    }
                    peer = next;
                    messageId = message.id;
                    date = message.date;
                    return true;
                }
            }
            return false;
        }
    }

    // Native filter application can already have issued getPeerDialogs for new filter pins.
    void filterPeersMerged(HashSet<Long> requested, TLGen_messages_Dialogs merged) {
        if (merged != null) {
            for (TLGen_Dialog dialog : merged.dialogs) {
                if (recordPeer(null, dialog.id)) {
                    requested.remove(dialog.id);
                }
            }
        }
    }

    private boolean recordPeer(Work work, long id) {
        if (id == 0 || DialogObject.isEncryptedDialog(id) || DialogObject.isFolderDialogId(id) ||
                controller.dialogs_dict.get(id) == null || (id < 0 ? controller.getChat(-id) == null : controller.getUser(id) == null)) {
            return false;
        }
        if (work != null) {
            work.processed.add(id);
        }
        return true;
    }

    private void send(Work work, TLMethod<?> request, RequestDelegate callback) {
        work.startedFetch = true;
        ConnectionsManager connections = controller.getConnectionsManager();
        final int requestId;
        try {
            requestId = connections.sendRequest(request, callback);
        } catch (RuntimeException e) {
            FileLog.e(e);
            callback.run(null, null); // same failure/cleanup path as an empty RPC result
            return;
        }
        try {
            connections.bindRequestToGuid(requestId, work.guid);
        } catch (RuntimeException e) {
            // It was already dispatched. Its callback still checks the work identity.
            FileLog.e(e);
        }
    }

    private static boolean valid(TLGen_InputPeer peer) {
        if (peer instanceof TLGen_InputPeer_inputPeerUserFromMessage || peer instanceof TLGen_InputPeer_inputPeerChannelFromMessage) {
            return peer.msg_id > 0 && valid(peer.peer);
        }
        return peer instanceof TLGen_InputPeer_inputPeerSelf ||
                peer instanceof TLGen_InputPeer_inputPeerChat && peer.chat_id > 0 ||
                peer instanceof TLGen_InputPeer_inputPeerUser && peer.user_id > 0 && peer.access_hash != 0 ||
                peer instanceof TLGen_InputPeer_inputPeerChannel && peer.channel_id > 0 && peer.access_hash != 0;
    }

    private TLGen_InputPeer resolve(long id, TLGen_InputPeer peer) {
        if (valid(peer)) {
            return peer;
        }
        TLGen_Dialog local = controller.dialogs_dict.get(id);
        if (peer == null && local != null && local.peer != null && local.peer.chat_id != 0) {
            TLGen_InputPeer_inputPeerChat basic = new TLGen_InputPeer_inputPeerChat();
            basic.chat_id = local.peer.chat_id;
            return basic;
        }
        boolean channel = peer != null ? peer.channel_id != 0 : id < 0 && ChatObject.isChannel(controller.getChat(-id));
        return cachedPeer(id, channel);
    }

    private TLGen_InputPeer cachedPeer(long id, boolean channel) {
        if (id == controller.getUserConfig().getClientUserId()) {
            return new TLGen_InputPeer_inputPeerSelf();
        }
        if (id < 0) {
            TLGen_Chat chat = controller.getChat(-id);
            if (chat == null || ChatObject.isChannel(chat) != channel || channel && (chat.min || chat.access_hash == 0)) {
                return null;
            }
        } else {
            TLGen_User user = controller.getUser(id);
            if (user == null || user.min || user.access_hash == 0) {
                return null;
            }
        }
        return controller.getInputPeer(id);
    }

    // Resolve explicit peers after shared scans and native filter hydration, so a recovered dialog
    // does not get a second request. One bounded batch is in flight even when more folders join.
    private void advance(Work work) {
        if (current != work) {
            return;
        }
        if (work.pending != 0) {
            notifyProgress(work);
            return;
        }
        TLMethod_messages_getPeerDialogs req = new TLMethod_messages_getPeerDialogs();
        ArrayList<Long> ids = new ArrayList<>();
        Iterator<Map.Entry<Long, TLGen_InputPeer>> it = work.explicit.entrySet().iterator();
        while (it.hasNext() && ids.size() < PAGE_SIZE) {
            Map.Entry<Long, TLGen_InputPeer> entry = it.next();
            long id = entry.getKey();
            TLGen_InputPeer peer = entry.getValue();
            it.remove();
            // The normal pager or another folder may already have published this dialog.
            if (recordPeer(work, id)) {
                continue;
            }
            if (!work.attempted.add(id)) {
                continue;
            }
            if (work.definitionAttempts.contains(id)) {
                // Native hydration tried this peer but did not publish it. Don't repeat the RPC.
                work.failed = true;
                continue;
            }
            peer = resolve(id, peer);
            if (peer == null) {
                work.failed = true;
                continue;
            }
            TLGen_InputDialogPeer_inputDialogPeer input = new TLGen_InputDialogPeer_inputDialogPeer();
            input.peer = peer;
            req.peers.add(input);
            ids.add(id);
        }
        if (!ids.isEmpty()) {
            work.pending++;
            notifyProgress(work);
            send(work, req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                if (current != work) {
                    return;
                }
                if (error != null || !(response instanceof TLGen_messages_PeerDialogs)) {
                    work.failed = true;
                    work.explicit.clear();
                    work.pending--;
                    advance(work);
                    return;
                }
                TLGen_messages_PeerDialogs result = (TLGen_messages_PeerDialogs) response;
                TLGen_messages_Dialogs_dialogs page = new TLGen_messages_Dialogs_dialogs();
                page.dialogs.addAll(result.dialogs);
                page.messages.addAll(result.messages);
                page.users.addAll(result.users);
                page.chats.addAll(result.chats);
                controller.mergeFetchedDialogs(page, MAIN, () -> {
                    if (current != work) {
                        return;
                    }
                    HashSet<Long> missing = new HashSet<>(ids);
                    for (TLGen_Dialog dialog : page.dialogs) {
                        if (recordPeer(work, dialog.id)) {
                            missing.remove(dialog.id);
                        }
                    }
                    if (!missing.isEmpty()) {
                        work.failed = true;
                    }
                    work.pending--;
                    advance(work);
                });
            }));
        } else {
            for (Map.Entry<Integer, HashSet<Long>> gaps : work.pinGaps.entrySet()) {
                for (long id : gaps.getValue()) {
                    if (!recordPeer(work, id)) {
                        coveredUntil[gaps.getKey()] = 0; // a retry must really fetch these pins again
                        work.failed = true;
                    }
                }
            }
            if (!work.folders.isEmpty()) {
                for (int id : work.folders) {
                    MessagesController.DialogFilter filter = controller.dialogFiltersById.get(id);
                    if (filter == null) {
                        work.failed = true;
                    } else {
                        controller.updateFilterDialogs(filter);
                    }
                }
                controller.getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);
            }
            current = null;
            notify(work, true);
        }
    }

    private int lastCount;
    private boolean lastFailed;

    private void notifyProgress(Work work) {
        if (lastCount != work.processed.size() || lastFailed != work.failed) {
            notify(work, false);
        }
    }

    private void notify(Work work, boolean terminal) {
        lastCount = work.processed.size();
        lastFailed = work.failed;
        DialogFetchNotifications.show(controller.currentAccount, lastCount, work.categoryFlags,
                terminal && work.reusesResults(), terminal, work.failed);
    }
}

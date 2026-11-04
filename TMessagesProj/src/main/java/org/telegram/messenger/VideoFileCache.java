package org.telegram.messenger;

import android.os.Looper;
import android.os.SystemClock;

import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Objects;

/** UI-side snapshots of local video resources. File and database access stays on the worker. */
public final class VideoFileCache implements NotificationCenter.NotificationCenterDelegate {
    private static final int MAX_ENTRIES = 128;
    private static final long RECHECK_MS = 5000;
    private static final VideoFileCache[] instances = new VideoFileCache[UserConfig.MAX_ACCOUNT_COUNT];
    private static final DispatchQueue worker = new DispatchQueue("video-file-cache");

    public static final class Result {
        public final File file;
        private Result(File file) { this.file = file; }
    }

    private static final class Entry {
        final String key;
        final String fileName;
        final TLRPC.Document document;
        final String attachPath;
        Result result;
        long checkedAt;
        long generation;
        boolean attempted;
        boolean pending;
        boolean inFlight;

        Entry(String key, TLRPC.Document source, String attachPath) {
            this.key = key;
            this.attachPath = attachPath;
            // Only immutable path-lookup metadata crosses to the worker, never a live message.
            TLRPC.TL_document copy = new TLRPC.TL_document();
            copy.id = source.id;
            copy.dc_id = source.dc_id;
            copy.size = source.size;
            copy.mime_type = source.mime_type;
            copy.localPath = source.localPath;
            copy.key = source.key == null ? null : source.key.clone();
            copy.iv = source.iv == null ? null : source.iv.clone();
            TLRPC.TL_documentAttributeFilename name = new TLRPC.TL_documentAttributeFilename();
            name.file_name = FileLoader.getDocumentFileName(source);
            copy.file_name_fixed = name.file_name;
            copy.attributes.add(name);
            for (TLRPC.DocumentAttribute attribute : source.attributes) {
                if (attribute instanceof TLRPC.TL_documentAttributeVideo) {
                    TLRPC.TL_documentAttributeVideo video = new TLRPC.TL_documentAttributeVideo();
                    video.w = attribute.w;
                    video.h = attribute.h;
                    video.round_message = attribute.round_message;
                    video.supports_streaming = attribute.supports_streaming;
                    copy.attributes.add(video);
                } else if (attribute instanceof TLRPC.TL_documentAttributeAudio) {
                    TLRPC.TL_documentAttributeAudio audio = new TLRPC.TL_documentAttributeAudio();
                    audio.voice = attribute.voice;
                    copy.attributes.add(audio);
                } else if (attribute instanceof TLRPC.TL_documentAttributeAnimated) {
                    copy.attributes.add(new TLRPC.TL_documentAttributeAnimated());
                }
            }
            document = copy;
            fileName = FileLoader.getAttachFileName(copy);
        }
    }

    private final int account;
    // All mutable entries and publication are confined to UI; at most one lookup per account runs.
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(16, .75f, true);
    private boolean running;

    private VideoFileCache(int account) {
        this.account = account;
        NotificationCenter.getInstance(account).addObserver(this, NotificationCenter.fileLoaded);
        NotificationCenter.getInstance(account).addObserver(this, NotificationCenter.appDidLogout);
    }

    public static boolean isUiThread() {
        return Looper.myLooper() == Looper.getMainLooper();
    }

    public static Result get(int account, TLRPC.Document document, String attachPath) {
        if (!isUiThread()) throw new IllegalStateException("Video cache snapshots belong to UI");
        if (document == null) return null;
        VideoFileCache cache = instances[account];
        if (cache == null) instances[account] = cache = new VideoFileCache(account);
        String key = document.id + ":" + document.dc_id + ":" + document.size + ":"
                + document.mime_type + ":" + FileLoader.getDocumentFileName(document) + ":"
                + Arrays.hashCode(document.key) + ":" + document.localPath + ":" + attachPath;
        Entry entry = cache.entries.get(key);
        if (entry == null) {
            entry = new Entry(key, document, attachPath);
            cache.entries.put(key, entry);
            if (cache.entries.size() > MAX_ENTRIES) {
                cache.entries.remove(cache.entries.keySet().iterator().next());
            }
        }
        if (!entry.inFlight && (!entry.attempted || SystemClock.elapsedRealtime() - entry.checkedAt >= RECHECK_MS)) {
            entry.pending = true;
            cache.drain();
        }
        return entry.result;
    }

    public static File localFile(int account, TLRPC.Document document, MessageObject message) {
        Result result = localResult(account, document, message);
        return result == null ? null : result.file;
    }

    public static Result localResult(int account, TLRPC.Document document, MessageObject message) {
        String path = message != null && message.messageOwner != null && message.getDocument() != null
                && document != null && message.getDocument().id == document.id ? message.messageOwner.attachPath : null;
        return get(account, document, path == null || path.isEmpty() ? null : path);
    }

    private void drain() {
        if (running) return;
        Entry next = null;
        // Prefer recently requested resources; the pending set itself is bounded by the LRU.
        for (Entry entry : entries.values()) {
            if (entry.pending) next = entry;
        }
        if (next == null) return;
        final Entry entry = next;
        entry.pending = false;
        entry.inFlight = true;
        final long generation = entry.generation;
        running = true;
        worker.postRunnable(() -> {
            File found = null;
            boolean success = false;
            try {
                if (entry.attachPath != null && !entry.attachPath.isEmpty()) {
                    File attached = new File(entry.attachPath);
                    if (attached.isFile()) found = attached;
                }
                FileLoader loader = FileLoader.getInstance(account);
                if (found == null) {
                    File file = loader.getPathToAttach(entry.document, null, false, true);
                    if (file != null && file.isFile()) found = file;
                }
                if (found == null) {
                    File file = loader.getPathToAttach(entry.document, null, true, true);
                    if (file != null && file.isFile()) found = file;
                }
                success = true;
            } catch (Exception e) {
                FileLog.e(e);
            }
            final File file = found;
            final boolean checked = success;
            AndroidUtilities.runOnUIThread(() -> {
                running = false;
                entry.inFlight = false;
                if (entries.get(entry.key) == entry && entry.generation == generation) {
                    File previous = entry.result == null ? null : entry.result.file;
                    boolean changed = checked && (entry.result == null || !Objects.equals(previous, file));
                    if (checked) entry.result = new Result(file);
                    entry.attempted = true;
                    entry.checkedAt = SystemClock.elapsedRealtime();
                    if (changed) {
                        NotificationCenter.getInstance(account).postNotificationName(
                                NotificationCenter.videoFileCacheUpdated, entry.document.id);
                    }
                }
                drain();
            });
        });
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.appDidLogout) {
            entries.clear();
        } else if (id == NotificationCenter.fileLoaded && args.length > 0 && args[0] instanceof String) {
            for (Entry entry : entries.values()) {
                if (entry.fileName.equals(args[0])) {
                    entry.generation++;
                    entry.pending = true;
                }
            }
            drain();
        }
    }

    /** Called after deletion, never while holding a filesystem/database lock. */
    public static void invalidateAll() {
        AndroidUtilities.runOnUIThread(() -> {
            for (VideoFileCache cache : instances) {
                if (cache == null) continue;
                for (Entry entry : cache.entries.values()) {
                    entry.generation++;
                    entry.pending = true;
                }
                cache.drain();
            }
        });
    }
}

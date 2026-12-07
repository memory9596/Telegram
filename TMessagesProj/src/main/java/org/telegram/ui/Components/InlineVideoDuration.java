package org.telegram.ui.Components;

import androidx.media3.common.C;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.DiscardingTrackOutput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.mp4.FragmentedMp4Extractor;
import androidx.media3.extractor.mp4.Mp4Extractor;
import androidx.media3.extractor.text.SubtitleParser;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Local, metadata-only timeline reads for chat previews. No decoder or network data source. */
final class InlineVideoDuration {
    private static final ThreadPoolExecutor QUEUE = new ThreadPoolExecutor(1, 1, 30,
            TimeUnit.SECONDS, new ArrayBlockingQueue<>(16), new ThreadPoolExecutor.AbortPolicy());
    private static final LinkedHashMap<String, Long> CACHE = new LinkedHashMap<>(32, .75f, true);
    private static final Map<String, Scan> IN_FLIGHT = new HashMap<>();

    interface Callback {
        void complete(long durationMs);
    }

    /** Worker only: includes the file generation, not just its name (which downloads may reuse). */
    static String identity(File file, long expectedSize) {
        if (file == null || !file.isFile()) return null;
        long length = file.length();
        if (length <= 0 || expectedSize > 0 && length != expectedSize) return null;
        return file.getAbsolutePath() + ':' + length + ':' + file.lastModified();
    }

    private static final class Request extends FutureTask<Void> {
        final Scan scan;
        private boolean started;

        Request(Scan scan, Callback callback) {
            super(() -> {
                callback.complete(scan.duration);
                return null;
            });
            this.scan = scan;
        }

        @Override
        public void run() {
            synchronized (IN_FLIGHT) {
                if (started || isDone()) return;
                started = true;
            }
            // FutureTask isolates callback failures from the other subscribers.
            super.run();
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            synchronized (IN_FLIGHT) {
                if (started || !super.cancel(false)) return false;
                if (scan.requests.remove(this) && scan.requests.isEmpty()) {
                    IN_FLIGHT.remove(scan.key, scan);
                    scan.task.cancel(true);
                    QUEUE.remove(scan.task);
                }
                return true;
            }
        }
    }

    private static final class Scan implements Runnable {
        final File file;
        final long expectedSize;
        final String key;
        final ArrayList<Request> requests = new ArrayList<>();
        final FutureTask<Void> task = new FutureTask<>(this, null);
        long duration;

        Scan(File file, long expectedSize, String key) {
            this.file = file;
            this.expectedSize = expectedSize;
            this.key = key;
        }

        @Override
        public void run() {
            long result = 0;
            try {
                String source = identity(file, expectedSize);
                if (source != null && !task.isCancelled()) {
                    Long cached = CACHE.get(source);
                    long value = cached == null ? scan(file) : cached;
                    if (source.equals(identity(file, expectedSize))) {
                        if (value > 0) {
                            CACHE.put(source, value);
                            while (CACHE.size() > 32) CACHE.remove(CACHE.keySet().iterator().next());
                        }
                        result = value;
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // An unreadable/unsupported timeline must leave native playback usable.
            } finally {
                complete(result);
            }
        }

        private void complete(long result) {
            ArrayList<Request> pending;
            synchronized (IN_FLIGHT) {
                if (task.isCancelled() || IN_FLIGHT.get(key) != this) return;
                duration = result;
                pending = new ArrayList<>(requests);
                requests.clear();
                IN_FLIGHT.remove(key, this);
            }
            // Callbacks may reenter read/cancel; never invoke them under the shared lock.
            for (Request request : pending) request.run();
        }
    }

    static Future<?> read(File file, long expectedSize, Callback callback) {
        // File attributes and cache validation belong exclusively to the worker.
        String key = file == null ? null : file.getAbsolutePath() + ':' + expectedSize;
        Request request;
        synchronized (IN_FLIGHT) {
            Scan scan = IN_FLIGHT.get(key);
            boolean start = scan == null;
            if (start) {
                scan = new Scan(file, expectedSize, key);
                IN_FLIGHT.put(key, scan);
            }
            request = new Request(scan, callback);
            scan.requests.add(request);
            if (!start) return request;
            try {
                QUEUE.execute(scan.task);
                return request;
            } catch (RejectedExecutionException e) {
                IN_FLIGHT.remove(key, scan);
                scan.requests.clear();
            }
        }
        request.run();
        return request;
    }

    /** Uses the same tfdt/trun and edit-list parser as playback, skipping every mdat. */
    static long scan(File file) throws IOException {
        FragmentedMp4Extractor extractor = new FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED,
                FragmentedMp4Extractor.FLAG_ENABLE_INDEX_SEEKING
                        | FragmentedMp4Extractor.FLAG_DISABLE_ARTWORK_METADATA);
        extractor.setReadFragmentMetadataOnly();
        ExtractorOutput output = new ExtractorOutput() {
            private final TrackOutput discard = new DiscardingTrackOutput();
            @Override public TrackOutput track(int id, int type) { return discard; }
            @Override public void endTracks() { }
            @Override public void seekMap(SeekMap seekMap) { }
        };
        Extractor selected = extractor;
        try (RandomAccessFile inputFile = new RandomAccessFile(file, "r")) {
            long length = inputFile.length();
            // Bound both metadata bytes and wall time, including pathological boxes/fragments.
            long[] bytes = {0};
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            androidx.media3.common.DataReader reader = (buffer, offset, count) -> {
                if (Thread.currentThread().isInterrupted() || System.nanoTime() > deadline
                        || (bytes[0] += count) > 16 * 1024 * 1024) {
                    throw new InterruptedIOException("Preview metadata budget exhausted");
                }
                return inputFile.read(buffer, offset, count);
            };
            DefaultExtractorInput input = new DefaultExtractorInput(reader, 0, length);
            if (extractor.sniff(input)) {
                extractor.setReadFragmentMetadataOnly();
            } else {
                inputFile.seek(0);
                input = new DefaultExtractorInput(reader, 0, length);
                Mp4Extractor mp4 = new Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED,
                        Mp4Extractor.FLAG_DISABLE_ARTWORK_METADATA);
                if (!mp4.sniff(input)) return 0;
                mp4.setReadSampleMetadataOnly();
                selected = mp4;
            }
            input.resetPeekPosition();
            selected.init(output);
            PositionHolder seek = new PositionHolder();
            for (int steps = 0; steps < 65536; steps++) {
                if (Thread.currentThread().isInterrupted() || System.nanoTime() > deadline) return 0;
                int result = selected.read(input, seek);
                if (result == Extractor.RESULT_END_OF_INPUT) {
                    long us = selected == extractor ? extractor.getFragmentMetadataDurationUs()
                            : ((Mp4Extractor) selected).getSampleMetadataDurationUs();
                    return us > 0 && us != C.TIME_UNSET && us / 1000 < Integer.MAX_VALUE
                            ? (us + 999) / 1000 : 0;
                }
                if (result == Extractor.RESULT_SEEK) {
                    if (seek.position < 0 || seek.position > length) return 0;
                    inputFile.seek(seek.position);
                    input = new DefaultExtractorInput(reader, seek.position, length);
                }
            }
            return 0;
        } finally {
            selected.release();
        }
    }
}

package org.telegram.messenger;

public interface FileLoadOperationStream {
    void newDataAvailable();

    default boolean isFragmentIndexScan() {
        return false;
    }

    /** Returns the active read's [start, end) snapshot, or null. Do not mutate the array. */
    default long[] getStreamReadRange() {
        return null;
    }

    default long getStreamStartOffset() {
        return 0;
    }

    default long getStreamEndOffset() {
        return Long.MAX_VALUE;
    }
}

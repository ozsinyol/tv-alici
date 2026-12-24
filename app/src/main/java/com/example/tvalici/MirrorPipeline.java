package com.example.tvalici;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** Android-independent components of the AirPlay video input pipeline. */
final class MirrorPipeline {
    private MirrorPipeline() {}

    static void readPayload(DataInputStream input, byte[] payload, int size) throws IOException {
        // Pooled capacity may extend well into subsequent packets.
        input.readFully(payload, 0, size);
    }

    static final int MAX_PACKET_BYTES = 16 * 1024 * 1024;
    static final int MAX_QUEUE_BYTES = 32 * 1024 * 1024;
    static final int MAX_QUEUE_FRAMES = 120;
    static final int MAX_POOL_BYTES = 8 * 1024 * 1024;

    /**
     * Maps the sender's unsigned 32.32-second clock to session-relative microseconds.
     * Subtraction also works across wraparound. The arrival clock is used only if the
     * source clock is absent, repeated, backwards or discontinuous. Keep PTS unique
     * and monotonic for low-latency streams even when the sender resets its clock.
     */
    static final class SourceClock {
        private boolean started;
        private long anchorRaw, anchorPts, lastRaw, lastPts, lastArrival;
        private boolean sourceValid;

        long next(long raw, long arrivalNs) {
            if (!started) {
                started = true;
                sourceValid = raw != 0;
                anchorRaw = lastRaw = raw;
                lastArrival = arrivalNs;
                return 0;
            }
            long arrivalUs = Math.max(1, (arrivalNs - lastArrival) / 1000);
            double stepUs = (raw - lastRaw) * (1_000_000.0 / 4294967296.0);
            long result;
            // Permit genuine long pauses if both clocks advanced by roughly the same amount.
            boolean plausible = sourceValid && stepUs > 0 &&
                    (stepUs <= 5_000_000 || Math.abs(stepUs - arrivalUs) <= 2_000_000);
            if (plausible) {
                long sourceUs = Math.round((raw - anchorRaw) * (1_000_000.0 / 4294967296.0));
                result = Math.max(lastPts + 1, anchorPts + sourceUs);
            } else {
                result = lastPts + arrivalUs;
                anchorRaw = raw;
                anchorPts = result;
            }
            sourceValid = raw != 0 || plausible;
            lastRaw = raw;
            lastArrival = arrivalNs;
            lastPts = result;
            return result;
        }
    }

    /**
     * Power-of-two frame arrays; small number per bucket and a global retained-byte cap.
     * Large frames are never retained. A closed pool cannot retain late returns.
     */
    static final class BufferPool {
        private final Map<Integer, ArrayDeque<byte[]>> buckets = new HashMap<>();
        private int retained;
        private boolean closed;

        synchronized byte[] acquire(int size) {
            if (size < 0 || size > MAX_PACKET_BYTES) throw new IllegalArgumentException("frame size");
            int capacity = Math.max(1024, Integer.highestOneBit(Math.max(1, size - 1)) << 1);
            if (size <= 1024) capacity = 1024;
            ArrayDeque<byte[]> bucket = buckets.get(capacity);
            if (bucket != null && !bucket.isEmpty()) {
                retained -= capacity;
                return bucket.removeFirst();
            }
            return new byte[capacity];
        }

        synchronized void recycle(byte[] data) {
            int size = data.length;
            if (closed || size < 1024 || size > 2 * 1024 * 1024 ||
                    (size & (size - 1)) != 0 || retained + size > MAX_POOL_BYTES) return;
            ArrayDeque<byte[]> bucket = buckets.get(size);
            if (bucket == null) {
                bucket = new ArrayDeque<>();
                buckets.put(size, bucket);
            }
            if (bucket.size() >= 4) return;
            bucket.addFirst(data);
            retained += size;
        }

        synchronized int retainedBytes() { return retained; }

        synchronized void close() {
            closed = true;
            buckets.clear();
            retained = 0;
        }
    }

    static final class Frame {
        final byte[] data;
        final int len;
        final long arrivedNs, targetNs, ptsUs, generation;

        Frame(byte[] data, int len, long arrivedNs, long targetNs, long ptsUs, long generation) {
            this.data = data;
            this.len = len;
            this.arrivedNs = arrivedNs;
            this.targetNs = targetNs;
            this.ptsUs = ptsUs;
            this.generation = generation;
        }

        long baseNs() {
            return targetNs != 0 && targetNs - arrivedNs <= 500_000_000L ? targetNs : arrivedNs;
        }
    }

    /** Hard frame and allocated-byte limits, including while the decoder is starting. */
    static final class FrameQueue {
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition available = lock.newCondition();
        private final ArrayDeque<Frame> frames = new ArrayDeque<>();
        private int bytes;
        private boolean closed;

        boolean offer(Frame frame, int softLimit) {
            lock.lock();
            try {
                if (closed || frames.size() >= Math.min(softLimit, MAX_QUEUE_FRAMES) ||
                        frame.data.length > MAX_QUEUE_BYTES - bytes) return false;
                frames.addLast(frame);
                bytes += frame.data.length;
                available.signal();
                return true;
            } finally { lock.unlock(); }
        }

        Frame poll(long timeoutMs) throws InterruptedException {
            long remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            lock.lockInterruptibly();
            try {
                while (frames.isEmpty() && !closed && remaining > 0) {
                    remaining = available.awaitNanos(remaining);
                }
                Frame frame = frames.pollFirst();
                if (frame != null) bytes -= frame.data.length;
                return frame;
            } finally { lock.unlock(); }
        }

        Frame peek() {
            lock.lock();
            try { return frames.peekFirst(); }
            finally { lock.unlock(); }
        }

        int size() {
            lock.lock();
            try { return frames.size(); }
            finally { lock.unlock(); }
        }

        int bytes() {
            lock.lock();
            try { return bytes; }
            finally { lock.unlock(); }
        }

        int clear(BufferPool pool) {
            lock.lock();
            try {
                int count = frames.size();
                for (Frame f : frames) pool.recycle(f.data);
                frames.clear();
                bytes = 0;
                return count;
            } finally { lock.unlock(); }
        }

        int close(BufferPool pool) {
            lock.lock();
            try {
                closed = true;
                int count = clear(pool);
                available.signalAll();
                return count;
            } finally { lock.unlock(); }
        }
    }
}

package com.example.tvalici;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/** Standalone JVM tests, no Android SDK, network or third-party dependencies. */
public final class MirrorPipelineTest {
    private static int checks;
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }
    private static long ticks(double seconds) {
        return Math.round(seconds * 4294967296.0);
    }
    private static MirrorPipeline.Frame frame(byte[] data, long generation) {
        return new MirrorPipeline.Frame(data, data.length, 100, 200, 300, generation);
    }

    private static void packetBoundaries() throws IOException {
        MirrorPipeline.BufferPool pool = new MirrorPipeline.BufferPool();
        for (int size : new int[] {43503, 79188, 118308, 42897, 65536, 0}) {
            byte[] wire = new byte[size + 128 + 37];
            wire[size] = 37;
            wire[size + 4] = 1;
            DataInputStream input = new DataInputStream(new ByteArrayInputStream(wire));
            byte[] payload = pool.acquire(size);
            MirrorPipeline.readPayload(input, payload, size);
            byte[] header = new byte[128];
            input.readFully(header);
            check(header[0] == 37 && header[4] == 1 && input.available() == 37,
                    "next packet intact after " + size + " bytes");
            pool.recycle(payload);
        }
        pool.close();
    }

    private static void clocks() {
        for (int fps : new int[] {24, 30, 60}) {
            MirrorPipeline.SourceClock clock = new MirrorPipeline.SourceClock();
            long start = ticks(10000);
            long last = -1;
            for (int i = 0; i < fps * 10; i++) {
                // Independent sender cadence despite alternating network delays.
                long arrival = 1_000_000_000L + Math.round(i * 1e9 / fps) + (i % 2) * 7_000_000L;
                long pts = clock.next(start + ticks((double) i / fps), arrival);
                check(Math.abs(pts - Math.round(i * 1e6 / fps)) <= 1, fps + " fps source cadence");
                check(pts > last, "monotonic PTS");
                last = pts;
            }
        }
        MirrorPipeline.SourceClock c = new MirrorPipeline.SourceClock();
        check(c.next(-ticks(0.02), 100_000_000L) == 0, "initial negative signed raw");
        check(c.next(0, 120_000_000L) == 20_000, "unsigned wrap through zero");
        check(c.next(ticks(0.02), 140_000_000L) == 40_000, "continue after wrap");
        c = new MirrorPipeline.SourceClock();
        check(c.next(0, 100_000_000L) == 0, "missing clock start");
        check(c.next(0, 133_000_000L) == 33_000, "missing clock arrival fallback");
        check(c.next(ticks(10), 160_000_000L) == 60_000, "clock appears");
        check(c.next(ticks(10.04), 170_000_000L) == 100_000, "source restored");
        check(c.next(ticks(10.04), 180_000_000L) == 110_000, "duplicate timestamp");
        check(c.next(ticks(9), 190_000_000L) == 120_000, "backward reset");
        check(c.next(ticks(200), 200_000_000L) == 130_000, "forward discontinuity");
        check(c.next(ticks(210), 10_200_000_000L) == 10_130_000, "genuine long pause");
    }

    private static void poolAndQueue() throws InterruptedException {
        MirrorPipeline.BufferPool pool = new MirrorPipeline.BufferPool();
        byte[] small = pool.acquire(1500);
        check(small.length == 2048, "bucket sizing");
        pool.recycle(small);
        check(pool.acquire(1500) == small, "actual reuse");
        check(pool.retainedBytes() == 0, "checkout decrements retained bytes");
        check(pool.acquire(MirrorPipeline.MAX_PACKET_BYTES).length == MirrorPipeline.MAX_PACKET_BYTES, "maximum packet");
        try {
            pool.acquire(MirrorPipeline.MAX_PACKET_BYTES + 1);
            throw new AssertionError("oversize accepted");
        } catch (IllegalArgumentException expected) { checks++; }

        MirrorPipeline.FrameQueue q = new MirrorPipeline.FrameQueue();
        for (int i = 0; i < MirrorPipeline.MAX_QUEUE_FRAMES; i++) {
            check(q.offer(frame(pool.acquire(1000), 1), Integer.MAX_VALUE), "startup capacity");
        }
        byte[] rejected = pool.acquire(1000);
        check(!q.offer(frame(rejected, 1), Integer.MAX_VALUE), "hard frame cap");
        pool.recycle(rejected);
        MirrorPipeline.Frame held = q.poll(0);
        check(held != null && held.generation == 1, "FIFO / generation");
        check(q.bytes() == (MirrorPipeline.MAX_QUEUE_FRAMES - 1) * 1024, "allocated bytes, not payload length");
        check(q.clear(pool) == MirrorPipeline.MAX_QUEUE_FRAMES - 1, "clear count");
        check(q.size() == 0 && q.bytes() == 0, "clear zeroes queue");
        check(pool.acquire(1000) != held.data, "scheduler-held frame not recycled by clear");
        pool.recycle(held.data);

        for (int i = 0; i < 2; i++) {
            check(q.offer(frame(pool.acquire(MirrorPipeline.MAX_PACKET_BYTES), 2), 120), "byte capacity");
        }
        check(!q.offer(frame(pool.acquire(1024), 2), 120), "hard byte cap");
        check(q.clear(pool) == 2, "clear large arrays");
        check(q.offer(frame(pool.acquire(1024), 3), 1), "soft limit");
        check(!q.offer(frame(pool.acquire(1024), 3), 1), "soft overflow");
        check(q.close(pool) == 1, "close releases remaining");
        check(q.poll(0) == null, "closed empty");
        check(!q.offer(frame(pool.acquire(1024), 4), 120), "closed rejects producer");

        for (int i = 0; i < 20; i++) pool.recycle(new byte[2 * 1024 * 1024]);
        check(pool.retainedBytes() <= MirrorPipeline.MAX_POOL_BYTES, "retained byte cap");
        pool.close();
        pool.recycle(small);
        check(pool.retainedBytes() == 0, "late recycle after close");
    }

    private static void producerConsumer() throws Exception {
        MirrorPipeline.BufferPool p = new MirrorPipeline.BufferPool();
        MirrorPipeline.FrameQueue q = new MirrorPipeline.FrameQueue();
        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                started.countDown();
                for (int i = 0; i < 500; i++) {
                    MirrorPipeline.Frame f = q.poll(3000);
                    if (f == null || f.ptsUs != i || f.data[0] != (byte) i) {
                        throw new AssertionError("FIFO or buffer ownership");
                    }
                    p.recycle(f.data);
                }
            } catch (Throwable ex) { failure.set(ex); }
        });
        t.start();
        started.await();
        for (int i = 0; i < 500; i++) {
            byte[] b = p.acquire(1024);
            b[0] = (byte) i;
            MirrorPipeline.Frame f = new MirrorPipeline.Frame(b, 1, 0, 0, i, 0);
            long deadline = System.nanoTime() + 3_000_000_000L;
            while (!q.offer(f, 20)) {
                if (System.nanoTime() > deadline) throw new AssertionError("producer stuck");
                Thread.yield();
            }
        }
        t.join(5000);
        check(!t.isAlive() && failure.get() == null, "concurrent producer/consumer: " + failure.get());
        check(q.size() == 0 && q.bytes() == 0, "concurrent accounting");
        q.close(p);
        p.close();
    }

    public static void main(String[] args) throws Exception {
        packetBoundaries();
        clocks();
        poolAndQueue();
        producerConsumer();
        System.out.println("MirrorPipeline: " + checks + " checks passed");
    }
}

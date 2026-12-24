# AirPlay mirroring pipeline — phase 1

The receiver continues decrypting every type-0 packet before any frame drop so
the continuous AES-CTR stream stays aligned. AVCC conversion and the existing
jitter/AV offset settings remain in place. Sender 32.32 timestamps are mapped to
session-relative microsecond PTS; if a timestamp is missing, repeated, backwards
or discontinuous, local arrival time bridges the discontinuity. PTS stays unique
and increasing (this is not a new B-frame/reordering implementation).

The existing low-latency output policy is unchanged: when multiple decoder
outputs are ready, only the newest is sent to the Surface. Overload or input
failure discards the backlog and resumes at an IDR; generation invalidation also
cancels the frame held by the scheduler. The queue is bounded even at startup
(120 frames and 32 MiB of allocated arrays; steady-state soft limit is 30 plus
the configured delay allowance). The pool retains at most 8 MiB, with four
arrays per bucket, and does not retain arrays over 2 MiB. A receiver-held and a
scheduler-held frame are outside the queue bound; this is not a cap on the
whole process or native MediaCodec allocations.

Statistics:
- **Mirror in fps**: valid received H.264 frames, not displayed FPS.
- **Surface fps**: frames released to the Surface with render=true, not a
  measurement of the TV panel/vsync or a glass-to-glass latency measurement.
- **In-drops / out-skips**: locally discarded input frames and decoder output
  buffers intentionally not sent to the Surface.
- **Queue**: waiting frame count and allocated array capacity, excluding the
  scheduler-held frame; **In/codec**: latest arrival-to-input submission and
  submission-to-output-ready delays (includes intentional buffering on input).
- **To surf**: latest packet arrival-to-Surface submission time.
  Only matched PTS samples are included in latency averages.

## Verification

Run `bash tests/run-mirror-pipeline.sh` with Java 17+. These standalone JVM tests
exercise sender cadence at 24/30/60 FPS, discontinuities, wraparound, queue
bounds, pool reuse and producer/consumer ownership. The APK CI build also runs
the tests. The tests do not emulate Android MediaCodec or the TV display.

Before merging, install the PR build on the target Toshiba/Vestel Android TV
and compare against main on the same Wi-Fi network:
- Start/stop and reconnect iPhone mirroring several times; confirm first IDR,
  portrait/landscape changes and resolution/SPS/PPS changes.
- Play unprotected moving content at variable rates and with 0/manual/auto
  buffering; check picture continuity and A/V offset controls.
- Under impaired Wi-Fi or decoder load, check queue limits, drops and recovery
  at an IDR, then verify low-latency operation returns.
- Compare input/surface FPS and arrival-to-Surface delay; confirm no freezes
  or regressions and observe memory/GC over a sustained session.

Do not infer an actual latency improvement until these device measurements
have been collected.

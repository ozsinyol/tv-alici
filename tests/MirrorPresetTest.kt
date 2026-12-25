package com.example.tvalici

fun main() {
    SyncSettings.mirrorLive = true
    SyncSettings.autoJitterMs = 120
    check(MirrorPreset.current() == MirrorPreset.BALANCED)
    check(MirrorPreset.step(false) == MirrorPreset.GAME)
    check(MirrorPreset.step(true) == MirrorPreset.CINEMA)
    SyncSettings.jitterBufferMs = MirrorPreset.CINEMA.bufferMs
    check(MirrorPreset.current() == MirrorPreset.CINEMA)
    check(SyncSettings.audioDelayMs == 120)
    check(MirrorPreset.step(true) == MirrorPreset.GAME)
    SyncSettings.jitterBufferMs = MirrorPreset.GAME.bufferMs
    check(SyncSettings.effectiveJitterMs == 0 && SyncSettings.audioDelayMs == 0)
    check(MirrorPreset.step(false) == MirrorPreset.CINEMA)
    SyncSettings.jitterBufferMs = 60
    check(MirrorPreset.current() == null)
    check(MirrorPreset.step(true) == MirrorPreset.BALANCED)
    check(SyncSettings.jitterBufferMs == 60)
    val adaptive = AdaptiveBuffer()
    var current = 80
    fun feed(count: Int, ms: Long, enabled: Boolean = true) {
        repeat(count) { current = adaptive.sample(ms * 1_000_000L, current, enabled) }
    }
    feed(1, 200)
    feed(149, 5)
    check(current == 80)
    feed(60, 110)
    check(current == 120)
    feed(449, 5)
    check(current == 120)
    feed(1, 5)
    check(current == 100)
    feed(1000, 200, false)
    check(current == 100)
    feed(1000, 250)
    check(current == SyncSettings.AUTO_MAX_MS)
    feed(4500, 1)
    check(current == SyncSettings.AUTO_MIN_MS)
    println("Mirror preset and adaptive buffer checks passed")
}

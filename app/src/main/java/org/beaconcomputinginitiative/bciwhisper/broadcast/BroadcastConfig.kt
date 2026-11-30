/*
 * BEACON COMPUTING INITIATIVE
 * BCIAndroid Live Broadcast Configuration
 * Developer Seal: CJB-DEV-2026
 * Integrity: SHA-256 emitted by Android CI for each committed revision.
 */
package org.beaconcomputinginitiative.bciwhisper.broadcast

object BroadcastConfig {
    const val STREAM_ID =
        "bciwhisper-main"

    const val OUTPUT_CODEC =
        "mp3"

    const val PUBLIC_PLAYER_URL =
        "https://bciwhisper-live.onrender.com/player"

    const val STREAM_URL =
        "https://bciwhisper-live.onrender.com/live/bciwhisper-main"

    const val PUBLISH_URL =
        "wss://bciwhisper-live.onrender.com/api/v1/publish/bciwhisper-main"

    const val PUBLISHER_ID =
        "bciwhisper-android"

    const val PROTOCOL =
        "bci-broadcast-v1"

    const val INPUT_CODEC =
        "pcm_s16le"

    const val SAMPLE_RATE =
        44_100

    const val CHANNELS =
        1

    const val BITRATE_KBPS =
        128
}

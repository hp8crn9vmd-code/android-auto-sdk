package auto.phone.sdk

import aap_protobuf.service.mediaplayback.message.MediaPlaybackMetadataOuterClass.MediaPlaybackMetadata
import aap_protobuf.service.mediaplayback.message.MediaPlaybackStatusOuterClass.MediaPlaybackStatus
import com.google.protobuf.ByteString

/** The track for the car's own media display. [albumArt] is a PNG. */
class NowPlaying(
    val title: String,
    val artist: String = "",
    val album: String = "",
    val durationSeconds: Int = 0,
    val albumArt: ByteArray? = null,
) {
    init {
        require(durationSeconds >= 0)
        require(albumArt == null || isPng(albumArt)) { "the album art must be a PNG of at most $MAX_IMAGE bytes" }
    }

    internal fun message(): MediaPlaybackMetadata = MediaPlaybackMetadata.newBuilder()
        .setSong(title).setArtist(artist).setAlbum(album).setDurationSeconds(durationSeconds)
        .also { message -> albumArt?.let { message.setAlbumArt(ByteString.copyFrom(it)) } }
        .build()
}

/** [source] is the name of the app that plays, for the driver. */
data class PlaybackState(
    val state: MediaPlaybackStatus.State,
    val positionSeconds: Int = 0,
    val source: String = "",
    val shuffle: Boolean = false,
    val repeat: Boolean = false,
    val repeatOne: Boolean = false,
) {
    init {
        require(positionSeconds >= 0)
    }

    internal fun message(): MediaPlaybackStatus = MediaPlaybackStatus.newBuilder()
        .setState(state).setMediaSource(source).setPlaybackSeconds(positionSeconds)
        .setShuffle(shuffle).setRepeat(repeat).setRepeatOne(repeatOne)
        .build()

    /** The state [seconds] later, for a car that connects again meanwhile. */
    internal fun after(seconds: Int): PlaybackState =
        if (state == MediaPlaybackStatus.State.PLAYING) copy(positionSeconds = positionSeconds + seconds) else this
}

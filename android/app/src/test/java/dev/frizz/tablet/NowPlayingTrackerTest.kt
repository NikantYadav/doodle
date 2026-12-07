package dev.frizz.tablet

import dev.frizz.tablet.net.UiCard
import dev.frizz.tablet.nowplaying.Artwork
import dev.frizz.tablet.nowplaying.HubPlaceholder
import dev.frizz.tablet.nowplaying.NowPlayingTracker
import dev.frizz.tablet.nowplaying.PlayState
import dev.frizz.tablet.nowplaying.PositionClock
import dev.frizz.tablet.nowplaying.SessionSnapshot
import dev.frizz.tablet.nowplaying.Status
import dev.frizz.tablet.nowplaying.TrackKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NowPlayingTrackerTest {
    private var now = 1_000L
    private val t = NowPlayingTracker({ now }, ownPackage = "dev.frizz.tablet")
    private val artA = Artwork("art-a", tint = 0x112233)
    private val artB = Artwork("art-b", tint = 0x445566)
    private val artC = Artwork("art-c", tint = 0x778899)

    private fun snap(
        id: String = "s1", pkg: String = "com.spotify.music", mediaId: String? = "spotify:track:A", title: String? = "Alpha",
        artist: String? = "Ann", album: String? = "Album One", dur: Long = 200_000, art: Artwork? = null,
        state: PlayState = PlayState.PLAYING, pos: Long = 0, at: Long = now, speed: Float = 1f, remote: Boolean = false,
    ) = SessionSnapshot(id, pkg, mediaId, title, artist, album, dur, art, state, pos, at, speed, remote)

    private fun cur() = t.state.value

    // ---- ordering and artwork -------------------------------------------------------------------------------

    @Test fun newTitleNeverPairsWithOldArtwork() {
        t.onSession(snap(art = artA))
        assertEquals(artA, cur()!!.track.art)
        now = 50_000
        // skip: metadata of the next song arrives still carrying the previous song's picture (other album)
        t.onSession(snap(mediaId = "spotify:track:B", title = "Beta", album = "Album Two", art = artA))
        assertEquals("Beta", cur()!!.track.title)
        assertNull("old picture must not be shown with the new title", cur()!!.track.art)
        now = 50_300
        t.onSession(snap(mediaId = "spotify:track:B", title = "Beta", album = "Album Two", art = artB))
        assertEquals(artB, cur()!!.track.art)
        assertEquals(0x445566, cur()!!.track.art!!.tint)
    }

    @Test fun missingArtworkOfNewTrackStaysEmptyUntilItArrives() {
        t.onSession(snap(art = artA))
        now = 40_000
        t.onSession(snap(mediaId = "spotify:track:B", title = "Beta", album = "Album Two", art = null))
        assertNull(cur()!!.track.art)
        now = 41_000
        t.onSession(snap(mediaId = "spotify:track:B", title = "Beta", album = "Album Two", art = artB))
        assertEquals("art-b", cur()!!.track.art!!.id)
    }

    @Test fun sameAlbumKeepsTheSamePictureAtOnce() {
        t.onSession(snap(art = artA))
        now = 30_000
        t.onSession(snap(mediaId = "spotify:track:B", title = "Beta", album = "Album One", art = artA))
        assertEquals(artA, cur()!!.track.art)
    }

    @Test fun heldBackPictureIsAcceptedAfterTheGracePeriod() {
        t.onSession(snap(art = artA))
        now = 30_000
        t.onSession(snap(mediaId = "spotify:track:B", title = "Beta", album = "Album Two", art = artA))
        assertNull(cur()!!.track.art)
        assertEquals(32_500L, t.nextDeadline())
        now = 32_400; t.tick(); assertNull(cur()!!.track.art)
        now = 32_500; t.tick(); assertEquals(artA, cur()!!.track.art)   // a single with the same cover is legitimate
    }

    @Test fun artworkCanBeRefinedForTheSameTrack() {
        t.onSession(snap(art = artA))
        now = 2_000
        t.onSession(snap(art = artB))
        assertEquals(artB, cur()!!.track.art)
    }

    @Test fun newPositionClockOfNewTrackReplacesTheOldOne() {
        t.onSession(snap(pos = 150_000, at = 1_000))
        now = 60_000
        // metadata of track B arrives first, playback state is still the old one
        t.onSession(snap(mediaId = "spotify:track:B", title = "Beta", pos = 150_000, at = 1_000))
        var c = cur()!!.clock
        assertFalse(c.fresh); assertNull(c.positionAt(now))
        now = 60_100
        t.onSession(snap(mediaId = "spotify:track:B", title = "Beta", pos = 0, at = 60_050))
        c = cur()!!.clock
        assertTrue(c.fresh); assertEquals(550L, c.positionAt(60_600))
    }

    @Test fun positionOfPreviousTrackIsGivenUpAfterAWhile() {
        t.onSession(snap(pos = 0, at = 1_000))
        now = 60_000
        t.onSession(snap(mediaId = "spotify:track:B", title = "Beta", pos = 0, at = 1_000))
        assertTrue(cur()!!.clock.syncable)
        now = 64_001; t.tick()
        assertFalse("no fresh position ever came: stop pretending to be synced", cur()!!.clock.syncable)
    }

    @Test fun playbackBeforeMetadataIsStillFresh() {
        t.onSession(snap(pos = 100_000, at = 1_000))
        now = 60_000
        t.onSession(snap(mediaId = "spotify:track:A", title = "Alpha", state = PlayState.BUFFERING, pos = 0, at = 59_500)) // skipping
        t.onSession(snap(mediaId = "spotify:track:B", title = "Beta", state = PlayState.PLAYING, pos = 0, at = 59_900))
        assertTrue(cur()!!.clock.fresh)
    }

    @Test fun lateOlderPlaybackUpdateIsIgnored() {
        now = 10_000
        t.onSession(snap(pos = 5_000, at = 10_000))
        t.onSession(snap(pos = 1_000, at = 4_000))      // an older update delivered late
        assertEquals(5_000L, cur()!!.clock.positionMs)
    }

    @Test fun blankTitleSnapshotKeepsTheTrackAndUpdatesPlayback() {
        t.onSession(snap(art = artA))
        now = 5_000
        t.onSession(snap(title = null, mediaId = null, state = PlayState.PAUSED, pos = 4_000, at = 5_000))
        assertEquals("Alpha", cur()!!.track.title)
        assertEquals(Status.PAUSED, cur()!!.status)
        assertEquals(artA, cur()!!.track.art)
    }

    @Test fun durationArrivingLaterDoesNotChangeTheTrackOrArt() {
        t.onSession(snap(dur = 0, art = artA, mediaId = null))
        val key = cur()!!.track.key
        now = 2_000
        t.onSession(snap(dur = 215_000, art = artA, mediaId = null))
        assertEquals(key, cur()!!.track.key)
        assertEquals(215_000L, cur()!!.track.durationMs)
        assertEquals(artA, cur()!!.track.art)
    }

    @Test fun appRestartWhileMusicPlaysShowsItAtOnceWithAnOldPositionStamp() {
        now = 900_000
        t.onSession(snap(pos = 0, at = 810_000))          // the song started 90 s ago, long before this process did
        val c = cur()!!.clock
        assertTrue(c.fresh); assertTrue(c.syncable)
        assertEquals(90_000L, c.positionAt(now))
    }

    // ---- expiry, sessions, listening epochs ---------------------------------------------------------------------

    @Test fun pausedTrackStaysShownThenExpiresAfterFiveMinutes() {
        t.onSession(snap(state = PlayState.PAUSED, pos = 7_000, at = 1_000))
        assertEquals(Status.PAUSED, cur()!!.status)
        assertEquals(1_000 + 300_000L, t.nextDeadline())
        now = 1_000 + 299_999; t.tick(); assertNotNull(cur())
        now = 1_000 + 300_000; t.tick(); assertNull(cur())
    }

    @Test fun pauseForAConversationDoesNotStartANewListeningSession() {
        t.onSession(snap())
        val e = cur()!!.epoch
        now = 20_000; t.onSession(snap(state = PlayState.PAUSED, pos = 19_000, at = now))
        now = 80_000; t.onSession(snap(state = PlayState.PLAYING, pos = 19_000, at = now))
        assertEquals(e, cur()!!.epoch)
        // skipping to another song does not either
        now = 100_000; t.onSession(snap(mediaId = "spotify:track:B", title = "Beta", at = now))
        assertEquals(e, cur()!!.epoch)
    }

    @Test fun musicStartingAfterTheRowExpiredIsANewListeningSession() {
        t.onSession(snap(state = PlayState.PAUSED, at = 1_000))
        val e = cur()!!.epoch
        now = 400_000; t.tick(); assertNull(cur())
        t.onSession(snap(state = PlayState.PLAYING, at = now))
        assertEquals(e + 1, cur()!!.epoch)
    }

    @Test fun endedSessionDisappearsSoon() {
        t.onSession(snap())
        now = 5_000
        t.onSessionGone("s1")
        assertNotNull(cur()); assertEquals(Status.PAUSED, cur()!!.status)
        now = 14_999; t.tick(); assertNotNull(cur())
        now = 15_000; t.tick(); assertNull(cur())
    }

    @Test fun stoppedStateIsRemovedAfterTheGrace() {
        t.onSession(snap())
        now = 5_000; t.onSession(snap(state = PlayState.STOPPED, pos = 0, at = 5_000))
        assertNotNull(cur())
        now = 15_000; t.tick(); assertNull(cur())
    }

    @Test fun syncSessionsDropsMissingOnes() {
        t.onSession(snap(id = "a")); t.onSession(snap(id = "b", pkg = "x.y", mediaId = "m", title = "Other"))
        now = 2_000
        t.syncSessions(setOf("b"))
        now = 13_000; t.tick()
        assertEquals("b", cur()!!.sessionId)
    }

    @Test fun spotifyKilledAndRestartedSwitchesToTheNewSessionAtOnce() {
        t.onSession(snap(id = "old", art = artA))
        now = 10_000
        t.onSessionGone("old")
        now = 12_000
        t.onSession(snap(id = "new", mediaId = "spotify:track:B", title = "Beta", album = "Album Two", art = artB, pos = 0, at = now))
        assertEquals("new", cur()!!.sessionId)
        assertEquals("Beta", cur()!!.track.title)
        assertEquals(artB, cur()!!.track.art)
    }

    @Test fun playingPlayerBeatsPausedOneAndIsKept() {
        t.onSession(snap(id = "sp", state = PlayState.PAUSED, at = 1_000))
        now = 2_000
        t.onSession(snap(id = "yt", pkg = "com.google.android.apps.youtube.music", mediaId = "yt1", title = "Gamma", state = PlayState.PLAYING, at = now))
        assertEquals("yt", cur()!!.sessionId)
        now = 3_000
        t.onSession(snap(id = "sp", state = PlayState.PLAYING, at = now))     // both playing: the shown one stays
        assertEquals("yt", cur()!!.sessionId)
        now = 4_000
        t.onSession(snap(id = "yt", pkg = "com.google.android.apps.youtube.music", mediaId = "yt1", title = "Gamma", state = PlayState.PAUSED, at = now))
        assertEquals("sp", cur()!!.sessionId)
    }

    @Test fun framesOwnVideoSessionIsIgnored() {
        t.onSession(snap(id = "own", pkg = "dev.frizz.tablet", title = "Some video"))
        assertNull(cur())
        t.onSession(snap(id = "sp"))
        assertEquals("sp", cur()!!.sessionId)
    }

    // ---- position maths ----------------------------------------------------------------------------------------

    private fun clock(pos: Long = 10_000, at: Long = 1_000, speed: Float = 1f, playing: Boolean = true, dur: Long = 60_000,
                      syncable: Boolean = true, fresh: Boolean = true) = PositionClock(pos, at, speed, playing, dur, syncable, fresh)

    @Test fun positionAdvancesOnlyWhilePlayingScaledBySpeed() {
        assertEquals(13_000L, clock().positionAt(4_000))
        assertEquals(13_000L, clock(speed = 1.5f).positionAt(3_000))
        assertEquals(10_000L, clock(playing = false).positionAt(500_000))
        assertEquals("speed 0 while playing is a player quirk, not a frozen song", 18_000L, clock(speed = 0f).positionAt(9_000))
        assertEquals("elapsed time can never run backwards", 10_000L, clock().positionAt(500))
    }

    @Test fun seekAndSkipAreNewClocks() {
        assertEquals(30_000L, clock(pos = 30_000, at = 5_000).positionAt(5_000))       // seek
        assertEquals(0L, clock(pos = 0, at = 7_000).positionAt(7_000))                  // skip: restarts at 0
    }

    @Test fun positionIsClampedAndUntrustedOutOfRange() {
        assertEquals(60_000L, clock().positionAt(1_000 + 51_000))
        assertNull("far past the end belongs to another track", clock().positionAt(1_000 + 200_000))
    }

    @Test fun unreliablePositionGivesNull() {
        assertNull(clock(syncable = false).positionAt(2_000))     // remote playback or unknown position
        assertNull(clock(fresh = false).positionAt(2_000))
    }

    @Test fun remotePlaybackAndUnknownPositionAreNotSyncable() {
        t.onSession(snap(remote = true))
        assertFalse(cur()!!.clock.syncable)
        now = 2_000
        t.onSession(snap(remote = false, pos = -1))
        assertFalse(cur()!!.clock.syncable)
        t.onSession(snap(pos = 0, at = 0))
        assertFalse(cur()!!.clock.syncable)
        t.onSession(snap(pos = 0, at = 1_500))
        assertTrue(cur()!!.clock.syncable)
    }

    // ---- what is music ------------------------------------------------------------------------------------------

    @Test fun adsPodcastsAndVideoAreNotMusic() {
        assertTrue(TrackKind.isMusic("com.spotify.music", "spotify:track:1", "Alpha", "Ann", "Album", 200_000))
        assertFalse(TrackKind.isMusic("com.spotify.music", "spotify:ad:1", "Alpha", "Ann", "Album", 200_000))
        assertFalse(TrackKind.isMusic("com.spotify.music", "spotify:episode:1", "Alpha", "Ann", "", 2_000_000))
        assertFalse(TrackKind.isMusic("com.spotify.music", null, "Advertisement", "Spotify", "", 30_000))
        assertFalse(TrackKind.isMusic("com.spotify.music", null, "Alpha", "", "Album", 200_000))
        assertFalse(TrackKind.isMusic("com.spotify.music", null, "Alpha", "Ann", "Album", 20_000))
        assertFalse(TrackKind.isMusic("com.google.android.youtube", null, "Alpha", "Ann", "", 200_000))
        assertFalse(TrackKind.isMusic("x.y", null, "Alpha", "Ann", "", 3_000_000))
        assertTrue(TrackKind.isMusic("x.y", null, "Alpha", "Ann", "", 0))
    }

    // ---- the hub's now_playing card ----------------------------------------------------------------------------

    private var pnow = 0L
    private fun card(title: String) = UiCard(type = "now_playing", title = title, subtitle = "Ann")

    @Test fun hubCardAloneExpiresAfterFiveMinutes() {
        val p = HubPlaceholder { pnow }
        p.onCard(card("Old song"), liveExists = false)
        assertEquals("Old song", p.visible(false)!!.title)
        assertEquals(HubPlaceholder.TTL_MS, p.deadline())
        pnow = HubPlaceholder.TTL_MS - 1; assertNotNull(p.visible(false))
        pnow = HubPlaceholder.TTL_MS; assertNull(p.visible(false)); assertNull(p.deadline())
    }

    @Test fun lateHubCardNeverOverwritesSessionData() {
        val p = HubPlaceholder { pnow }
        p.onCard(card("Late card"), liveExists = true)
        assertNull(p.visible(true))
        assertNull("and it does not come back when the session row goes away", p.visible(false))
    }

    @Test fun placeholderIsDroppedWhenSessionDataShowsUpAndNeverReturns() {
        val p = HubPlaceholder { pnow }
        p.onCard(card("Hub says"), liveExists = false)
        assertNotNull(p.visible(false))
        assertNull(p.visible(true))
        assertNull(p.visible(false))
        p.onCard(card("Newer"), liveExists = false)
        assertEquals("Newer", p.visible(false)!!.title)
    }
}

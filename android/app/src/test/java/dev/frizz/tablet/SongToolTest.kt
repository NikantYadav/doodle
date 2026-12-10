package dev.frizz.tablet

import dev.frizz.tablet.net.HubParsing
import dev.frizz.tablet.net.ToolResult
import dev.frizz.tablet.nowplaying.NowPlayingData
import dev.frizz.tablet.nowplaying.PositionClock
import dev.frizz.tablet.nowplaying.Status
import dev.frizz.tablet.nowplaying.Track
import dev.frizz.tablet.tools.SongTool
import dev.frizz.tablet.tools.ToolRouter
import dev.frizz.tablet.tools.ToolTarget
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SongToolTest {
    private val track = Track("k", "Song", "Artist", "Album", 200_000, null, "com.spotify.music", null)
    private fun playing(status: Status, t: Track = track) =
        NowPlayingData("s", t, status, PositionClock(0, 0, 1f, status == Status.PLAYING, t.durationMs, true, true), 1)

    private val noise = ByteArray(32_000) { 40 }
    private val reply = HubParsing.parseToolResult(
        """{"result":{"found":true,"title":"T","artist":"A"},"ui":{"type":"song","title":"T","subtitle":"A","image":"https://i/x.jpg"}}""",
    )
    private var recordedMs = 0
    private var asked = 0

    private fun tool(on: Boolean = true, secs: Int = 8, own: Track? = null, pcm: ByteArray? = noise, answer: ToolResult = reply) = SongTool(
        enabled = { on }, seconds = { secs }, ownSong = { own },
        record = { recordedMs = it; pcm }, lookUp = { asked++; answer },
    )

    private fun text(t: SongTool, key: String) = runBlocking { t.execute() }.response[key]?.jsonPrimitive?.content

    @Test fun namesWhatIsInTheRoom() = runBlocking {
        val out = tool().execute()
        assertEquals("T", out.response["title"]?.jsonPrimitive?.content)
        assertEquals("true", out.response["ok"]?.jsonPrimitive?.content)
        assertEquals("song", out.ui?.type)
        assertEquals("https://i/x.jpg", out.ui?.image)
        assertEquals(8_000, recordedMs)
    }

    @Test fun theTabletsOwnSongNeedsNoRecording() {
        assertEquals("Song", text(tool(own = track), "title"))
        assertEquals(0, recordedMs)
    }

    @Test fun offInSettingsMeansNoListening() {
        assertEquals("false", text(tool(on = false, own = track), "ok"))
        assertEquals(0, recordedMs)
    }

    @Test fun silenceIsNotSentAndErrorsComeThrough() {
        assertEquals("false", text(tool(pcm = ByteArray(32_000)), "ok"))
        assertEquals("false", text(tool(pcm = null), "ok"))
        assertEquals(0, asked)
        assertEquals("busy", text(tool(answer = ToolResult(error = "busy")), "error"))
    }

    @Test fun listeningTimeStaysWithinWhatShazamTakes() {
        text(tool(secs = 60), "ok")
        assertEquals(12_000, recordedMs)
        assertEquals(5, SongTool.clampSeconds(1))
    }

    @Test fun onlyAudibleMusicCountsAsTheTabletsOwn() {
        assertEquals(track, SongTool.ownSong(playing(Status.PLAYING), null))
        assertEquals(track, SongTool.ownSong(playing(Status.PAUSED), "k"))     // paused by Frizz itself
        assertNull(SongTool.ownSong(playing(Status.PAUSED), null))
        assertNull(SongTool.ownSong(playing(Status.PLAYING, track.copy(pkg = "com.google.android.youtube")), null))
        assertNull(SongTool.ownSong(null, null))
    }

    @Test fun runsOnTheTablet() = assertEquals(ToolTarget.DEVICE, ToolRouter.targetFor(SongTool.NAME, emptyMap()))
}

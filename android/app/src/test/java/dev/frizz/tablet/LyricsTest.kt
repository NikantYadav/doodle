package dev.frizz.tablet

import dev.frizz.tablet.lyrics.ApiResult
import dev.frizz.tablet.lyrics.CacheKind
import dev.frizz.tablet.lyrics.LookupResult
import dev.frizz.tablet.lyrics.LrcApi
import dev.frizz.tablet.lyrics.LrcLibJson
import dev.frizz.tablet.lyrics.LrcParser
import dev.frizz.tablet.lyrics.LrcRecord
import dev.frizz.tablet.lyrics.LyricsEngine
import dev.frizz.tablet.lyrics.LyricsHost
import dev.frizz.tablet.lyrics.LyricsMatcher
import dev.frizz.tablet.lyrics.LyricsQuery
import dev.frizz.tablet.lyrics.LyricsRepository
import dev.frizz.tablet.lyrics.LyricsState
import dev.frizz.tablet.lyrics.LyricsTool
import dev.frizz.tablet.lyrics.LyricsToolResult
import dev.frizz.tablet.lyrics.LyricsTrack
import dev.frizz.tablet.lyrics.LyricsVisibility
import dev.frizz.tablet.lyrics.MemoryLyricsStore
import dev.frizz.tablet.lyrics.TitleCleaner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// All lyric text below is invented.
private const val LRC_SAMPLE = "[00:01.00]alpha beta\n[00:05.50]gamma delta\n[00:09.000]epsilon"

private fun rec(
    name: String = "Alpha", artist: String = "Ann", album: String = "Album One", dur: Double? = 200.0,
    synced: String? = null, plain: String? = null, instrumental: Boolean = false,
) = LrcRecord(name, artist, album, dur, instrumental, plain, synced)

class LrcParserTest {
    @Test fun parsesBasicLines() {
        val l = LrcParser.parse(LRC_SAMPLE)
        assertEquals(listOf(1000L, 5500L, 9000L), l.map { it.timeMs })
        assertEquals(listOf("alpha beta", "gamma delta", "epsilon"), l.map { it.text })
    }

    @Test fun severalTimestampsOnOneLineAreExpandedAndSorted() {
        val l = LrcParser.parse("[00:30.00][01:10.50]chorus line\n[00:10.00]verse line")
        assertEquals(listOf(10_000L, 30_000L, 70_500L), l.map { it.timeMs })
        assertEquals(listOf("verse line", "chorus line", "chorus line"), l.map { it.text })
    }

    @Test fun acceptsAllTimestampForms() {
        val l = LrcParser.parse("[1:02]a\n[01:02.5]b\n[01:02.50]c\n[01:02.500]d\n[01:02:25]e")
        assertEquals(listOf(62_000L, 62_250L, 62_500L, 62_500L, 62_500L), l.map { it.timeMs })
    }

    @Test fun offsetTagShiftsTimesAndPositiveMeansEarlier() {
        val l = LrcParser.parse("[offset:+500]\n[00:10.00]a\n[00:20.00]b")
        assertEquals(listOf(9_500L, 19_500L), l.map { it.timeMs })
        val n = LrcParser.parse("[offset:-250]\n[00:10.00]a")
        assertEquals(10_250L, n[0].timeMs)
    }

    @Test fun skipsMetadataGarbageAndBlankLines() {
        val l = LrcParser.parse("[ar:Someone]\n[ti:Something]\n\n  \nnot a lyric line\n[00:02.00]one\n[00:03.00]\n[00:04.00]\n[00:05.00]two\r\n")
        assertEquals(listOf("one", "", "two"), l.map { it.text })       // gaps collapse into one pause marker
    }

    @Test fun stripsWordLevelTagsAndHandlesCrLfAndBom() {
        val l = LrcParser.parse("\uFEFF[00:01.00]<00:01.00>al<00:01.40>pha\r\n[00:02.00]b\r\n")
        assertEquals(listOf("alpha", "b"), l.map { it.text })
    }

    @Test fun noTimestampsMeansNotSynced() {
        assertTrue(LrcParser.parse("just text\nmore text").isEmpty())
        assertTrue(LrcParser.parse(null).isEmpty())
        assertTrue(LrcParser.parse("").isEmpty())
        assertTrue(LrcParser.parse("[00:99.00]bad seconds").isEmpty())
    }

    @Test fun indexAtFindsTheCurrentLine() {
        val l = LrcParser.parse(LRC_SAMPLE)
        assertEquals(-1, LrcParser.indexAt(l, 0))
        assertEquals(-1, LrcParser.indexAt(l, 999))
        assertEquals(0, LrcParser.indexAt(l, 1000))
        assertEquals(0, LrcParser.indexAt(l, 5499))
        assertEquals(1, LrcParser.indexAt(l, 5500))
        assertEquals(2, LrcParser.indexAt(l, 99_000))
        assertEquals(-1, LrcParser.indexAt(emptyList(), 5))
    }

    @Test fun syncOffsetSettingMovesTheHighlightTheRightWay() {
        val l = LrcParser.parse(LRC_SAMPLE)
        val pos = 5_600L
        // offset +1000 ("lyrics later"): at the same playback position an EARLIER line is highlighted
        assertEquals(1, LrcParser.indexAt(l, pos - 0))
        assertEquals(0, LrcParser.indexAt(l, pos - 1000))
        // offset -1000 ("lyrics earlier"): the next line comes sooner
        assertEquals(2, LrcParser.indexAt(l, 8_100 + 1000))
        assertEquals(1, LrcParser.indexAt(l, 8_100))
    }

    @Test fun lyricsToStringNeverPrintsText() {
        val ly = dev.frizz.tablet.lyrics.Lyrics(LrcParser.parse(LRC_SAMPLE), "secret words here")
        assertFalse(ly.toString().contains("alpha")); assertFalse(ly.toString().contains("secret"))
        assertFalse(rec(synced = LRC_SAMPLE).toString().contains("alpha"))
    }
}

class TitleCleanerTest {
    @Test fun stripsDecorations() {
        assertEquals("Alpha", TitleCleaner.clean("Alpha (feat. Bob)"))
        assertEquals("Alpha", TitleCleaner.clean("Alpha (ft. Bob & Cy)"))
        assertEquals("Alpha", TitleCleaner.clean("Alpha - Remastered 2011"))
        assertEquals("Alpha", TitleCleaner.clean("Alpha - 2011 Remaster"))
        assertEquals("Alpha", TitleCleaner.clean("Alpha (Remastered)"))
        assertEquals("Alpha", TitleCleaner.clean("Alpha - Radio Edit"))
        assertEquals("Alpha", TitleCleaner.clean("Alpha (From \"Some Movie\")"))
        assertEquals("Alpha", TitleCleaner.clean("Alpha - From \"Some Movie\""))
        assertEquals("Alpha", TitleCleaner.clean("Alpha feat. Bob"))
        assertEquals("Alpha", TitleCleaner.clean("Alpha (Live) [Deluxe Edition]"))
        assertEquals("Alpha - Beta", TitleCleaner.clean("Alpha - Beta - Remastered 2011"))
    }

    @Test fun keepsRealTitlePartsAndNeverReturnsEmpty() {
        assertEquals("Alpha (Part Two)", TitleCleaner.clean("Alpha (Part Two)"))
        assertEquals("(Remastered)", TitleCleaner.clean("(Remastered)"))
        assertEquals("", TitleCleaner.clean("  "))
    }

    @Test fun normalizeDropsLatinAccentsAndPunctuation() {
        assertEquals("beyonce halo", TitleCleaner.normalize("Beyoncé – Halo!"))
        assertEquals("rock and roll", TitleCleaner.normalize("Rock & Roll"))
        assertEquals("", TitleCleaner.normalize("  ...  "))
    }

    @Test fun normalizeKeepsDevanagariAndGurmukhiIntact() {
        val hi = TitleCleaner.normalize("नमस्ते दुनिया")
        assertEquals("नमस्ते दुनिया", hi)
        assertNotEquals(TitleCleaner.normalize("अलविदा दुनिया"), hi)
        assertEquals("ਸਤ ਸ੍ਰੀ ਅਕਾਲ", TitleCleaner.normalize("ਸਤ ਸ੍ਰੀ ਅਕਾਲ!"))
        assertTrue(TitleCleaner.normalize("नमस्ते दुनिया (Remastered 2011)").isNotEmpty())
        assertEquals("नमस्ते दुनिया", TitleCleaner.normalize(TitleCleaner.clean("नमस्ते दुनिया (Remastered 2011)")))
    }

    @Test fun firstArtistAlone() {
        assertEquals("Ann", TitleCleaner.firstArtist("Ann, Bob"))
        assertEquals("Ann", TitleCleaner.firstArtist("Ann & Bob"))
        assertEquals("Ann", TitleCleaner.firstArtist("Ann feat. Bob"))
        assertEquals("Ann", TitleCleaner.firstArtist("Ann; Bob; Cy"))
        assertEquals("Ann Lee", TitleCleaner.firstArtist("Ann Lee"))
        assertEquals(listOf("Ann", "Bob", "Cy"), TitleCleaner.artistParts("Ann, Bob / Cy"))
    }
}

class LyricsMatcherTest {
    private val q = LyricsQuery("Alpha (feat. Bob)", "Ann, Bob", "Album One", 200_000)

    @Test fun picksTitleArtistAndDuration() {
        val ok = rec(name = "Alpha", artist = "Ann", dur = 201.0, plain = "x")
        assertTrue(LyricsMatcher.acceptable(q, ok))
        assertFalse("duration off by more than 3 s", LyricsMatcher.acceptable(q, rec(dur = 204.5, plain = "x")))
        assertTrue(LyricsMatcher.acceptable(q, rec(dur = 202.9, plain = "x")))
        assertFalse(LyricsMatcher.acceptable(q, rec(name = "Alphabet", plain = "x")))
        assertFalse(LyricsMatcher.acceptable(q, rec(artist = "Somebody Else", album = "Other", plain = "x")))
    }

    @Test fun prefersSyncedThenCloserDuration() {
        val plain = rec(dur = 200.0, plain = "p")
        val synced = rec(dur = 202.0, synced = LRC_SAMPLE, plain = "p")
        assertEquals(synced, LyricsMatcher.choose(q, listOf(plain, synced)))
        val a = rec(dur = 202.5, synced = LRC_SAMPLE); val b = rec(dur = 200.5, synced = LRC_SAMPLE)
        assertEquals(b, LyricsMatcher.choose(q, listOf(a, b)))
    }

    @Test fun firstArtistAloneMatchesAndDifferentCreditsNeedSameAlbum() {
        val film = LyricsQuery("Alpha - From \"Some Movie\"", "Ann, Bob, Cy", "Some Movie", 240_000)
        assertTrue(LyricsMatcher.acceptable(film, rec(name = "Alpha", artist = "Ann", album = "Whatever", dur = 241.0, plain = "x")))
        // credited to the composer elsewhere: only the same album + tight duration is trusted
        assertTrue(LyricsMatcher.acceptable(film, rec(name = "Alpha", artist = "Composer", album = "Some Movie", dur = 240.5, plain = "x")))
        assertFalse(LyricsMatcher.acceptable(film, rec(name = "Alpha", artist = "Composer", album = "Elsewhere", dur = 240.5, plain = "x")))
    }

    @Test fun emptyNormalisedTitleNeverMatches() {
        val weird = LyricsQuery("...", "Ann", "", 200_000)
        assertFalse(LyricsMatcher.acceptable(weird, rec(name = "!!!", plain = "x")))
        assertFalse(LyricsMatcher.acceptable(weird, rec(name = "Alpha", plain = "x")))
    }

    @Test fun devanagariTitlesMatchOnlyThemselves() {
        val hi = LyricsQuery("नमस्ते दुनिया", "Ann", "", 180_000)
        assertTrue(LyricsMatcher.acceptable(hi, rec(name = "नमस्ते दुनिया", dur = 180.0, plain = "x")))
        assertFalse(LyricsMatcher.acceptable(hi, rec(name = "अलविदा दुनिया", dur = 180.0, plain = "x")))
        assertFalse(LyricsMatcher.acceptable(hi, rec(name = "Alpha", dur = 180.0, plain = "x")))
    }

    @Test fun parsesRecordsAndIgnoresTheHugeLyricsfileField() {
        val body = """[{"id":1,"trackName":"Alpha","artistName":"Ann","albumName":"A","duration":200.4,"instrumental":false,
            "plainLyrics":"x y","syncedLyrics":"[00:01.00]x","lyricsfile":"${"z".repeat(5000)}"},{"trackName":"B","instrumental":true}]"""
        val l = LrcLibJson.parseList(body)
        assertEquals(2, l.size)
        assertEquals("Alpha", l[0].trackName); assertEquals(200.4, l[0].durationSec!!, 0.001)
        assertTrue(l[1].instrumental)
        assertTrue(LrcLibJson.parseList("not json").isEmpty())
        assertNull(LrcLibJson.parseRecord("[1]"))
    }
}

class FakeApi : LrcApi {
    val calls = ArrayList<String>()
    var getFn: suspend (String, String, String?, Int?) -> ApiResult<LrcRecord> = { _, _, _, _ -> ApiResult.NotFound }
    var searchFn: suspend (String?, String?, String?) -> ApiResult<List<LrcRecord>> = { _, _, _ -> ApiResult.NotFound }
    override suspend fun get(track: String, artist: String, album: String?, durationSec: Int?): ApiResult<LrcRecord> {
        calls += "get:$track|$artist|${album.orEmpty()}|${durationSec ?: ""}"; return getFn(track, artist, album, durationSec)
    }
    override suspend fun search(track: String?, artist: String?, q: String?): ApiResult<List<LrcRecord>> {
        calls += "search:${track.orEmpty()}|${artist.orEmpty()}|${q.orEmpty()}"; return searchFn(track, artist, q)
    }
}

class LyricsRepositoryTest {
    private var clock = 10_000L
    private val api = FakeApi()
    private val store = MemoryLyricsStore()
    private val repo = LyricsRepository(api, store) { clock }
    private val q = LyricsQuery("Alpha", "Ann", "Album One", 200_000)

    @Test fun getFirstAndCachesTheHit() = runTest {
        api.getFn = { _, _, _, _ -> ApiResult.Ok(rec(synced = LRC_SAMPLE, plain = "p")) }
        val r = repo.lookup(q) as LookupResult.Found
        assertTrue(r.lyrics.hasSynced)
        assertEquals(listOf("get:Alpha|Ann|Album One|200"), api.calls)           // duration in SECONDS
        api.calls.clear()
        val again = repo.lookup(q) as LookupResult.Found
        assertEquals(3, again.lyrics.synced!!.size)
        assertTrue("second lookup is served from the cache", api.calls.isEmpty())
        assertEquals(CacheKind.SYNCED, store.map.values.single().kind)
    }

    @Test fun missesAreRememberedForADay() = runTest {
        assertEquals(LookupResult.NotFound, repo.lookup(q))
        val n = api.calls.size
        assertTrue(n in 1..LyricsRepository.MAX_REQUESTS)
        assertEquals(LookupResult.NotFound, repo.lookup(q)); assertEquals(n, api.calls.size)
        clock += LyricsRepository.MISS_TTL_MS - 1
        assertEquals(LookupResult.NotFound, repo.lookup(q)); assertEquals(n, api.calls.size)
        clock += 2
        repo.lookup(q); assertEquals(n * 2, api.calls.size)
    }

    @Test fun fallsBackToCleanTitleAndFirstArtistThenSearch() = runTest {
        val film = LyricsQuery("Alpha - From \"Some Movie\"", "Ann, Bob", "Some Movie", 240_000)
        api.getFn = { t, a, _, _ -> if (t == "Alpha" && a == "Ann") ApiResult.Ok(rec(album = "Some Movie", dur = 240.0, synced = LRC_SAMPLE)) else ApiResult.NotFound }
        assertTrue(repo.lookup(film) is LookupResult.Found)
        assertEquals(2, api.calls.size)
        assertTrue(api.calls[1].startsWith("get:Alpha|Ann|"))
    }

    @Test fun plainFromGetThenSearchFindsSynced() = runTest {
        api.getFn = { _, _, _, _ -> ApiResult.Ok(rec(plain = "p q r")) }
        api.searchFn = { _, _, _ -> ApiResult.Ok(listOf(rec(dur = 201.0, synced = LRC_SAMPLE, plain = "p q r"), rec(name = "Other", synced = LRC_SAMPLE))) }
        val r = repo.lookup(q) as LookupResult.Found
        assertTrue(r.lyrics.hasSynced)
    }

    @Test fun keepsPlainWhenNoSyncedExists() = runTest {
        api.getFn = { _, _, _, _ -> ApiResult.Ok(rec(plain = "p q r")) }
        val r = repo.lookup(q) as LookupResult.Found
        assertFalse(r.lyrics.hasSynced); assertEquals(listOf("p q r"), r.lyrics.plainLines())
    }

    @Test fun searchRejectsWrongDurationAndNeverTakesMoreThanFourRequests() = runTest {
        api.searchFn = { _, _, _ -> ApiResult.Ok(listOf(rec(dur = 215.0, synced = LRC_SAMPLE))) }
        assertEquals(LookupResult.NotFound, repo.lookup(LyricsQuery("Alpha", "Ann, Bob", "Album One", 200_000)))
        assertTrue(api.calls.size <= LyricsRepository.MAX_REQUESTS)
    }

    @Test fun unknownDurationSkipsGetAndSearchesOnly() = runTest {
        api.searchFn = { _, _, _ -> ApiResult.Ok(listOf(rec(dur = 215.0, plain = "p"))) }
        val r = repo.lookup(LyricsQuery("Alpha", "Ann", "Album One", 0))
        assertTrue(r is LookupResult.Found)
        assertTrue(api.calls.none { it.startsWith("get:") })
    }

    @Test fun instrumentalIsRemembered() = runTest {
        api.getFn = { _, _, _, _ -> ApiResult.Ok(rec(instrumental = true)) }
        assertEquals(LookupResult.Instrumental, repo.lookup(q))
        api.calls.clear()
        assertEquals(LookupResult.Instrumental, repo.lookup(q)); assertTrue(api.calls.isEmpty())
    }

    @Test fun errorsBackOffAndAreNotCached() = runTest {
        api.getFn = { _, _, _, _ -> ApiResult.Failure("HTTP 503") }
        assertEquals(LookupResult.Failed(30_000), repo.lookup(q))
        assertEquals(1, api.calls.size)
        clock += 10_000
        assertEquals(LookupResult.Failed(20_000), repo.lookup(q)); assertEquals("blocked: no request", 1, api.calls.size)
        clock += 20_000
        assertEquals(LookupResult.Failed(60_000), repo.lookup(q)); assertEquals(2, api.calls.size)
        assertTrue("an error is never cached", store.map.isEmpty())
        clock += 60_000
        api.getFn = { _, _, _, _ -> ApiResult.Ok(rec(plain = "ok text")) }
        assertTrue(repo.lookup(q) is LookupResult.Found)
        // success resets the back-off
        api.getFn = { _, _, _, _ -> ApiResult.Failure("x") }
        assertEquals(LookupResult.Failed(30_000), repo.lookup(LyricsQuery("Other Song", "Zed", "", 100_000)))
    }

    @Test fun cacheKeyIsTheSameForDecoratedTitlesAndOtherCredits() {
        assertEquals(
            LyricsRepository.cacheKey(LyricsQuery("Alpha (Remastered 2011)", "Ann, Bob", "A", 200_400)),
            LyricsRepository.cacheKey(LyricsQuery("Alpha", "Ann", "B", 200_000)),
        )
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class LyricsEngineTest {
    private fun track(key: String, name: String = "Alpha", music: Boolean = true) = LyricsTrack(key, LyricsQuery(name, "Ann", "Album One", 200_000), music)

    private fun TestCtx.engine() = LyricsEngine(scope, repo, settleMs = 1000)
    private class TestCtx(val scope: kotlinx.coroutines.CoroutineScope, val api: FakeApi, val repo: LyricsRepository)

    private fun kotlinx.coroutines.test.TestScope.ctx(): TestCtx {
        val api = FakeApi()
        return TestCtx(backgroundScope, api, LyricsRepository(api, MemoryLyricsStore()) { testScheduler.currentTime })
    }

    @Test fun oneLookupPerTrackAfterTheSettleDelay() = runTest {
        val c = ctx(); val e = c.engine()
        c.api.getFn = { _, _, _, _ -> ApiResult.Ok(rec(synced = LRC_SAMPLE)) }
        e.setWanted(true); e.setTrack(track("k1"))
        assertTrue(e.state.value is LyricsState.Loading)
        advanceTimeBy(999); runCurrent(); assertEquals(0, c.api.calls.size)
        advanceTimeBy(2); runCurrent()
        assertTrue(e.state.value is LyricsState.Ready)
        val n = c.api.calls.size
        e.setTrack(track("k1")); e.setWanted(true); advanceUntilIdle()
        assertEquals("the same track is never looked up twice", n, c.api.calls.size)
    }

    @Test fun skippingThroughSongsCostsNothing() = runTest {
        val c = ctx(); val e = c.engine()
        e.setWanted(true)
        e.setTrack(track("k1")); advanceTimeBy(500); runCurrent()
        e.setTrack(track("k2", "Beta")); advanceTimeBy(500); runCurrent()
        e.setTrack(track("k3", "Gamma")); advanceTimeBy(500); runCurrent()
        assertEquals(0, c.api.calls.size)
    }

    @Test fun staleResponseAfterASkipIsIgnored() = runTest {
        val c = ctx(); val e = c.engine()
        val slow = CompletableDeferred<ApiResult<LrcRecord>>()
        c.api.getFn = { t, _, _, _ -> if (t == "Alpha") slow.await() else ApiResult.Ok(rec(name = t, synced = LRC_SAMPLE)) }
        e.setWanted(true)
        e.setTrack(track("k1")); advanceTimeBy(1_100); runCurrent()          // request for k1 is in flight
        e.setTrack(track("k2", "Beta"))
        slow.complete(ApiResult.Ok(rec(synced = LRC_SAMPLE)))                  // the old answer arrives late
        runCurrent()
        assertFalse("must not show the old song's lyrics", e.state.value is LyricsState.Ready && (e.state.value as LyricsState.Ready).key == "k1")
        advanceTimeBy(1_100); runCurrent()
        assertEquals("k2", (e.state.value as LyricsState.Ready).key)
    }

    @Test fun nothingIsLookedUpUnlessWantedOrForNonMusic() = runTest {
        val c = ctx(); val e = c.engine()
        e.setTrack(track("k1")); advanceTimeBy(5_000); runCurrent()
        assertEquals(0, c.api.calls.size); assertEquals(LyricsState.None, e.state.value)
        e.setTrack(track("ad", "Advertisement", music = false)); e.setWanted(true); advanceTimeBy(5_000); runCurrent()
        assertEquals(0, c.api.calls.size); assertEquals(LyricsState.None, e.state.value)
        e.setTrack(track("k2", "Beta")); advanceTimeBy(1_100); runCurrent()
        assertEquals(1, c.api.calls.count { it.startsWith("get:") })
    }

    @Test fun askingExplicitlySkipsTheSettleDelay() = runTest {
        val c = ctx(); val e = c.engine()
        c.api.getFn = { _, _, _, _ -> ApiResult.Ok(rec(plain = "x y")) }
        e.setTrack(track("k1"))
        e.setWanted(true, immediate = true); runCurrent()
        assertTrue(e.state.value is LyricsState.Ready)
    }

    @Test fun failuresRetryWithBackoffThenGiveUp() = runTest {
        val c = ctx(); val e = LyricsEngine(c.scope, c.repo, settleMs = 1000, maxRetries = 1)
        c.api.getFn = { _, _, _, _ -> ApiResult.Failure("503") }
        e.setWanted(true); e.setTrack(track("k1"))
        advanceTimeBy(1_100); runCurrent()
        assertTrue(e.state.value is LyricsState.Loading)
        advanceTimeBy(31_000); runCurrent()
        assertTrue(e.state.value is LyricsState.Failed)
        assertEquals("one request, then the retry after the back-off", 2, c.api.calls.size)
    }

    @Test fun notFoundAndInstrumentalAreStates() = runTest {
        val c = ctx(); val e = c.engine()
        e.setWanted(true); e.setTrack(track("k1")); advanceTimeBy(1_100); runCurrent()
        assertEquals(LyricsState.NotFound("k1"), e.state.value)
        c.api.getFn = { _, _, _, _ -> ApiResult.Ok(rec(name = "Beta", instrumental = true)) }
        e.setTrack(track("k2", "Beta")); advanceTimeBy(1_100); runCurrent()
        assertEquals(LyricsState.Instrumental("k2"), e.state.value)
    }
}

class LyricsVisibilityTest {
    private var auto = true
    private val v = LyricsVisibility { auto }

    @Test fun opensOnceWhenLyricsAreFoundWhileMusicPlays() {
        v.onEpoch(1)
        assertFalse(v.evaluateAuto(playing = true, lyricsReady = false, key = "a", contextFree = true))
        assertFalse(v.evaluateAuto(playing = false, lyricsReady = true, key = "a", contextFree = true))
        assertTrue(v.evaluateAuto(playing = true, lyricsReady = true, key = "a", contextFree = true))
        assertTrue(v.visible.value)
        assertFalse(v.evaluateAuto(playing = true, lyricsReady = true, key = "a", contextFree = true))
    }

    @Test fun userCloseKeepsItClosedForTheRestOfTheListeningSession() {
        v.onEpoch(1)
        v.evaluateAuto(true, true, "a", true); v.close()
        assertFalse(v.visible.value)
        assertFalse("next song, same listening session", v.evaluateAuto(true, true, "b", true))
        v.onEpoch(1)      // a pause for a conversation and resume is not a new session
        assertFalse(v.evaluateAuto(true, true, "b", true))
        v.onEpoch(null)   // row expired / music ended
        v.onEpoch(2)      // music started again
        assertTrue(v.evaluateAuto(true, true, "c", true))
    }

    @Test fun askingAgainReopens() {
        v.onEpoch(1); v.evaluateAuto(true, true, "a", true); v.close()
        v.open(); assertTrue(v.visible.value)
        v.close(); assertFalse(v.evaluateAuto(true, true, "z", true))
    }

    @Test fun settingOffAndBusyScreensPreventAutoOpen() {
        v.onEpoch(1)
        auto = false
        assertFalse(v.evaluateAuto(true, true, "a", true))
        auto = true
        assertFalse("a video, panel or alert is on screen", v.evaluateAuto(true, true, "a", false))
        assertTrue("and once it is free again", v.evaluateAuto(true, true, "a", true))
    }

    @Test fun closesWhenTheSongRowGoes() {
        v.onEpoch(1); v.open()
        v.onEpoch(null)
        assertFalse(v.visible.value)
    }
}

class LyricsToolTest {
    private fun run(r: LyricsToolResult) = kotlinx.coroutines.runBlocking {
        LyricsTool(object : LyricsHost { override suspend fun showLyrics(on: Boolean) = r }).execute(kotlinx.serialization.json.JsonObject(emptyMap()))
    }.response

    @Test fun resultsFollowTheContractAndCarryNoLyricText() {
        val ok = run(LyricsToolResult.Shown(true))
        assertEquals("true", ok["ok"]!!.jsonPrimitive.content); assertEquals("true", ok["synced"]!!.jsonPrimitive.content)
        assertEquals(setOf("ok", "synced"), ok.keys)
        val plain = run(LyricsToolResult.Shown(false)); assertEquals("false", plain["synced"]!!.jsonPrimitive.content)
        val none = run(LyricsToolResult.NoLyrics)
        assertEquals("false", none["ok"]!!.jsonPrimitive.content)
        assertEquals("No lyrics found for this song", none["error"]!!.jsonPrimitive.content)
        assertEquals(setOf("ok", "synced"), run(LyricsToolResult.Hidden).keys)
        assertNotNull(run(LyricsToolResult.NothingPlaying)["error"]); assertNotNull(run(LyricsToolResult.NoAccess)["error"])
    }

    @Test fun isARoutedDeviceTool() {
        assertTrue("show_lyrics" in dev.frizz.tablet.tools.ToolRouter.KNOWN_DEVICE_TOOLS)
        assertEquals(dev.frizz.tablet.tools.ToolTarget.DEVICE, dev.frizz.tablet.tools.ToolRouter.targetFor("show_lyrics", emptyMap()))
    }
}

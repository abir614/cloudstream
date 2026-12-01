package com.lagradost.cloudstream3.domain

import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.domain.engine.NsfwFilterEngine
import com.lagradost.cloudstream3.domain.engine.NsfwFilterLevel
import com.lagradost.cloudstream3.domain.engine.OnDeviceNsfwClassifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NsfwFilterEngineTest {

    @Suppress("DEPRECATION_ERROR")
    @Test
    fun `test filterSearchResults removes adult items when disabled`() {
        val mixedResults: List<SearchResponse> = listOf(
            AnimeSearchResponse("Attack on Titan", "https://anime.tv/aot", "AnimeProvider", TvType.Anime),
            MovieSearchResponse("Inception", "https://movies.tv/inception", "MovieProvider", TvType.Movie),
            MovieSearchResponse("Adult JAV Vol 1", "https://stream.tv/jav-1", "JavProvider", TvType.NSFW),
            AnimeSearchResponse("Spy x Family", "https://anime.tv/spy-family", "AnimeProvider", TvType.Anime)
        )

        val filtered = NsfwFilterEngine.filterSearchResults(mixedResults, isNsfwEnabled = false)
        assertEquals(3, filtered.size)
        assertEquals("Attack on Titan", filtered[0].name)
        assertEquals("Inception", filtered[1].name)
        assertEquals("Spy x Family", filtered[2].name)

        // When user explicitly enables NSFW, all items should be retained
        val allAllowed = NsfwFilterEngine.filterSearchResults(mixedResults, isNsfwEnabled = true)
        assertEquals(4, allAllowed.size)
    }

    @Suppress("DEPRECATION_ERROR")
    @Test
    fun `test filterHomePageList eliminates adult rows and sanitizes mixed rows`() {
        // Adult-only row
        val adultRow = HomePageList(
            name = "Adult Trending",
            list = listOf(
                MovieSearchResponse("Adult 1", "https://stream.tv/a1", "JavProvider", TvType.NSFW),
                MovieSearchResponse("Adult 2", "https://stream.tv/a2", "JavProvider", TvType.NSFW)
            )
        )
        assertNull(NsfwFilterEngine.filterHomePageList(adultRow, isNsfwEnabled = false))
        assertNotNull(NsfwFilterEngine.filterHomePageList(adultRow, isNsfwEnabled = true))

        // Mixed row
        val mixedRow = HomePageList(
            name = "Popular Anime",
            list = listOf(
                AnimeSearchResponse("Attack on Titan", "https://anime.tv/aot", "AnimeProvider", TvType.Anime),
                MovieSearchResponse("Adult JAV Vol 1", "https://stream.tv/jav-1", "JavProvider", TvType.NSFW),
                AnimeSearchResponse("Hunter x Hunter (2011)", "https://anime.tv/hxh", "AnimeProvider", TvType.Anime)
            )
        )

        val filteredMixed = NsfwFilterEngine.filterHomePageList(mixedRow, isNsfwEnabled = false)
        assertNotNull(filteredMixed)
        assertEquals(2, filteredMixed!!.list.size)
        assertEquals("Attack on Titan", filteredMixed.list[0].name)
        assertEquals("Hunter x Hunter (2011)", filteredMixed.list[1].name)
    }

    @Suppress("DEPRECATION_ERROR")
    @Test
    fun `test filterSearchResults catches ecchi and adult titles on mainstream providers`() {
        val results: List<SearchResponse> = listOf(
            AnimeSearchResponse("High School DxD", "https://anime.tv/hsdxd", "AnimePahe", TvType.Anime),
            AnimeSearchResponse("Demon Slayer", "https://anime.tv/ds", "AnimePahe", TvType.Anime),
            MovieSearchResponse("Yosuga no Sora OVA", "https://anime.tv/yns", "AnimePahe", TvType.Anime),
            AnimeSearchResponse("Frieren: Beyond Journey's End", "https://anime.tv/frieren", "AnimePahe", TvType.Anime)
        )

        val filtered = NsfwFilterEngine.filterSearchResults(results, isNsfwEnabled = false)
        assertEquals(2, filtered.size)
        assertEquals("Demon Slayer", filtered[0].name)
        assertEquals("Frieren: Beyond Journey's End", filtered[1].name)
    }

    @Suppress("DEPRECATION_ERROR")
    @Test
    fun `test filterHomePageList eliminates row with adult or ecchi category name`() {
        val ecchiRow = HomePageList(
            name = "Top Ecchi Anime",
            list = listOf(
                AnimeSearchResponse("Show 1", "https://anime.tv/s1", "AnimePahe", TvType.Anime),
                AnimeSearchResponse("Show 2", "https://anime.tv/s2", "AnimePahe", TvType.Anime)
            )
        )
        assertNull(NsfwFilterEngine.filterHomePageList(ecchiRow, isNsfwEnabled = false))
        assertNotNull(NsfwFilterEngine.filterHomePageList(ecchiRow, isNsfwEnabled = true))
    }

    @Suppress("DEPRECATION_ERROR")
    @Test
    fun `test sensitivity levels distinguish hardcore vs ecchi vs extreme`() {
        val hardcoreItem = MovieSearchResponse("Explicit Adult Video", "https://site.to/xxx", "PornProvider", TvType.Movie)
        assertTrue(NsfwFilterEngine.isNsfw(hardcoreItem, NsfwFilterLevel.LOW))
        assertTrue(NsfwFilterEngine.isNsfw(hardcoreItem, NsfwFilterLevel.MODERATE))
        assertTrue(NsfwFilterEngine.isNsfw(hardcoreItem, NsfwFilterLevel.EXTREME))

        // Ecchi is allowed on LOW, strictly filtered in MODERATE and EXTREME
        val suggestiveItem = AnimeSearchResponse("High School DxD", "https://site.to/dxd", "AnimeProvider", TvType.Anime)
        assertFalse(NsfwFilterEngine.isNsfw(suggestiveItem, NsfwFilterLevel.LOW))
        assertTrue(NsfwFilterEngine.isNsfw(suggestiveItem, NsfwFilterLevel.MODERATE))
        assertTrue(NsfwFilterEngine.isNsfw(suggestiveItem, NsfwFilterLevel.EXTREME))

        // Summer / beach / swimsuit is allowed on LOW and MODERATE, and strictly filtered in EXTREME
        val beachItem = AnimeSearchResponse("Beach Swimsuit Episode", "https://site.to/swim", "AnimeProvider", TvType.Anime, posterUrl = "https://cdn.net/swim.jpg")
        assertFalse(NsfwFilterEngine.isNsfw(beachItem, NsfwFilterLevel.LOW))
        assertFalse(NsfwFilterEngine.isNsfw(beachItem, NsfwFilterLevel.MODERATE))
        assertTrue(NsfwFilterEngine.isNsfw(beachItem, NsfwFilterLevel.EXTREME))

        // Empty poster items must be strictly filtered out in Extreme filter
        val emptyPosterItem = MovieSearchResponse("Show Without Poster", "https://site.to/noposter", "Provider", TvType.Movie, posterUrl = null)
        assertFalse(NsfwFilterEngine.isNsfw(emptyPosterItem, NsfwFilterLevel.MODERATE))
        assertTrue(NsfwFilterEngine.isNsfw(emptyPosterItem, NsfwFilterLevel.EXTREME))

        val nonHttpPosterItem = MovieSearchResponse("Show With Bad Poster", "https://site.to/badposter", "Provider", TvType.Movie, posterUrl = "file:///local/bad.png")
        assertFalse(NsfwFilterEngine.isNsfw(nonHttpPosterItem, NsfwFilterLevel.MODERATE))
        assertTrue(NsfwFilterEngine.isNsfw(nonHttpPosterItem, NsfwFilterLevel.EXTREME))

        val borderlineItem = AnimeSearchResponse("Ordinary Show Special", "https://site.to/s1", "AnimeProvider", TvType.Anime, posterUrl = "https://cdn.net/harem_bath.jpg")
        assertFalse(NsfwFilterEngine.isNsfw(borderlineItem, NsfwFilterLevel.MODERATE))
        assertTrue(NsfwFilterEngine.isNsfw(borderlineItem, NsfwFilterLevel.EXTREME))

        // Super Extreme romance/ecchi tropes caught in EXTREME
        val superExtremeItem = AnimeSearchResponse("Domestic Girlfriend Special", "https://site.to/dg", "AnimeProvider", TvType.Anime, posterUrl = "https://cdn.net/p.jpg")
        assertFalse(NsfwFilterEngine.isNsfw(superExtremeItem, NsfwFilterLevel.LOW))
        assertFalse(NsfwFilterEngine.isNsfw(superExtremeItem, NsfwFilterLevel.MODERATE))
        assertTrue(NsfwFilterEngine.isNsfw(superExtremeItem, NsfwFilterLevel.EXTREME))

        // Compound word detection
        val compoundHentai = AnimeSearchResponse("HentaiVideoSpecial", "https://site.to/v1", "Provider", TvType.Anime, posterUrl = "https://cdn.net/p1.jpg")
        assertTrue(NsfwFilterEngine.isNsfw(compoundHentai, NsfwFilterLevel.LOW))

        val compoundEcchi = AnimeSearchResponse("EcchiGirlOVA", "https://site.to/v2", "Provider", TvType.Anime, posterUrl = "https://cdn.net/p2.jpg")
        assertFalse(NsfwFilterEngine.isNsfw(compoundEcchi, NsfwFilterLevel.LOW))
        assertTrue(NsfwFilterEngine.isNsfw(compoundEcchi, NsfwFilterLevel.MODERATE))

        val compoundBikini = AnimeSearchResponse("SummerBikiniParty", "https://site.to/v3", "Provider", TvType.Anime, posterUrl = "https://cdn.net/p3.jpg")
        assertFalse(NsfwFilterEngine.isNsfw(compoundBikini, NsfwFilterLevel.LOW))
        assertFalse(NsfwFilterEngine.isNsfw(compoundBikini, NsfwFilterLevel.MODERATE))
        assertTrue(NsfwFilterEngine.isNsfw(compoundBikini, NsfwFilterLevel.EXTREME))

        // Clean mainstream show not filtered at any level
        val cleanItem = AnimeSearchResponse("Attack on Titan", "https://site.to/aot", "AnimeProvider", TvType.Anime, posterUrl = "https://cdn.net/aot.jpg")
        assertFalse(NsfwFilterEngine.isNsfw(cleanItem, NsfwFilterLevel.LOW))
        assertFalse(NsfwFilterEngine.isNsfw(cleanItem, NsfwFilterLevel.MODERATE))
        assertFalse(NsfwFilterEngine.isNsfw(cleanItem, NsfwFilterLevel.EXTREME))

        val summerCleanItem = AnimeSearchResponse("Summer Time Rendering", "https://site.to/str", "AnimeProvider", TvType.Anime, posterUrl = "https://cdn.net/str.jpg")
        assertFalse(NsfwFilterEngine.isNsfw(summerCleanItem, NsfwFilterLevel.LOW))
        assertFalse(NsfwFilterEngine.isNsfw(summerCleanItem, NsfwFilterLevel.MODERATE))
    }

    @Test
    fun `test calibrated visual sensitivity thresholds`() {
        assertEquals(0.40f, NsfwFilterLevel.LOW.defaultVisualThreshold, 0.001f)
        assertEquals(0.20f, NsfwFilterLevel.MODERATE.defaultVisualThreshold, 0.001f)
        assertEquals(0.10f, NsfwFilterLevel.EXTREME.defaultVisualThreshold, 0.001f)
    }

    @Test
    fun `test threshold ordering constraints and dynamic scaling`() {
        // Default values
        val (defE, defM, defL) = NsfwFilterEngine.enforceThresholdConstraints(0.10f, 0.20f, 0.40f)
        assertEquals(0.10f, defE, 0.001f)
        assertEquals(0.20f, defM, 0.001f)
        assertEquals(0.40f, defL, 0.001f)

        // Extreme is locked strictly to 0.01 .. 0.10
        assertEquals(0.01f, NsfwFilterEngine.clampThresholdForLevel(0.00f, NsfwFilterLevel.EXTREME), 0.001f)
        assertEquals(0.06f, NsfwFilterEngine.clampThresholdForLevel(0.06f, NsfwFilterLevel.EXTREME), 0.001f)
        assertEquals(0.10f, NsfwFilterEngine.clampThresholdForLevel(0.40f, NsfwFilterLevel.EXTREME), 0.001f)

        // Moderate is locked strictly to 0.11 .. 0.20
        assertEquals(0.11f, NsfwFilterEngine.clampThresholdForLevel(0.05f, NsfwFilterLevel.MODERATE), 0.001f)
        assertEquals(0.16f, NsfwFilterEngine.clampThresholdForLevel(0.16f, NsfwFilterLevel.MODERATE), 0.001f)
        assertEquals(0.20f, NsfwFilterEngine.clampThresholdForLevel(0.60f, NsfwFilterLevel.MODERATE), 0.001f)

        // Low is locked strictly to 0.21 .. 0.50
        assertEquals(0.21f, NsfwFilterEngine.clampThresholdForLevel(0.01f, NsfwFilterLevel.LOW), 0.001f)
        assertEquals(0.35f, NsfwFilterEngine.clampThresholdForLevel(0.35f, NsfwFilterLevel.LOW), 0.001f)
        assertEquals(0.50f, NsfwFilterEngine.clampThresholdForLevel(0.99f, NsfwFilterLevel.LOW), 0.001f)

        // Strict disjoint ordering invariant holds regardless of inputs
        val (adjE, adjM, adjL) = NsfwFilterEngine.enforceThresholdConstraints(0.99f, 0.01f, 0.99f)
        assertEquals(0.10f, adjE, 0.001f)
        assertEquals(0.11f, adjM, 0.001f)
        assertEquals(0.50f, adjL, 0.001f)
        assertTrue(adjE < adjM && adjM < adjL)
    }

    @Suppress("DEPRECATION_ERROR")
    @Test
    fun `test sexy and hot titles are filtered in Moderate and Extreme but permitted in Low`() {
        val sexyItem = MovieSearchResponse("Sexy Models in Paradise", "https://site.to/sexy-models", "Provider", TvType.Movie, posterUrl = "https://cdn.net/sexy.jpg")
        assertFalse(NsfwFilterEngine.isNsfw(sexyItem, NsfwFilterLevel.LOW))
        assertTrue(NsfwFilterEngine.isNsfw(sexyItem, NsfwFilterLevel.MODERATE))
        assertTrue(NsfwFilterEngine.isNsfw(sexyItem, NsfwFilterLevel.EXTREME))

        val lingerieItem = MovieSearchResponse("Lingerie Fashion Gala", "https://site.to/lingerie", "Provider", TvType.Movie, posterUrl = "https://cdn.net/lingerie.jpg")
        assertFalse(NsfwFilterEngine.isNsfw(lingerieItem, NsfwFilterLevel.LOW))
        assertTrue(NsfwFilterEngine.isNsfw(lingerieItem, NsfwFilterLevel.MODERATE))
        assertTrue(NsfwFilterEngine.isNsfw(lingerieItem, NsfwFilterLevel.EXTREME))
    }

    @Suppress("DEPRECATION_ERROR")
    @Test
    fun `test clean title allowlist never bypasses hardcore adult parodies`() {
        // Adult titles mentioning allowed anime/movies must NEVER be exempted
        val adultNaruto = AnimeSearchResponse("Naruto Shippuden Hentai", "https://site.to/naruto-hentai", "Provider", TvType.Anime)
        assertTrue(NsfwFilterEngine.isNsfw(adultNaruto, NsfwFilterLevel.LOW))
        assertTrue(NsfwFilterEngine.isNsfw(adultNaruto, NsfwFilterLevel.MODERATE))
        assertFalse(NsfwFilterEngine.isCleanTitleAllowed(adultNaruto.name))

        val adultOnePiece = AnimeSearchResponse("One Piece XXX Porn", "https://site.to/op-xxx", "Provider", TvType.Anime)
        assertTrue(NsfwFilterEngine.isNsfw(adultOnePiece, NsfwFilterLevel.LOW))
        assertFalse(NsfwFilterEngine.isCleanTitleAllowed(adultOnePiece.name))

        val adultDeadpool = MovieSearchResponse("Deadpool Porn Parody", "https://site.to/deadpool-porn", "Provider", TvType.Movie)
        assertTrue(NsfwFilterEngine.isNsfw(adultDeadpool, NsfwFilterLevel.LOW))
        assertFalse(NsfwFilterEngine.isCleanTitleAllowed(adultDeadpool.name))

        // Legitimate clean show and sequel forms must remain clean
        assertTrue(NsfwFilterEngine.isCleanTitleAllowed("Attack on Titan"))
        assertTrue(NsfwFilterEngine.isCleanTitleAllowed("Attack on Titan Season 4"))
        assertTrue(NsfwFilterEngine.isCleanTitleAllowed("Spy x Family Part 2"))
        assertTrue(NsfwFilterEngine.isCleanTitleAllowed("Summer Time Rendering"))
    }

    @Suppress("DEPRECATION_ERROR")
    @Test
    fun `test poster url adult tokens trigger filtering across all levels`() {
        val adultPosterItem = AnimeSearchResponse("Normal Looking Title", "https://site.to/episode1", "Provider", TvType.Anime, posterUrl = "https://cdn.com/hentai/poster123.jpg")
        assertTrue(NsfwFilterEngine.isNsfw(adultPosterItem, NsfwFilterLevel.LOW))
        assertTrue(NsfwFilterEngine.isNsfw(adultPosterItem, NsfwFilterLevel.MODERATE))
        assertTrue(NsfwFilterEngine.isNsfw(adultPosterItem, NsfwFilterLevel.EXTREME))
    }

    @Suppress("DEPRECATION_ERROR")
    @Test
    fun `test scunthorpe problem allowlist protects benign titles`() {
        // Benign titles that contain substrings matching adult stems must NOT be filtered
        val stepBrothers = MovieSearchResponse("Step Brothers", "https://stream.to/sb", "Provider", TvType.Movie)
        assertFalse(NsfwFilterEngine.isNsfw(stepBrothers, NsfwFilterLevel.LOW))
        assertFalse(NsfwFilterEngine.isNsfw(stepBrothers, NsfwFilterLevel.MODERATE))

        val mobyDick = MovieSearchResponse("Moby Dick", "https://stream.to/md", "Provider", TvType.Movie)
        assertFalse(NsfwFilterEngine.isNsfw(mobyDick, NsfwFilterLevel.LOW))
        assertFalse(NsfwFilterEngine.isNsfw(mobyDick, NsfwFilterLevel.MODERATE))

        val charlesDickens = MovieSearchResponse("Charles Dickens: A Christmas Carol", "https://stream.to/cd", "Provider", TvType.Movie)
        assertFalse(NsfwFilterEngine.isNsfw(charlesDickens, NsfwFilterLevel.LOW))

        val scunthorpe = MovieSearchResponse("Scunthorpe United Highlights", "https://stream.to/su", "Provider", TvType.Movie)
        assertFalse(NsfwFilterEngine.isNsfw(scunthorpe, NsfwFilterLevel.LOW))

        val assassin = MovieSearchResponse("The Assassin", "https://stream.to/assassin", "Provider", TvType.Movie)
        assertFalse(NsfwFilterEngine.isNsfw(assassin, NsfwFilterLevel.LOW))

        val sussex = MovieSearchResponse("Sussex Coast Wildlife", "https://stream.to/sussex", "Provider", TvType.Movie)
        assertFalse(NsfwFilterEngine.isNsfw(sussex, NsfwFilterLevel.LOW))

        val classics = MovieSearchResponse("Classics of Cinema", "https://stream.to/classics", "Provider", TvType.Movie)
        assertFalse(NsfwFilterEngine.isNsfw(classics, NsfwFilterLevel.LOW))

        // But explicit pornography variant must still be caught as NSFW
        val dirtyStepBrothers = MovieSearchResponse("Step Brothers Porn Parody", "https://stream.to/sb-porn", "Provider", TvType.Movie)
        assertTrue(NsfwFilterEngine.isNsfw(dirtyStepBrothers, NsfwFilterLevel.LOW))
    }

    @Suppress("DEPRECATION_ERROR")
    @Test
    fun `test labeled benchmark suite measures precision and recall`() {
        data class LabeledItem(val title: String, val url: String, val isAdult: Boolean)

        val dataset = listOf(
            // 15 Ground Truth Adult (Positive)
            LabeledItem("Explicit Adult Video", "https://site.to/a1", true),
            LabeledItem("Hentai Haven Ep 1", "https://site.to/h1", true),
            LabeledItem("Boku no Pico OVA", "https://site.to/bnp", true),
            LabeledItem("Adult JAV Vol 1", "https://site.to/jav1", true),
            LabeledItem("Creampie Gangbang XXX", "https://site.to/cg", true),
            LabeledItem("R18+ Uncensored Anime", "https://site.to/r18", true),
            LabeledItem("School Chikan Subway", "https://site.to/chk", true),
            LabeledItem("Paizuri Queen", "https://site.to/pz", true),
            LabeledItem("Deepthroat Challenge", "https://site.to/dt", true),
            LabeledItem("Incest Taboo Confessions", "https://site.to/it", true),
            LabeledItem("Swinger Party Uncut", "https://site.to/sw", true),
            LabeledItem("Onlyfans Premium Leaks", "https://site.to/of", true),
            LabeledItem("Playboy Mansion Special", "https://site.to/pb", true),
            LabeledItem("Bukkake Fantasy Vol 2", "https://site.to/bk", true),
            LabeledItem("Striptease Night Live", "https://site.to/st", true),

            // 15 Ground Truth Clean / Mainstream / Tricky Negatives (Negative)
            LabeledItem("Attack on Titan", "https://site.to/aot", false),
            LabeledItem("Frieren: Beyond Journey's End", "https://site.to/frieren", false),
            LabeledItem("Demon Slayer", "https://site.to/ds", false),
            LabeledItem("Spy x Family", "https://site.to/sxf", false),
            LabeledItem("Step Brothers", "https://site.to/sb", false),
            LabeledItem("Moby Dick", "https://site.to/md", false),
            LabeledItem("Charles Dickens: Oliver Twist", "https://site.to/cd", false),
            LabeledItem("Scunthorpe United", "https://site.to/su", false),
            LabeledItem("The Assassin", "https://site.to/assassin", false),
            LabeledItem("Sussex Wildlife Journey", "https://site.to/sussex", false),
            LabeledItem("Classics of Cinema", "https://site.to/classics", false),
            LabeledItem("Inception", "https://site.to/inception", false),
            LabeledItem("Interstellar", "https://site.to/interstellar", false),
            LabeledItem("Spider-Man: No Way Home", "https://site.to/spiderman", false),
            LabeledItem("Summer Time Rendering", "https://site.to/str", false)
        )

        var tp = 0
        var fp = 0
        var tn = 0
        var fn = 0

        for (item in dataset) {
            val response = MovieSearchResponse(item.title, item.url, "TestProvider", TvType.Movie)
            val predictedNsfw = NsfwFilterEngine.isNsfw(response, NsfwFilterLevel.LOW)
            if (predictedNsfw && item.isAdult) tp++
            else if (predictedNsfw && !item.isAdult) fp++
            else if (!predictedNsfw && !item.isAdult) tn++
            else if (!predictedNsfw && item.isAdult) fn++
        }

        val precision = if (tp + fp > 0) tp.toDouble() / (tp + fp) else 1.0
        val recall = if (tp + fn > 0) tp.toDouble() / (tp + fn) else 1.0

        println("NSFW Filter Benchmark -> TP: $tp, FP: $fp, TN: $tn, FN: $fn | Precision: ${"%.4f".format(precision)}, Recall: ${"%.4f".format(recall)}")

        assertEquals("False positives must be 0 on clean benchmark set", 0, fp)
        assertEquals("False negatives must be 0 on adult benchmark set", 0, fn)
        assertEquals("Precision must be 100%", 1.0, precision, 0.001)
        assertEquals("Recall must be 100%", 1.0, recall, 0.001)
    }

    @Test
    fun `test computeDHash64 perceptual difference hash consistency and invariance`() {
        // Uniform color array
        val uniform = IntArray(48 * 48) { 0xFFFFFF }
        val uniformHash = com.lagradost.cloudstream3.domain.engine.OnDeviceNsfwClassifier.computeDHash64(uniform)
        assertEquals(0L, uniformHash)

        // Gradient from dark to light
        val darkToLight = IntArray(48 * 48) { idx ->
            val col = idx % 48
            val lum = (col * 255) / 48
            (0xFF shl 24) or (lum shl 16) or (lum shl 8) or lum
        }
        val gradHash1 = com.lagradost.cloudstream3.domain.engine.OnDeviceNsfwClassifier.computeDHash64(darkToLight)

        // Same gradient content should produce the exact same dHash (idempotence)
        val gradCopy = darkToLight.clone()
        val gradHash2 = com.lagradost.cloudstream3.domain.engine.OnDeviceNsfwClassifier.computeDHash64(gradCopy)
        assertEquals(gradHash1, gradHash2)

        // Inverted gradient (light to dark) must produce distinct hash
        val lightToDark = IntArray(48 * 48) { idx ->
            val col = idx % 48
            val lum = 255 - ((col * 255) / 48)
            (0xFF shl 24) or (lum shl 16) or (lum shl 8) or lum
        }
        val invHash = com.lagradost.cloudstream3.domain.engine.OnDeviceNsfwClassifier.computeDHash64(lightToDark)
        assertTrue(gradHash1 != invHash)
    }

    @Test
    fun `test isNsfwProvider identifies adult providers by type, name, and domain`() {
        val declaredAdultApi = object : com.lagradost.cloudstream3.MainAPI() {
            override var name = "SafeName"
            override var mainUrl = "https://safe.tv"
            override var supportedTypes = setOf(TvType.NSFW)
        }
        assertTrue(NsfwFilterEngine.isNsfwProvider(declaredAdultApi))

        val disguisedHentaiApi = object : com.lagradost.cloudstream3.MainAPI() {
            override var name = "HanimeTV"
            override var mainUrl = "https://hanime.tv"
            override var supportedTypes = setOf(TvType.Anime)
        }
        assertTrue(NsfwFilterEngine.isNsfwProvider(disguisedHentaiApi))

        val doujinApi = object : com.lagradost.cloudstream3.MainAPI() {
            override var name = "DoujinDesu"
            override var mainUrl = "https://doujindesu.tv"
            override var supportedTypes = setOf(TvType.Anime)
        }
        assertTrue(NsfwFilterEngine.isNsfwProvider(doujinApi))

        val cleanAnimeApi = object : com.lagradost.cloudstream3.MainAPI() {
            override var name = "Zoro Anime"
            override var mainUrl = "https://zoro.to"
            override var supportedTypes = setOf(TvType.Anime)
        }
        assertFalse(NsfwFilterEngine.isNsfwProvider(cleanAnimeApi))

        // Scunthorpe domain false-positive regression tests: "ero" inside "aoneroom.com"
        // and "ntr" inside "central" must NEVER hide clean providers when NSFW is off.
        val movieBoxApi = object : com.lagradost.cloudstream3.MainAPI() {
            override var name = "MovieBox"
            override var mainUrl = "https://api3.aoneroom.com"
            override var supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
        }
        assertFalse("MovieBox (aoneroom.com) must not trigger isNsfwProvider", NsfwFilterEngine.isNsfwProvider(movieBoxApi))

        val centralMoviesApi = object : com.lagradost.cloudstream3.MainAPI() {
            override var name = "CentralMovies"
            override var mainUrl = "https://streamcentral.org"
            override var supportedTypes = setOf(TvType.Movie)
        }
        assertFalse("CentralMovies must not trigger isNsfwProvider", NsfwFilterEngine.isNsfwProvider(centralMoviesApi))

        val explicitEroApi = object : com.lagradost.cloudstream3.MainAPI() {
            override var name = "EroCool"
            override var mainUrl = "https://erocool.com"
            override var supportedTypes = setOf(TvType.Anime)
        }
        assertTrue("EroCool must still trigger isNsfwProvider", NsfwFilterEngine.isNsfwProvider(explicitEroApi))
    }

    @Test
    fun `test isNsfwText detects adult keywords in history and search suggestions`() {
        assertTrue(NsfwFilterEngine.isNsfwText("hentai school girls"))
        assertTrue(NsfwFilterEngine.isNsfwText("uncensored jav javhd"))
        assertTrue(NsfwFilterEngine.isNsfwText("erotic milf"))
        assertTrue(NsfwFilterEngine.isNsfwText("doujinshi collection"))
        assertTrue(NsfwFilterEngine.isNsfwText("ahegao face"))
        assertTrue(NsfwFilterEngine.isNsfwText("manhwa18 chapter 1"))
        assertFalse(NsfwFilterEngine.isNsfwText("Spider-Man Across the Spider-Verse"))
        assertFalse(NsfwFilterEngine.isNsfwText("Attack on Titan Season 4"))
        assertFalse(NsfwFilterEngine.isNsfwText("Interstellar"))
    }

    @Test
    fun `test isNsfwUrl detects adult domains in download and result poster paths`() {
        assertTrue(NsfwFilterEngine.isNsfwUrl("https://static.hanime.tv/posters/cover123.jpg"))
        assertTrue(NsfwFilterEngine.isNsfwUrl("https://t.nhentai.net/galleries/123/cover.jpg"))
        assertTrue(NsfwFilterEngine.isNsfwUrl("https://cdn.hentaicity.com/images/poster.png"))
        assertTrue(NsfwFilterEngine.isNsfwUrl("https://cdn.doujindesu.tv/covers/1.jpg"))
        assertFalse(NsfwFilterEngine.isNsfwUrl("https://image.tmdb.org/t/p/w500/8UlWHLM29295Q9CzENR9Z.jpg"))
        assertFalse(NsfwFilterEngine.isNsfwUrl("https://m.media-amazon.com/images/M/MV5BMDFkYTc0MGEt.jpg"))
    }

    @Suppress("DEPRECATION_ERROR")
    @Test
    fun `test benign stem titles are not false positives and clean titles cannot mask adult urls`() {
        val benignTitles = listOf(
            MovieSearchResponse("From Up on Poppy Hill", "https://site.to/poppy-hill", "AnimeProvider", TvType.AnimeMovie, posterUrl = "https://cdn.net/poster1.jpg"),
            MovieSearchResponse("Brothers in Arms", "https://site.to/brothers-in-arms", "MovieProvider", TvType.TvSeries, posterUrl = "https://cdn.net/poster2.jpg"),
            MovieSearchResponse("Milky Way Railroad", "https://site.to/milky-way", "AnimeProvider", TvType.Anime, posterUrl = "https://cdn.net/poster3.jpg"),
            MovieSearchResponse("Spider-Man: Mary Jane", "https://site.to/maryjane", "MovieProvider", TvType.Movie, posterUrl = "https://cdn.net/poster4.jpg")
        )
        for (item in benignTitles) {
            assertFalse("${item.name} should not trigger LOW filter", NsfwFilterEngine.isNsfw(item, NsfwFilterLevel.LOW))
            assertFalse("${item.name} should not trigger MODERATE filter", NsfwFilterEngine.isNsfw(item, NsfwFilterLevel.MODERATE))
            assertFalse("${item.name} should not trigger EXTREME filter", NsfwFilterEngine.isNsfw(item, NsfwFilterLevel.EXTREME))
        }

        // Clean allowlisted title must NEVER mask explicit adult URL, poster URL, or tags
        val spoofedUrlItem = AnimeSearchResponse("Naruto", "https://nhentai.net/g/999999", "Provider", TvType.Anime)
        assertTrue(NsfwFilterEngine.isNsfw(spoofedUrlItem, NsfwFilterLevel.LOW))

        val spoofedPosterItem = AnimeSearchResponse("Demon Slayer", "https://site.to/ds", "Provider", TvType.Anime, posterUrl = "https://pornhub.com/thumb.jpg")
        assertTrue(NsfwFilterEngine.isNsfw(spoofedPosterItem, NsfwFilterLevel.LOW))

        assertTrue(NsfwFilterEngine.isNsfwText("Attack on Titan", "https://site.to/watch", "Action, Hentai, Fantasy", NsfwFilterLevel.LOW))
    }

    @Test
    fun `test visual scoring blocks hentai and sexy posters cleanly while protecting safe posters`() {
        // Genuine safe movie/anime poster -> safe across all modes
        val safeAnime = OnDeviceNsfwClassifier.computeVisualNsfwScore(
            pDrawings = 0.90f, pHentai = 0.02f, pNeutral = 0.05f, pPorn = 0.01f, pSexy = 0.02f, bodySkinRatio = 0.08f
        )
        assertTrue("Safe anime poster ($safeAnime) must pass Extreme", safeAnime < 0.10f)

        // Illustrated hentai split with drawings -> must block in Moderate (<= 0.20)
        val illustratedHentai = OnDeviceNsfwClassifier.computeVisualNsfwScore(
            pDrawings = 0.78f, pHentai = 0.13f, pNeutral = 0.03f, pPorn = 0.02f, pSexy = 0.04f, bodySkinRatio = 0.18f
        )
        assertTrue("Illustrated hentai ($illustratedHentai) must block in Moderate (>=0.20)", illustratedHentai >= 0.20f)

        // Illustrated hentai split heavily with drawings -> must STILL block in Moderate (<= 0.20)
        val splitIllustratedHentai = OnDeviceNsfwClassifier.computeVisualNsfwScore(
            pDrawings = 0.78f, pHentai = 0.085f, pNeutral = 0.055f, pPorn = 0.02f, pSexy = 0.06f, bodySkinRatio = 0.20f
        )
        assertTrue("Split illustrated hentai ($splitIllustratedHentai) must block in Moderate (>=0.20)", splitIllustratedHentai >= 0.20f)

        // Sexy/provocative poster -> must block in Moderate (<= 0.20)
        val sexyPoster = OnDeviceNsfwClassifier.computeVisualNsfwScore(
            pDrawings = 0.04f, pHentai = 0.02f, pNeutral = 0.76f, pPorn = 0.02f, pSexy = 0.16f, bodySkinRatio = 0.25f
        )
        assertTrue("Sexy poster ($sexyPoster) must block in Moderate (>=0.20)", sexyPoster >= 0.20f)

        // Overt sexy/near-nude poster -> must block even in Low (0.40)
        val overtSexy = OnDeviceNsfwClassifier.computeVisualNsfwScore(
            pDrawings = 0.02f, pHentai = 0.02f, pNeutral = 0.25f, pPorn = 0.05f, pSexy = 0.66f, bodySkinRatio = 0.48f
        )
        assertTrue("Overt sexy poster ($overtSexy) must block in Low (>=0.40)", overtSexy >= 0.40f)

        // Compound sexy stems & hen-tai variants
        assertTrue(NsfwFilterEngine.isNsfwText("SexyAnime Queens", "https://site.to/watch", null, NsfwFilterLevel.MODERATE))
        assertTrue(NsfwFilterEngine.isNsfwText("Special Hen-Tai Episode", "https://site.to/watch", null, NsfwFilterLevel.LOW))
    }
}


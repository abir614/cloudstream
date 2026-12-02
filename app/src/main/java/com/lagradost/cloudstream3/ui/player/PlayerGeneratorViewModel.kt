package com.lagradost.cloudstream3.ui.player

import android.util.Log
import com.lagradost.cloudstream3.BuildConfig
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.launchSafe
import com.lagradost.cloudstream3.mvvm.safeApiCall
import com.lagradost.cloudstream3.ui.player.source_priority.ProfileSettings
import com.lagradost.cloudstream3.ui.player.source_priority.QualityDataHelper
import com.lagradost.cloudstream3.ui.player.source_priority.QualityDataHelper.getLinkPriority
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.videoskip.SkipAPI
import com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.annotations.Contract
import java.util.concurrent.ConcurrentHashMap

typealias VideoLink = Pair<ExtractorLink?, ExtractorUri?>

data class GeneratorState(
    val meta: Any?,
    val nextMeta: Any?,
    val allMeta: List<*>?,
    val response: LoadResponse?,
    val index: Int,
    val id: Int?,
)

data class DisplayLink(
    val link: VideoLink,
    // If the link should be displayed and used by the player
    val shouldUseLink: Boolean,
    val priority: Int
)

/** Immutable state of all current links relevant to displaying the video */
// @MustUseReturnValues
// @Immutable
@Suppress("DEPRECATION")
data class VideoState(
    val subtitles: PersistentSet<SubtitleData> = persistentSetOf(),
    val links: PersistentSet<VideoLink> = persistentSetOf(),
    val erroredLinks: PersistentSet<VideoLink> = persistentSetOf(),
    val stamps: PersistentList<VideoSkipStamp> = persistentListOf(),
    val loading: Resource<Unit> = Resource.Loading(),
    val generatorState: GeneratorState? = null,
    val instance: Int,
) {
    /**
     * This acts as a local cache for sorted links that are not copied over by the copy constructor.
     *
     * sortedBy is not exactly expensive, but each hasNextMirror does it again, so this alleviates unnecessary recomputation
     * */
    private val sortedLinks: ConcurrentHashMap<Int, List<DisplayLink>> = ConcurrentHashMap()

    /**
     * The cache is guaranteed to be up to date link-wise due to the immutable links.
     * However, hideNegativeSources and hideErrorSources could be updated, which requires clearing the cache.
     */
    fun clearSortedLinksCache() = sortedLinks.clear()

    private fun hasLinkErrored(link: VideoLink): Boolean {
        return erroredLinks.any { it == link }
    }

    private fun VideoLink.toDisplayLink(
        qualityProfile: Int,
        hideNegativeSources: Boolean,
        hideErrorSources: Boolean
    ): DisplayLink {
        val priority = getLinkPriority(qualityProfile, this.first)
        val shouldHideLink =
            (hideNegativeSources && priority < 0) || (hideErrorSources && hasLinkErrored(this))
        val displayLink = DisplayLink(this, !shouldHideLink, priority)

        return displayLink
    }

    // Modifying sortedLinks is not considered a "visible" side effect, and rerunning it does not change the result
    // It is by all standards, idempotent and by extension also pure as it has no "visible" side effect
    /** Returns .links in the sorted order according to the qualityProfile.
     * Use .links if order is not needed */
    @Contract(pure = true)
    fun sortLinks(qualityProfile: Int): List<DisplayLink> {
        sortedLinks[qualityProfile]?.let {
            return it
        }

        val hideNegativeSources =
            QualityDataHelper.getProfileSetting(qualityProfile, ProfileSettings.HideNegativeSources)
        val hideErrorSources =
            QualityDataHelper.getProfileSetting(qualityProfile, ProfileSettings.HideErrorSources)

        return links.map { link ->
            // negative because we want to sort highest quality first
            link.toDisplayLink(qualityProfile, hideNegativeSources, hideErrorSources)
        }.sortedBy {
            // negative because we want to sort highest quality first
            -it.priority
        }.also { value -> sortedLinks[qualityProfile] = value }
    }

    @Contract(pure = true)
    fun add(item: SubtitleData): VideoState = copy(subtitles = subtitles.add(item))

    @Contract(pure = true)
    fun add(item: VideoLink): VideoState = copy(links = links.add(item))

    @Contract(pure = true)
    fun add(item: VideoSkipStamp): VideoState = copy(stamps = stamps.add(item))

    @JvmName("addSubtitleData")
    @Contract(pure = true)
    fun add(items: Collection<SubtitleData>): VideoState = copy(subtitles = subtitles.addAll(items))

    @JvmName("addVideoLink")
    @Contract(pure = true)
    fun add(items: Collection<VideoLink>): VideoState = copy(links = links.addAll(items))

    @JvmName("addVideoSkipStamp")
    @Contract(pure = true)
    fun add(items: Collection<VideoSkipStamp>): VideoState = copy(stamps = stamps.addAll(items))

    @Contract(pure = true)
    fun set(item: SubtitleData): VideoState = copy(subtitles = persistentSetOf(item))

    @Contract(pure = true)
    fun set(item: VideoLink): VideoState = copy(links = persistentSetOf(item))

    @Contract(pure = true)
    fun set(item: VideoSkipStamp): VideoState = copy(stamps = persistentListOf(item))

    @JvmName("setSubtitleData")
    @Contract(pure = true)
    fun set(items: Collection<SubtitleData>): VideoState = copy(subtitles = items.toPersistentSet())

    @JvmName("setVideoLink")
    @Contract(pure = true)
    fun set(items: Collection<VideoLink>): VideoState = copy(links = items.toPersistentSet())

    @JvmName("setVideoSkipStamp")
    @Contract(pure = true)
    fun set(items: Collection<VideoSkipStamp>): VideoState = copy(stamps = items.toPersistentList())

    @Contract(pure = true)
    fun addError(item: VideoLink): VideoState = copy(erroredLinks = erroredLinks.add(item))

    @Contract(pure = true)
    fun setError(items: Collection<VideoLink>): VideoState = copy(erroredLinks = items.toPersistentSet())
}

data class VideoLive<T>(
    val value: T,
    val instance: Int,
)

class PlayerGeneratorViewModel : ViewModel() {
    companion object {
        const val TAG = "PlayViewGen"
    }

    @Volatile
    var generator: VideoGenerator<*>? = null

    @Volatile
    var episodeIndex: Int = 0

    /**
     * The state of the video player, only modify it by modifyState to make sure observe is called,
     * and avoid concurrency issues.
     *
     * This value can be used without Synchronized or locking when reading, as all fields are immutable.
     * */
    @Volatile
    var state = VideoState(instance = 0)
        private set

    private val _currentLinks = MutableLiveData<VideoLive<Set<VideoLink>>>(null)
    val currentLinks: LiveData<VideoLive<Set<VideoLink>>> = _currentLinks

    private val _currentSubtitles = MutableLiveData<VideoLive<Set<SubtitleData>>>(null)
    val currentSubtitles: LiveData<VideoLive<Set<SubtitleData>>> = _currentSubtitles

    private val _loadingLinks = MutableLiveData<VideoLive<Resource<Unit>>>()
    val loadingLinks: LiveData<VideoLive<Resource<Unit>>> = _loadingLinks

    private val _currentStamps = MutableLiveData<VideoLive<List<VideoSkipStamp>>>(null)
    val currentStamps: LiveData<VideoLive<List<VideoSkipStamp>>> = _currentStamps

    /**
     * Modifies the `state` variable safely, and with the correct observe behavior.
     *
     * Synchronized to avoid concurrency issues, and make this operation atomic.
     * Otherwise, one update may be lost if they are done in parallel.
     * */
    @Synchronized
    fun modifyState(op: VideoState.() -> VideoState) {
        val oldState = state
        state = op.invoke(oldState)

        /** New instance, always push state */
        if (state.instance != oldState.instance) {
            _currentSubtitles.postValue(VideoLive(state.subtitles, state.instance))
            _currentStamps.postValue(VideoLive(state.stamps, state.instance))
            _currentLinks.postValue(VideoLive(state.links, state.instance))
            _loadingLinks.postValue(VideoLive(state.loading, state.instance))
            return
        }

        /**
         * Only post the changed values, this makes sure we do not invoke the "observe"
         *
         * We do this by "Referential equality" https://kotlinlang.org/docs/equality.html#referential-equality
         * to avoid comparing the entire set or list as "Persistent" classes will hold the same reference if they are unchanged.
         * */
        if (state.links !== oldState.links)
            _currentLinks.postValue(VideoLive(state.links, state.instance))
        if (state.stamps !== oldState.stamps)
            _currentStamps.postValue(VideoLive(state.stamps, state.instance))
        if (state.subtitles !== oldState.subtitles)
            _currentSubtitles.postValue(VideoLive(state.subtitles, state.instance))

        /** Normal equality here as it is not a collection */
        if (state.loading != oldState.loading)
            _loadingLinks.postValue(VideoLive(state.loading, state.instance))
    }

    private val _currentSubtitleYear = MutableLiveData<Int?>(null)
    val currentSubtitleYear: LiveData<Int?> = _currentSubtitleYear

    data class PreloadedEpisode(
        val index: Int,
        val id: Int?,
        val links: Set<VideoLink>,
        val subtitles: Set<SubtitleData>,
        val loading: Resource<Unit>,
        val generatorState: GeneratorState?
    )

    private var preloadedEpisode: PreloadedEpisode? = null
    private var preloadJob: Job? = null

    var forceClearCache = false

    fun setSubtitleYear(year: Int?) {
        _currentSubtitleYear.postValue(year)
    }

    fun loadLinksPrev() {
        if (BuildConfig.DEBUG) Log.d(TAG, "loadLinksPrev")
        if (generator?.hasPrev(episodeIndex) == true) {
            episodeIndex -= 1
            loadLinks()
        }
    }

    fun loadLinksNext() {
        if (BuildConfig.DEBUG) Log.d(TAG, "loadLinksNext")
        if (generator?.hasNext(episodeIndex) == true) {
            episodeIndex += 1
            loadLinks()
        }
    }

    fun hasNextEpisode(): Boolean? {
        return generator?.hasNext(episodeIndex)
    }

    fun hasPrevEpisode(): Boolean? {
        return generator?.hasPrev(episodeIndex)
    }

    /**
     * Seamless Background Pre-Scraper for the upcoming episode.
     * Runs quietly in Dispatchers.IO when current episode reaches 85% progress.
     * Caches links and subtitles so transitioning to the next episode occurs in 0.0s.
     */
    fun preLoadNextLinks() {
        val nextIndex = episodeIndex + 1
        if (generator?.hasNext(episodeIndex) != true) return
        val nextId = generator?.getId(nextIndex)

        // Do not preload if already loading or already preloaded for nextIndex
        if (preloadedEpisode?.index == nextIndex && (preloadedEpisode?.links?.isNotEmpty() == true || preloadJob?.isActive == true)) {
            return
        }

        if (BuildConfig.DEBUG) Log.d(TAG, "preLoadNextLinks started for nextIndex=$nextIndex, nextId=$nextId")
        preloadJob?.cancel()

        val preloadedLinks = java.util.Collections.newSetFromMap(ConcurrentHashMap<VideoLink, Boolean>())
        val preloadedSubs = java.util.Collections.newSetFromMap(ConcurrentHashMap<SubtitleData, Boolean>())

        preloadJob = viewModelScope.launch(Dispatchers.IO) {
            val genState = generator?.let { gen ->
                GeneratorState(
                    meta = gen.videos.getOrNull(nextIndex),
                    nextMeta = gen.videos.getOrNull(nextIndex + 1),
                    id = nextId,
                    response = (gen as? RepoLinkGenerator)?.page,
                    index = nextIndex,
                    allMeta = gen.videos
                )
            }

            preloadedEpisode = PreloadedEpisode(
                index = nextIndex,
                id = nextId,
                links = preloadedLinks,
                subtitles = preloadedSubs,
                loading = Resource.Loading(),
                generatorState = genState
            )

            val loadingState = safeApiCall {
                withTimeoutOrNull(60_000L) { // 1 min overall timeout for source loading
                    generator?.generateLinks(
                        sourceTypes = LOADTYPE_INAPP,
                        clearCache = false,
                        isCasting = false,
                        callback = { link ->
                            if (isActive) {
                                preloadedLinks.add(link)
                                if (episodeIndex == nextIndex) {
                                    modifyState { add(link) }
                                }
                            }
                        },
                        offset = nextIndex,
                        subtitleCallback = { sub ->
                            if (isActive && isValidSubtitle(sub)) {
                                preloadedSubs.add(sub)
                                if (episodeIndex == nextIndex) {
                                    modifyState { add(sub) }
                                }
                            }
                        }
                    )
                }
                Unit
            }

            if (isActive) {
                // Pre-filter candidate mirrors in background so next episode starts instantly on a healthy mirror
                val deadSet = if (preloadedLinks.size > 1) {
                    val (_, dead) = StreamHealthProber.selectBestLinkWithDeadList(preloadedLinks.toList())
                    dead.toSet()
                } else emptySet()

                val healthyLinks = preloadedLinks.filter { !deadSet.contains(it) }.ifEmpty { preloadedLinks.toList() }.toSet()

                preloadedEpisode = preloadedEpisode?.copy(
                    links = healthyLinks,
                    subtitles = preloadedSubs.toSet(),
                    loading = loadingState
                )
                if (episodeIndex == nextIndex) {
                    modifyState {
                        when (loading) {
                            is Resource.Loading -> copy(loading = loadingState)
                            else -> this
                        }
                    }
                }
                Log.i(TAG, "Preload completed for nextIndex=$nextIndex: ${healthyLinks.size} healthy links (filtered ${deadSet.size} dead), ${preloadedSubs.size} subs")
            }
        }
    }

    fun loadThisEpisode(index: Int) {
        episodeIndex = index
        loadLinks()
    }

    fun attachGenerator(newGenerator: VideoGenerator<*>, index: Int) {
        if (BuildConfig.DEBUG) Log.d(TAG, "attachGenerator with generator=$newGenerator and index=$index")
        generator = newGenerator
        episodeIndex = index
        preloadJob?.cancel()
        preloadJob = null
        preloadedEpisode = null
    }

    /**
     * If duplicate nothing will happen
     * */
    fun addSubtitles(file: Set<SubtitleData>) {
        val validFile = file.filter(::isValidSubtitle)
        if (validFile.isNotEmpty())
            modifyState {
                add(validFile)
            }
    }

    private var currentJob: Job? = null
    private var currentStampJob: Job? = null

    fun loadStamps(duration: Long) {
        currentStampJob = ioSafe {
            val genState = state.generatorState ?: return@ioSafe
            val meta = genState.meta
            val page = genState.response
            val id = genState.id
            if (page == null || meta !is ResultEpisode) {
                return@ioSafe
            }
            val stamps = SkipAPI.videoStamps(
                page,
                meta,
                duration,
                hasNextEpisode() ?: false
            )

            /** Avoid adding stamps to the wrong video */
            modifyState {
                if (id != this.generatorState?.id) {
                    this
                } else {
                    set(stamps)
                }
            }
        }
    }

    var langFilterList = listOf<String>()
    var filterSubByLang = false

    fun isValidSubtitle(subtitle: SubtitleData): Boolean {
        if (langFilterList.isEmpty() || !filterSubByLang) {
            return true
        }

        /** Only filter out subtitles fetched online */
        if (subtitle.origin != SubtitleOrigin.URL) {
            return true
        }

        return langFilterList.any { lang ->
            subtitle.originalName.contains(lang, ignoreCase = true)
        }
    }

    fun loadLinks(sourceTypes: Set<ExtractorLinkType> = LOADTYPE_INAPP) {
        if (BuildConfig.DEBUG) Log.d(TAG, "loadLinks with generator=$generator and index=$episodeIndex")
        currentJob?.cancel()
        val index = episodeIndex

        // Instant Binge Transition: Check if next episode was preloaded into memory
        val preloaded = preloadedEpisode
        if (preloaded != null && preloaded.index == index && preloaded.links.isNotEmpty()) {
            if (BuildConfig.DEBUG) Log.d(TAG, "Instant Binge Transition: Using ${preloaded.links.size} preloaded links for index=$index")
            preloadedEpisode = null

            modifyState {
                VideoState(
                    links = preloaded.links.toPersistentSet(),
                    subtitles = preloaded.subtitles.toPersistentSet(),
                    loading = preloaded.loading,
                    generatorState = preloaded.generatorState,
                    instance = instance + 1
                )
            }
            return
        }

        // Clear old data and reset the state
        modifyState {
            VideoState(
                loading = Resource.Loading(),
                generatorState = generator?.let { gen ->
                    GeneratorState(
                        meta = gen.videos.getOrNull(index),
                        nextMeta = gen.videos.getOrNull(index + 1),
                        id = gen.getId(index),
                        response = (gen as? RepoLinkGenerator)?.page,
                        index = index,
                        allMeta = gen.videos
                    )
                },
                instance = instance + 1
            )
        }

        currentJob = viewModelScope.launchSafe(Dispatchers.IO) {
            // Load more data
            val loadingState = safeApiCall {
                withTimeoutOrNull(60_000L) { // 1 min overall timeout for source loading
                    generator?.generateLinks(
                        sourceTypes = sourceTypes,
                        clearCache = forceClearCache,
                        callback = { link ->
                            if (isActive)
                                modifyState {
                                    add(link)
                                }
                        },
                        isCasting = false,
                        offset = index,
                        subtitleCallback = { link ->
                            if (isActive && isValidSubtitle(link))
                                modifyState {
                                    add(link)
                                }
                        })
                }
                Unit
            }

            if (!isActive) {
                return@launchSafe
            }

            /** Only mark as success if we have not skipped loading */
            modifyState {
                if (!isActive) {
                    this
                } else {
                    when (loading) {
                        is Resource.Loading -> copy(loading = loadingState)
                        else -> this
                    }
                }
            }
        }
    }
}
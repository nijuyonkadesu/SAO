package one.njk.sao.floating

import one.njk.sao.source.*
import one.njk.sao.usage.*

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class PickerState(val items: List<MediaItem> = emptyList(), val loading: Boolean = true,
    val error: Boolean = false, val query: MediaQuery = MediaQuery(), val loadingMore: Boolean = false,
    val hasMore: Boolean = false, val sourceId: String = LOCAL_SOURCE_ID, val sequenceId: String? = null, val errorMessage: Int? = null)

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@HiltViewModel
class PickerViewModel @Inject constructor(private val source: MediaSource,
    private val preferences: FloatingPreferences,
    private val exports: MediaExports, private val clipboard: ClipboardPublisher,
    private val session: PickerBrowseSession = PickerBrowseSession(),
    private val savedState: SavedStateHandle = SavedStateHandle(),
    private val dispatchers: FloatingDispatchers = FloatingDispatchers(),
    private val usage: UsageRecorder = NoUsageRecorder) : ViewModel() {
    private val visibilityOwner = Any()
    private var pickerShowing = false
    private val visibleState = MutableStateFlow(false)
    internal fun pickerVisible(visible: Boolean) {
        pickerShowing = visible
        visibleState.value = visible
        FloatingSession.pickerVisible(visibilityOwner, visible)
        session.sequenceVisible(visibilityOwner, visible)
    }
    private val initial = if (savedState.contains(QUERY_TEXT)) PickerBrowseState(
        MediaQuery(savedState[QUERY_TEXT] ?: "", savedState[QUERY_FILTER],
            SearchMode.entries.firstOrNull { it.name == savedState.get<String>(QUERY_MODE) } ?: SearchMode.CONTEXT,
            SearchQueryState.decode(savedState[QUERY_CONSTRAINTS]), savedState[QUERY_RANDOM]), MediaIdentity.decode(savedState[FOCUSED_ID]))
        else session.snapshot()
    private val queryState = MutableStateFlow(initial.query)
    private var typingQuery: MediaQuery?=null
    val query = queryState.asStateFlow()
    private var searchFocusedId: MediaIdentity? = initial.focusedId
    val focusedId: MediaIdentity? get() = if (sequence.state.value == null) searchFocusedId else sequence.focusedId
    private var rememberedQuery: MediaQuery? = null
    private val sequence = session.acquireSequence(visibilityOwner, source, dispatchers, initial.query)
    val canBrowseSequence = source.capabilities.map { it.sequence }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    init { rememberBrowsing() }

    internal val currentSequenceId get() = sequence.state.value?.id
    internal fun isCurrentBrowse(key: PickerBrowseKey) = session.ownsSequence(visibilityOwner) && key.sourceId == appliedSource &&
        key.query == query.value && key.sequenceId == currentSequenceId
    internal fun focusForBrowse(sequenceId: String?): MediaIdentity? =
        if (sequenceId == null) searchFocusedId else sequence.focusedId

    fun focus(id: MediaIdentity?, sequenceId: String? = currentSequenceId) {
        if (!session.ownsSequence(visibilityOwner) || sequenceId != currentSequenceId) return
        if (focusedId == id) return
        if (sequenceId == null) searchFocusedId = id else sequence.focus(id)
        rememberBrowsing()
    }
    fun rememberBrowsing() {
        if (!session.ownsSequence(visibilityOwner)) return
        // SavedStateHandle is serialized by Android's lifecycle saved-state mechanism, not DataStore.
        if (rememberedQuery != query.value) {
            rememberedQuery = query.value
            savedState[QUERY_TEXT] = query.value.text
            savedState[QUERY_FILTER] = query.value.filter
            savedState[QUERY_MODE] = query.value.mode.name
            savedState[QUERY_CONSTRAINTS] = SearchQueryState.encode(query.value.constraints)
            savedState[QUERY_RANDOM] = query.value.randomRequest
        }
        val searchFocus = searchFocusedId
        savedState[FOCUSED_ID] = searchFocus?.encode()
        session.remember(PickerBrowseState(query.value, searchFocus))
    }
    val selection = MutableStateFlow<MediaItem?>(null)
    val copyStatus = MutableStateFlow<Int>(one.njk.sao.R.string.picker_choose)
    private val request = ClipboardRequest()
    private var copying: Job? = null
    private var preferredOverride: Boolean? = null
    fun clearSelection() { request.next(); copying?.cancel(); selection.value = null; copyStatus.value = one.njk.sao.R.string.picker_choose }
    /** An explicit dock action adopts the center; scrolling alone never changes clipboard work. */
    fun selectForAction(item: MediaItem) {
        if (selection.value == item) return
        clearSelection(); selection.value = item
    }
    fun select(item: MediaItem, target: MessagingTarget) { selectForAction(item); copy(target) }
    fun copy(target: MessagingTarget, prefer: Boolean? = preferredOverride) {
        val item = selection.value ?: return
        val version = request.next(); copying?.cancel()
        copyStatus.value = one.njk.sao.R.string.picker_copying
        copying = viewModelScope.launch {
            try {
                val options = preferences.current()
                val choice = DeliveryPolicy.clipboard(item, prefer ?: options.preferStickers, target)
                val media = clipboard.shared(exports.prepare(item, choice.rendition, DeliveryPolicy.stickerRequirements(target, options.fitTelegramStickers)), target)
                if (source.owns(item) && clipboard.publish(item, media, request, version)) copyStatus.value = when {
                    item.isVideo -> one.njk.sao.R.string.picker_video_copied
                    item.animated -> one.njk.sao.R.string.picker_gif_copied
                    choice.mediaFallback -> one.njk.sao.R.string.picker_media_fallback
                    choice.rendition == ExportRendition.STICKER_PNG -> one.njk.sao.R.string.picker_sticker_copied
                    choice.rendition == ExportRendition.STICKER_WEBP -> one.njk.sao.R.string.picker_telegram_sticker_copied
                    else -> one.njk.sao.R.string.picker_copied
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { if (request.current(version)) copyStatus.value = (error as? SourceReadException)?.messageRes
                ?: (error as? MediaExportException)?.messageRes ?: one.njk.sao.R.string.picker_copy_failed }
        }
    }
    fun copyFilename(item: MediaItem) {
        if(item.filename.isNullOrBlank()) return
        selectForAction(item)
        val version=request.next(); copying?.cancel()
        copying=viewModelScope.launch {
            try {
                if(source.owns(item) && clipboard.publishFilename(item,request,version))
                    copyStatus.value=one.njk.sao.R.string.media_filename_copied
            } catch(cancelled: CancellationException) { throw cancelled }
            catch(_: Exception) { if(request.current(version)) copyStatus.value=one.njk.sao.R.string.picker_copy_failed }
        }
    }
    suspend fun prepareClipboard(target: MessagingTarget, gifCheck: suspend (GifConversionCost?) -> Unit = {}, delivery: suspend (ExportedMedia) -> ExportedMedia = { it }): Boolean {
        val item = selection.value ?: return false
        val version = request.next(); copying?.cancel()
        val options=preferences.current()
        val choice = DeliveryPolicy.clipboard(item, preferredOverride ?: options.preferStickers, target)
        val mime=DeliveryPolicy.mediaMime(item.mimeType,target,item.hasMotion,options.motionDelivery)
        val media = delivery(if(choice.rendition==ExportRendition.MEDIA) exports.compatible(item,mime,gifCheck)
            else exports.prepare(item,choice.rendition,DeliveryPolicy.stickerRequirements(target,options.fitTelegramStickers)))
        val delivered = clipboard.shared(media, target)
        return source.owns(item) && clipboard.publish(item, delivered, request, version, recordUsage=false)
    }
    override fun onCleared() { session.releaseSequence(visibilityOwner); request.next(); pickerVisible(false) }

    val options = preferences.options.onEach {
        if (preferredOverride == it.preferStickers) preferredOverride = null
        if (!it.browseSequence) backToResults()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), FloatingOptions())
    // false: next page; true: merge changed local-index results without resetting the carousel.
    private val pageRequests = Channel<Boolean>(Channel.CONFLATED)
    private var requestingPage = false
    private val refresh = MutableStateFlow(0)
    private var appliedSource: String? = null
    private data class ResultsRequest(val query: MediaQuery,val sourceId: String,val revision: Int,val ready: Boolean)
    init { viewModelScope.launch {
        visibleState.flatMapLatest { visible -> if(visible) source.changes.catch { error -> if(error is CancellationException) throw error } else kotlinx.coroutines.flow.emptyFlow() }
            .sample(1000)
            .collect {
                if(pickerShowing && !state.value.error && !state.value.loading && !state.value.loadingMore && query.value.randomRequest==null && session.results(source.identity.first(),query.value)!=null) pageRequests.trySend(true)
            }
    } }
    private val resultsState = combine(query.debounce { if(it==typingQuery) 180L else 0L }, source.identity, source.capabilities, refresh) { _,id,capabilities,revision ->
        // Other explicit triggers use the latest text even while its typing debounce is pending.
        val value=query.value
        ResultsRequest(value,id,revision,capabilities.sourceId==id && (!capabilities.searchOptions || value.mode in capabilities.modes))
    }.distinctUntilChanged().flatMapLatest { (query, sourceId, _,ready) -> flow {
            while (pageRequests.tryReceive().isSuccess) { /* Drop requests from the old result set. */ }
            requestingPage = false
            if (session.ownsSequence(visibilityOwner) && (appliedSource != null && appliedSource != sourceId ||
                sequence.state.value?.sourceId?.let { it != sourceId } == true)) {
                sequence.close(); searchFocusedId = null; clearSelection(); rememberBrowsing()
            }
            appliedSource = sourceId
            // Keep unready requests in flatMapLatest so a source/mode change cancels old work
            // immediately, even when its replacement's capabilities have not arrived yet.
            if(!ready) { emit(PickerState(query=query,sourceId=sourceId)); return@flow }
            var snapshot = session.results(sourceId, query)
            if (snapshot == null) {
                emit(PickerState(query = query, sourceId = sourceId))
                val started=android.os.SystemClock.elapsedRealtime()
                val mode=if(query.randomRequest!=null) UsageSearchMode.RANDOM else query.mode.usageMode()
                val page = try {
                    source.page(query).also { page ->
                        if(source.identity.first()!=sourceId) throw CancellationException("Source changed")
                        usage.record(UsageEvent(UsageAction.SEARCH,UsageSurface.PICKER,sourceId,searchMode=mode,
                            outcome=if(page.interrupted) UsageOutcome.UNCERTAIN else UsageOutcome.ACCEPTED,
                            results=page.items.size.toLong(),latencyMillis=android.os.SystemClock.elapsedRealtime()-started))
                    }
                } catch(cancelled: CancellationException) { throw cancelled }
                catch(error: Exception) {
                    usage.record(UsageEvent(UsageAction.SEARCH,UsageSurface.PICKER,sourceId,searchMode=mode,
                        outcome=UsageOutcome.FAILED,latencyMillis=android.os.SystemClock.elapsedRealtime()-started))
                    throw error
                }
                snapshot = PickerResultsSnapshot(sourceId, query, uniqueItems(page.items), page.nextCursor, interrupted = page.interrupted)
                session.rememberResults(snapshot)
            }
            var current = requireNotNull(snapshot)
            val random = query.randomRequest != null
            var pageError = current.interrupted
            var pageErrorMessage: Int? = if(current.interrupted) one.njk.sao.R.string.source_all_interrupted else null
            while (true) {
                // A random batch has no continuation cursor: each scroll-triggered page is a
                // fresh sample from the same request, so more results are always available.
                emit(PickerState(current.items, loading = false, error = pageError, query = query,
                    hasMore = random || current.nextCursor != null, sourceId = sourceId, errorMessage = pageErrorMessage))
                requestingPage = false
                val updated = pageRequests.receive()
                val cursor = if(updated) null else current.nextCursor
                if(!updated) emit(PickerState(current.items, loading = false, query = query, loadingMore = true, sourceId = sourceId))
                try {
                    val page = source.page(query, cursor)
                    if (source.identity.first() != sourceId) throw CancellationException("Source changed")
                    val seen = if(updated) emptySet() else current.seenCursors + listOfNotNull(cursor)
                    val merged = if(updated) {
                        val latest=page.items.associateBy { it.identityKey }
                        current.items.map { latest[it.identityKey] ?: it } + page.items
                    } else if(cursor==null && !random) page.items else current.items + page.items
                    current = PickerResultsSnapshot(sourceId, query,
                        uniqueItems(merged),
                        page.nextCursor?.takeUnless { it in seen }, seen, page.interrupted)
                    session.rememberResults(current)
                    pageError = page.interrupted; pageErrorMessage = if(page.interrupted) one.njk.sao.R.string.source_all_interrupted else null
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { pageError = true; pageErrorMessage = (error as? SourceReadException)?.messageRes }
            }
        }.catch { error -> emit(PickerState(loading = false, error = true, query = query, sourceId = sourceId,
            errorMessage = (error as? SourceReadException)?.messageRes)) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PickerState())
    val state = combine(resultsState, sequence.state) { results, nearby ->
        if (nearby == null || nearby.sourceId != results.sourceId) results else PickerState(
            nearby.items, nearby.loading, nearby.error, results.query, nearby.loadingMore,
            nearby.newer != null || nearby.older != null, nearby.sourceId, nearby.id, nearby.errorMessage)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PickerState())
    fun browseSequence(item: MediaItem) {
        if (currentSequenceId != null) return
        val current = state.value
        if (!pickerShowing || !session.ownsSequence(visibilityOwner) || !options.value.browseSequence || !canBrowseSequence.value || current.loading || current.loadingMore ||
            current.query != query.value || current.items.none { it.identityKey == item.identityKey }) return
        sequence.open(item, current.sourceId)
    }
    fun backToResults(): Boolean {
        if (!session.ownsSequence(visibilityOwner) || sequence.state.value == null) return false
        sequence.close(); rememberBrowsing()
        return true
    }
    fun loadMore(position: Int) {
        if (!pickerShowing || !session.ownsSequence(visibilityOwner)) return
        if (sequence.state.value != null) { sequence.loadMore(position); return }
        val value = state.value
        if (value.query == query.value && value.hasMore && !value.error && !value.loading && !value.loadingMore && !requestingPage && position >= value.items.size - 10) {
            requestingPage = true; pageRequests.trySend(false)
        }
    }
    fun retry() {
        if (!pickerShowing || !session.ownsSequence(visibilityOwner)) return
        if (sequence.state.value != null) sequence.retry()
        else if (state.value.items.isNotEmpty() || state.value.hasMore) pageRequests.trySend(false) else refresh.value++
    }
    private suspend fun uniqueItems(items: List<MediaItem>) = withContext(dispatchers.cpu) {
        // Stable remote asset identity avoids duplicates if its revision changes between pages.
        items.distinctBy { it.identityKey }
    }
    private fun searchQuery(value: MediaQuery,typing: Boolean=false) {
        if (!session.ownsSequence(visibilityOwner) || query.value == value) return
        backToResults()
        typingQuery=value.takeIf { typing }
        queryState.value = value; searchFocusedId = null
        rememberBrowsing()
    }
    fun search(text: String) {
        // EditText's saved-view restoration can emit the same empty text as a random batch.
        if (text != query.value.text) searchQuery(query.value.copy(text = text, randomRequest = null),typing=true)
    }
    fun emojiShortcut(text: String) { searchQuery(query.value.copy(text=text,filter=null,randomRequest=null)) }
    fun filter(value: String?) { searchQuery(query.value.copy(filter = value)) }
    fun searchMode(value: SearchMode) { searchQuery(query.value.copy(mode = value, randomRequest = null)) }
    fun searchConstraints(value: SearchConstraints) { searchQuery(query.value.copy(constraints = value)) }
    fun clearSearchConstraints() { searchQuery(query.value.copy(constraints = SearchConstraints())) }
    fun lucky() {
        // Disable overlapping taps while the debounce or source read is in flight.
        if (state.value.loading || state.value.loadingMore || state.value.query != query.value) return
        clearSelection()
        searchQuery(query.value.copy(text = "", randomRequest = java.util.UUID.randomUUID().toString()))
    }
    fun motionDelivery(value: MotionDelivery) {
        viewModelScope.launch { preferences.motionDelivery(value) }
    }
    fun preferStickers(value: Boolean) {
        preferredOverride = value
        viewModelScope.launch { preferences.preferStickers(value) }
    }
    companion object {
        internal const val QUERY_TEXT = "picker_query_text"
        internal const val QUERY_FILTER = "picker_query_filter"
        internal const val QUERY_MODE = "picker_query_mode"
        internal const val QUERY_CONSTRAINTS = "picker_query_constraints"
        internal const val QUERY_RANDOM = "picker_query_random"
        internal const val FOCUSED_ID = "picker_focused_id"
    }

}

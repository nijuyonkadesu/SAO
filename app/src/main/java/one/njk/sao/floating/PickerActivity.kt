package one.njk.sao.floating

import one.njk.sao.ui.SaoMotion

import one.njk.sao.source.*
import one.njk.sao.usage.*

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil3.ImageLoader
import com.google.android.material.chip.Chip
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import one.njk.sao.R
import one.njk.sao.databinding.ActivityPickerBinding
import one.njk.sao.floating.nativebridge.InstagramStickerFormat
import one.njk.sao.floating.nativebridge.NativeInsertResult
import one.njk.sao.floating.nativebridge.NativeBridgeRegistry
import javax.inject.Inject

@AndroidEntryPoint
class PickerActivity : AppCompatActivity() {
    private val motion by lazy { SaoMotion(this) }
    @Inject lateinit var imageLoader: ImageLoader
    @Inject lateinit var exports: MediaExports
    @Inject lateinit var source: MediaSource
    @Inject lateinit var dispatchers: FloatingDispatchers
    @Inject lateinit var apps: AppCatalog
    @Inject lateinit var usage: UsageRecorder
    @Inject lateinit var emojiKeywords: one.njk.sao.floating.emoji.EmojiKeywords
    @Inject lateinit var suggestionRequests: one.njk.sao.floating.search.SuggestionRequests
    private val model: PickerViewModel by viewModels()
    private val sourcesModel: SourceProfilesViewModel by viewModels()
    private val searchOptions: SearchOptionsViewModel by viewModels()
    private lateinit var searchController: PickerSearchController
    private data class SourceGestureChoice(val id: String?, val name: String)
    private lateinit var sourceGesture: HoldDragSelector<SourceGestureChoice>
    private lateinit var windowMotion: PickerWindowMotion
    private var imeHeight = 0
    private lateinit var binding: ActivityPickerBinding
    private lateinit var dockMarquees: PickerMarquees
    private lateinit var resultsCarousel: PickerCarousel
    private lateinit var sequenceCarousel: PickerCarousel
    private val carousel get() = if (renderedSequence == null) resultsCarousel else sequenceCarousel
    private val adapter get() = carousel.adapter
    private var targetPackage: String? = null
    private var pasteAnchor: String? = null
    private var nativeSession: String? = null
    private var targetName: String? = null
    private var busy = false
    private var syncingQuery = false
    private var editing = false
    private var hadIme = false
    private var compactEditing = false
    private var compactSequence = false
    private var dockLayoutMode = -1
    private var modeChipWidth = 0
    private var renderedSequence: String? = null
    private var options = FloatingOptions()
    private var canShareSticker = false
    private var canAttachInstagram = false
    private var capabilityJob: Job? = null
    private var capabilityMime: String? = null
    private var catalog = SourceCatalog()
    private var completionCapabilities = SourceCapabilities()
    private var appChoices: List<AppChoice> = emptyList()
    private lateinit var metrics: android.view.WindowMetrics
    private val target get() = AppFamilyResolver.resolve(targetPackage, options.telegramPackages)

    override fun onCreate(savedInstanceState: Bundle?) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        super.onCreate(savedInstanceState)
        readContext()
        binding = ActivityPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        dockMarquees = PickerMarquees(lifecycleScope, binding.selectionTitle, binding.selectionMessage)
        ResultHoldAction(binding.selectionTitle, { !carousel.centeredItem?.filename.isNullOrBlank() },
            { options.longPressMs.toLong() }, {}, { carousel.centeredItem?.let(model::copyFilename) })
        window.setLayout(-1, -1)
        metrics = windowManager.maximumWindowMetrics
        binding.root.setOnClickListener { finish() }
        binding.pickerPanel.setOnClickListener { }
        binding.pickerHeader.addOnLayoutChangeListener { _,left,_,right,_,oldLeft,_,oldRight,_ ->
            if(right-left!=oldRight-oldLeft && !isFinishing && !isDestroyed) renderHeader()
        }
        binding.close.setOnClickListener { finish() }
        binding.sourceToggle.setOnClickListener { collapseSearch(); showSource(!binding.sourcePanel.isVisible) }
        binding.sourceBack.setOnClickListener { showSource(false) }
        binding.sourceConfigure.setOnClickListener { addMediaSource(floating = true) }
        binding.addFirstSource.setOnClickListener {
            if (sourcesModel.state.value.catalog.profiles.isNotEmpty()) startActivity(Intent(this, SourceSettingsActivity::class.java))
            else addMediaSource(floating = true)
        }
        val sourceAdapter = SourceListAdapter({ id -> sourcesModel.selectFloating(id) }) { id ->
            editMediaSource(catalog.profiles.firstOrNull { it.id == id }, floating = true)
        }
        binding.sourceList.layoutManager = LinearLayoutManager(this); binding.sourceList.adapter = sourceAdapter
        binding.message.setOnClickListener { model.retry() }
        binding.sequenceBack.setOnClickListener {
            collapseSearch(); showSource(false); showTargets(false); model.backToResults()
        }
        binding.searchToggle.setOnClickListener {
            if (editing && searchController.controlsAvailable && !binding.searchControls.isVisible) searchController.open()
            else if (editing) collapseSearch() else expandSearch()
        }
        fun createCarousel(view: RecyclerView, sequence: Boolean): PickerCarousel {
            val media = MediaCarouselAdapter(imageLoader, lifecycleScope, source, prefetch = { position ->
                if (!sequence && model.currentSequenceId == null && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                    view.isShown && !compactEditing) model.loadMore(position)
            }, holdDelay = { options.longPressMs.toLong() },
                canHold = { !sequence && model.currentSequenceId == null && options.browseSequence && model.canBrowseSequence.value && !busy &&
                    !model.state.value.loading && !model.state.value.loadingMore && model.state.value.query == model.query.value }, held = { item ->
                    recordFocus(); collapseSearch(); model.browseSequence(item)
                }) { item ->
                if (!busy) {
                    collapseSearch(); carousel.adapter.focusedId = item.identityKey
                    carousel.view.smoothScrollToPosition(carousel.adapter.currentList.indexOfFirst { it.identityKey == item.identityKey })
                    model.select(item, target)
                }
            }
            media.showUploadTime = sequence
            return PickerCarousel(view, media, current = { key -> model.isCurrentBrowse(key) },
                focused = { key -> model.focusForBrowse(key.sequenceId) },
                focusChanged = { key, id, position ->
                    model.focus(id, key.sequenceId); model.loadMore(position)
                }, centerChanged = ::centerChanged, remember = model::rememberBrowsing, dragging = ::collapseSearch)
        }
        resultsCarousel = createCarousel(binding.mediaGrid, false)
        sequenceCarousel = createCarousel(binding.sequenceGrid, true)
        searchController = PickerSearchController(this, binding, model, searchOptions, source, imageLoader,motion,
            visibilityChanged = { visible ->
                if (visible) binding.search.dismissSuggestions()
                if (visible) { showSource(false); showTargets(false); binding.message.isVisible = false }
                showCarousels()
                resize(imeHeight)
            }, redraw = { renderHeader(); resize(imeHeight) }, randomRequested = { collapseSearch(); model.lucky() },
            beforeGesture = { binding.search.dismissSuggestions(); if (::sourceGesture.isInitialized) sourceGesture.cancel() })
        sourceGesture = HoldDragSelector(binding.sourceToggle, binding.root as FrameLayout,
            choices = ::sourceGestureChoices,
            selected = { SourceGestureChoice(catalog.selectedId, catalog.selected?.displayName(this) ?: getString(R.string.picker_source_none)) },
            label = { it.name }, identity = { catalog.identity },
            apply = { choice ->
                showSource(false)
                sourcesModel.selectFloating(choice.id)
            }, title = R.string.sources_title, chooseAction = R.string.source_hold_choose,
            nextAction = R.string.source_hold_next, previousAction = R.string.source_hold_previous,
            opening = { binding.search.dismissSuggestions(); searchController.cancelGesture() },
            hint = { getString(R.string.source_hold_release) }, holdDelay = { options.longPressMs.toLong() })
        binding.search.bind(emojiKeywords, this, binding.searchField) {
            editing && !searchController.visible && !binding.sourcePanel.isVisible && !binding.targetList.isVisible
        }
        binding.search.sourceSuggestions(context = {
            val query=model.query.value
            if(completionCapabilities.sourceId==catalog.identity && query.mode in completionCapabilities.suggestionModes)
                one.njk.sao.floating.search.SourceCompletionContext(catalog.identity,query) else null
        }) { context,cursor -> suggestionRequests.run(context.sourceId,cursor) {
            val answer = source.withSource(context.sourceId) { it.suggestions(context.query,cursor) }
            check(catalog.identity==context.sourceId) { "Source changed" }
            answer
        } }
        binding.search.setText(model.query.value.text)
        binding.search.doAfterTextChanged {
            if (!syncingQuery) model.search(it?.toString().orEmpty())
            renderHeader()
        }
        binding.search.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                if (!binding.search.completeHighlightedSuggestion()) { model.backToResults(); collapseSearch() }
                true
            } else false
        }
        binding.preferStickers.setOnClickListener {
            // This chip names the active mode, so both modes keep their active checkmark.
            binding.preferStickers.isChecked = true
            collapseSearch(); model.preferStickers(!options.preferStickers)
        }
        binding.copyAction.setOnClickListener { withCenteredItem { model.copy(target) } }
        binding.pasteAction.setOnClickListener { withCenteredItem { item -> dispatch {
            val rendition = nativePasteRendition(item)
            if (rendition != null) {
                nativeInsert(item, rendition)
            } else {
                val event=mediaUsage(UsageAction.PASTE,UsageSurface.PICKER,item,target.usageTarget(),UsageRoute.ACCESSIBILITY)
                val prepared=model.prepareClipboard(target,gifCheck={ GifConversionDialog.confirm(this,it) }) { limitAttachment(item,it) }
                val pkg=targetPackage
                if(prepared && PasteAssistService.requestPaste(pasteAnchor,pkg,event)) finish()
                else if(prepared && pkg != null && options.forcePasteAssistance) { rootPaste(pkg,event); finish() }
                else { usage.record(event.copy(outcome=UsageOutcome.FAILED)); inlineFailure(R.string.floating_paste_unavailable) }
            }
        } } }
        binding.mediaAction.setOnClickListener { withCenteredItem { item -> dispatch {
            share(item, if (telegramStickerFallback(item)) ExportRendition.STICKER_WEBP else ExportRendition.MEDIA)
        } } }
        binding.stickerAction.setOnClickListener { withCenteredItem { item ->
            if (item.hasMotion) model.motionDelivery(if (options.motionDelivery == MotionDelivery.GIF)
                MotionDelivery.ORIGINAL else MotionDelivery.GIF)
        } }
        binding.targetLabel.setOnClickListener {
            if (target == MessagingTarget.OTHER && appChoices.isNotEmpty()) {
                collapseSearch(); showTargets(!binding.targetList.isVisible)
            }
        }
        binding.targetList.layoutManager = LinearLayoutManager(this)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when { cancelPickerGesture() -> Unit
                    binding.search.dismissSuggestions() -> Unit
                    searchController.visible && hadIme -> searchController.hideKeyboard()
                    searchController.visible -> searchController.close()
                    editing -> collapseSearch(); binding.sourcePanel.isVisible -> showSource(false)
                    binding.targetList.isVisible -> showTargets(false)
                    model.backToResults() -> Unit; else -> finish() }
            }
        })
        windowMotion=PickerWindowMotion(this,binding.root,binding.pickerPanel) { updateCarouselStrategy() }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            if(isFinishing || isDestroyed) return@setOnApplyWindowInsetsListener insets
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            if (hadIme && ime == 0 && editing && !searchController.visible) collapseSearch()
            hadIme = ime > 0; resize(ime); insets
        }
        resize(0)
        binding.filters.setOnCheckedStateChangeListener { group, ids ->
            if (!syncingQuery) {
                collapseSearch(); showSource(false)
                model.emojiShortcut(ids.firstOrNull()?.let { group.findViewById<Chip>(it).text.toString() }.orEmpty())
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { model.query.collect { syncQueryViews(it); renderHeader(); renderDock() } }
                launch { source.capabilities.collect { completionCapabilities=it; binding.search.refreshSuggestions() } }
                launch { sourcesModel.state.collect { state ->
                    catalog = state.floatingCatalog
                    sourceGesture.update()
                    sourceAdapter.submitList(sourceRows(catalog))
                    binding.sourceSummary.isVisible = state.error
                    binding.sourceConfigure.isEnabled = state.loaded && !state.saving
                    binding.sourceToggle.isEnabled = state.loaded && !state.saving
                    renderHeader(); renderEmojiShortcuts(); renderEmptySource()
                } }
                launch { model.state.collect { state ->
                    searchController.renderLoading(state)
                    if (renderedSequence != state.sequenceId) {
                        carousel.pause()
                        renderedSequence = state.sequenceId
                        if (state.sequenceId == null) sequenceCarousel.clear()
                        showCarousels(); renderHeader(); resize(imeHeight)
                    }
                    if (!state.loading && model.selection.value?.identityKey?.let { id -> state.items.none { it.identityKey == id } } == true) model.clearSelection()
                    if (state.query == model.query.value)
                        carousel.render(state)
                    updatePlayback()
                    showProgress(busy || state.loading || state.loadingMore)
                    binding.message.isVisible = state.error || (!state.loading && state.items.isEmpty())
                    binding.message.setText(state.errorMessage ?: if (state.error) {
                        if (state.sequenceId != null) R.string.sequence_retry
                        else if (state.items.isEmpty()) R.string.picker_retry else R.string.picker_retry_more
                    } else R.string.floating_no_results)
                    binding.message.isClickable = state.error
                    binding.message.layoutParams = FrameLayout.LayoutParams(-1,
                        if (state.error && state.items.isNotEmpty()) -2 else -1,
                        if (state.error && state.items.isNotEmpty()) Gravity.BOTTOM else Gravity.CENTER)
                    binding.message.minimumHeight = (48 * resources.displayMetrics.density).toInt()
                    binding.message.isFocusable = state.error
                    binding.message.isVisible = binding.message.isVisible && !binding.sourcePanel.isVisible && !binding.targetList.isVisible && !searchController.visible
                    renderDock(); renderEmptySource()
                } }
                launch { model.canBrowseSequence.collect { /* Keep source capability live only while the picker is visible. */ } }
                launch { NativeBridgeRegistry.sessions.collect { renderDock() } }
                launch { NativeBridgeRegistry.statuses.collect { renderDock() } }
                launch { NativeBridgeRegistry.inserting.collect { renderDock() } }
                launch { model.selection.collect {
                    resultsCarousel.adapter.selectedId = it?.identityKey
                    sequenceCarousel.adapter.selectedId = it?.identityKey
                    renderDock()
                } }
                launch { model.copyStatus.collect { renderDock() } }
                launch { model.options.collect { value ->
                    val mappingChanged = options.telegramPackages != value.telegramPackages
                    options = value
                    renderEmojiShortcuts()
                    binding.preferStickers.isChecked = true
                    binding.preferStickers.setText(if (value.preferStickers) R.string.picker_sticker else R.string.picker_media)
                    reserveModeWidth()
                    binding.preferStickers.contentDescription = getString(R.string.picker_delivery_mode,
                        getString(if (value.preferStickers) R.string.picker_sticker else R.string.picker_media),
                        getString(if (value.preferStickers) R.string.picker_media else R.string.picker_sticker))
                    if (mappingChanged || appChoices.isEmpty()) loadTargets()
                    refreshCapability(); renderDock(); renderHeader()
                } }
            }
        }
    }
    private fun readContext() {
        targetPackage = intent.getStringExtra(EXTRA_TARGET); pasteAnchor = intent.getStringExtra(EXTRA_ANCHOR)
        nativeSession = intent.getStringExtra(EXTRA_NATIVE); targetName = null
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent); readContext(); refreshCapability(); renderHeader(); renderDock()
    }
    override fun onResume() { super.onResume(); sourcesModel.refreshExtensions() }
    override fun onStart() {
        super.onStart()
        dockMarquee(true)
        binding.root.post { dockMarquees.refresh() }
        model.pickerVisible(!isFinishing)
        refreshCapability()
        updatePlayback()
    }
    override fun finish() {
        if(::windowMotion.isInitialized) windowMotion.freezeForExit()
        super.finish()
        // Restore on the dismissal request, before exit animation / preview cleanup / onStop.
        if (isFinishing) model.pickerVisible(false)
    }
    override fun onStop() {
        dockMarquee(false)
        // The retained ViewModel keeps one owner during recreation, so the icon never flashes.
        // Backgrounding/covering a picker still releases it through the ordinary lifecycle.
        if (!isChangingConfigurations) model.pickerVisible(false)
        cancelPickerGesture(); recordFocus(); model.rememberBrowsing(); resultsCarousel.pause(); sequenceCarousel.pause()
        super.onStop()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        recordFocus(); model.rememberBrowsing()
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() { sourceGesture.dispose(); searchController.dispose(); resultsCarousel.close(); sequenceCarousel.close(); super.onDestroy() }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        cancelPickerGesture()
        super.onConfigurationChanged(newConfig); metrics = windowManager.maximumWindowMetrics; resize(0)
    }
    private fun recordFocus() = carousel.recordFocus()
    internal fun dockMarquee(active: Boolean) = dockMarquees.setEnabled(active)
    private fun updateMessageVisibility() {
        // Invisible reserves one font-scaled line; only a different UI mode removes the row.
        binding.selectionMessage.visibility = when {
            searchController.visible || compactEditing || compactSequence -> View.GONE
            binding.selectionMessage.text.isEmpty() -> View.INVISIBLE
            else -> View.VISIBLE
        }
        dockMarquees.refresh()
    }
    private fun centerChanged() {
        val mime = carousel.centeredItem?.mimeType
        if (target == MessagingTarget.INSTAGRAM && mime != null && mime != capabilityMime) refreshCapability()
        renderDock()
    }
    private fun withCenteredItem(action: (MediaItem) -> Unit) {
        if (busy) return
        recordFocus()
        val item = carousel.centeredItem ?: return
        model.selectForAction(item)
        collapseSearch(); action(item)
    }
    private fun updatePlayback() {
        val playing = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && !compactEditing &&
            !binding.targetList.isVisible && !binding.sourcePanel.isVisible && !searchController.visible
        resultsCarousel.adapter.playing = playing && renderedSequence == null
        sequenceCarousel.adapter.playing = playing && renderedSequence != null
    }
    private fun showCarousels() {
        renderEmptySource()
        val visible = !searchController.visible && !binding.sourcePanel.isVisible && !binding.targetList.isVisible
        binding.mediaGrid.isVisible = visible && renderedSequence == null
        binding.sequenceGrid.isVisible = visible && renderedSequence != null
    }
    private fun syncQueryViews(query: MediaQuery) {
        syncingQuery = true
        if (binding.search.text?.toString() != query.text) binding.search.setText(query.text)
        for (i in 0 until binding.filters.childCount) {
            val chip = binding.filters.getChildAt(i) as Chip
            chip.isChecked = chip.text.toString() == query.text
        }
        syncingQuery = false
        binding.search.refreshSuggestions()
        searchController.renderQuery()
    }
    private fun expandSearch() {
        sourceGesture.cancel()
        showSource(false); showTargets(false); motion.visible(binding.sourceToggle,false)
        editing = true; motion.visible(binding.targetLabel,false); motion.visible(binding.searchField,true)
        renderHeader(); resize(imeHeight)
        binding.search.requestFocus(); binding.search.selectAll()
        WindowCompat.getInsetsController(window, binding.search).show(WindowInsetsCompat.Type.ime())
    }
    private fun collapseSearch() {
        binding.search.dismissSuggestions()
        if (!editing) return
        searchController.close()
        editing = false; binding.search.clearFocus(); motion.visible(binding.searchField,false); motion.visible(binding.targetLabel,true)
        WindowCompat.getInsetsController(window, binding.root).hide(WindowInsetsCompat.Type.ime()); renderHeader(); resize(imeHeight)
    }
    private fun renderHeader() {
        if (!::binding.isInitialized) return
        val name = targetName ?: when (target) {
            MessagingTarget.WHATSAPP -> "WhatsApp"; MessagingTarget.WHATSAPP_BUSINESS -> "WhatsApp Business"
            MessagingTarget.TELEGRAM -> targetPackage; MessagingTarget.DISCORD -> "Discord"
            MessagingTarget.INSTAGRAM -> "Instagram"; else -> null
        }
        val query = model.query.value.text.trim()
        val pickApp = target == MessagingTarget.OTHER && appChoices.isNotEmpty()
        val heading = name?.let { getString(R.string.picker_target, it) } ?: getString(R.string.picker_clipboard)
        val detail = when {
            model.state.value.sequenceId != null -> getString(R.string.sequence_title)
            query.isNotEmpty() -> getString(R.string.picker_query_label,query)
            model.query.value.randomRequest != null -> getString(R.string.search_random_results)
            else -> null
        }
        binding.targetLabel.text = when {
            detail != null -> getString(R.string.label_with_detail,heading,detail)
            pickApp -> getString(R.string.picker_dropdown_label,heading)
            else -> heading
        }
        binding.targetLabel.contentDescription = binding.targetLabel.text.toString() + if (pickApp) ", ${getString(R.string.picker_choose_target)}" else ""
        val activeFilters = model.query.value.constraints.forSource(searchOptions.state.value.sourceId).count
        binding.searchToggle.isActivated = query.isNotEmpty() || model.query.value.randomRequest != null || (searchController.supported &&
            (activeFilters > 0 || model.query.value.mode != SearchMode.CONTEXT))
        val compactSearch = editing && searchController.controlsAvailable && !binding.searchControls.isVisible && !searchController.visible
        binding.searchToggle.icon = androidx.appcompat.content.res.AppCompatResources.getDrawable(this,
            if (compactSearch) R.drawable.ic_picker_filter else R.drawable.ic_picker_search)
        binding.searchToggle.contentDescription = getString(if (compactSearch) R.string.search_options else R.string.floating_search_hint) + if (query.isNotEmpty()) ": $query" else ""
        binding.sourceToggle.isVisible = !editing
        val label = catalog.selected?.displayName(this) ?: getString(R.string.picker_source_none)
        val density = resources.displayMetrics.density
        val measured=binding.pickerHeader.width
        val headerWidth=if(measured>0) measured else binding.pickerPanel.layoutParams.width-
            binding.pickerContent.paddingLeft-binding.pickerContent.paddingRight
        val maximum=(headerWidth-(96+72+8)*density).toInt().coerceAtLeast((48*density).toInt())
        if(binding.sourceToggle.maxWidth!=maximum) binding.sourceToggle.maxWidth=maximum
        val sourceText="$label ▾"
        if(binding.sourceToggle.text.toString()!=sourceText) binding.sourceToggle.text=sourceText
        binding.sourceToggle.contentDescription = getString(R.string.source_hold_accessibility, label)
        androidx.appcompat.widget.TooltipCompat.setTooltipText(binding.sourceToggle, binding.sourceToggle.contentDescription)
    }
    private fun nativeUnavailableHint(video: Boolean = false, sticker: Boolean = false): String {
        val status = NativeBridgeRegistry.status(targetPackage)
        if (!NativeBridgeRegistry.available(targetPackage)) return getString(R.string.picker_native_inactive)
        if ((video || sticker) && target == MessagingTarget.INSTAGRAM && status != null) {
            val gif = sticker || options.motionDelivery == MotionDelivery.GIF
            val mediaStage = if (sticker) status.gifStage else status.videoStage
            val reason = getString(when {
                status.revision < NativeBridgeRegistry.PROTOCOL_REVISION && status.version.isNotEmpty() -> R.string.picker_instagram_hooks_old
                status.stage == "selection_timeout" -> R.string.picker_instagram_capture_timeout
                gif && status.gifStage=="gif_unavailable" -> if (sticker) R.string.picker_instagram_sticker_handler_unavailable else R.string.picker_instagram_gif_unavailable
                gif && status.gifStage=="session_missing" -> R.string.picker_instagram_thread_unresolved
                gif && status.gifStage=="ready" -> if (sticker) R.string.picker_instagram_sticker_reopen else R.string.picker_instagram_gif_reopen
                mediaStage == "gallery_loading" -> R.string.picker_instagram_gallery_loading
                mediaStage == "gallery_unavailable" -> R.string.picker_instagram_gallery_unavailable
                mediaStage == "thread_unresolved" -> R.string.picker_instagram_thread_unresolved
                mediaStage == "media_restricted" -> R.string.picker_instagram_media_restricted
                mediaStage == "sender_missing" -> R.string.picker_instagram_sender_missing
                mediaStage == "ambiguous_composer" -> R.string.picker_instagram_composer_ambiguous
                mediaStage == "pending_metadata" || status.stage == "pending_metadata" -> R.string.picker_native_metadata_pending
                status.stage == "hooks_unavailable" -> R.string.picker_native_hooks_unavailable
                mediaStage == "ready" -> R.string.picker_instagram_video_reopen
                else -> R.string.picker_native_focus
            })
            val version = status.version.ifEmpty { "—" } + status.build.takeIf { it.isNotEmpty() }?.let { "/$it" }.orEmpty()
            return getString(R.string.picker_instagram_video_diagnostic, reason, version)
        }
        val reason = getString(when (status?.stage) {
            "hooks_unavailable" -> R.string.picker_native_hooks_unavailable
            "pending_metadata" -> R.string.picker_native_metadata_pending
            "unsupported_mime" -> R.string.picker_native_mime_unsupported
            "ready", "unfocused" -> R.string.picker_native_reopen
            else -> R.string.picker_native_focus
        })
        return getString(R.string.picker_native_diagnostic, status?.version.orEmpty().ifEmpty { "—" }, reason)
    }
    private fun nativePasteRendition(item: MediaItem?): ExportRendition? {
        if (item == null) return null
        if (target.isWhatsapp && options.preferStickers && !item.hasMotion &&
            NativeBridgeRegistry.supports(targetPackage, nativeSession, "image/webp.wasticker")) return ExportRendition.STICKER_WEBP
        val mime = nativeMediaMime(item)
        if (target == MessagingTarget.INSTAGRAM && options.preferStickers &&
            !InstagramStickerFormat.isRendition(mime)) return null
        return if ((target.isWhatsapp || target == MessagingTarget.INSTAGRAM || target == MessagingTarget.DISCORD) &&
            NativeBridgeRegistry.supports(targetPackage, nativeSession, mime)) ExportRendition.MEDIA else null
    }
    private fun nativeMediaMime(item: MediaItem): String {
        if (target == MessagingTarget.INSTAGRAM && options.preferStickers &&
            (!item.isVideo || options.motionDelivery == MotionDelivery.GIF))
            return InstagramStickerFormat.RENDITION
        return NativeMediaFormat.mime(item.mimeType,accepts={
            NativeBridgeRegistry.supports(targetPackage,nativeSession,it)
        },route=options.motionDelivery,motion=item.hasMotion,target=target)
    }
    private fun deliveryItem(item: MediaItem) = item.copy(mimeType=
        DeliveryPolicy.mediaMime(item.mimeType,target,item.hasMotion,options.motionDelivery))
    private fun telegramStickerFallback(item: MediaItem) = target == MessagingTarget.TELEGRAM &&
        options.preferStickers && !item.hasMotion && !binding.pasteAction.isEnabled && canShareSticker
    private fun renderDock() {
        if (!::binding.isInitialized) return
        val item = carousel.centeredItem
        val title = item?.title ?: getString(R.string.picker_choose)
        val status = if (item == null || model.selection.value?.identityKey != item.identityKey || model.copyStatus.value == R.string.picker_choose)
            "" else getString(model.copyStatus.value)
        dockMarquees.text(binding.selectionTitle, title)
        binding.selectionTitle.contentDescription = title
        binding.copyAction.isEnabled = item != null && !busy
        val nativeRendition = nativePasteRendition(item)
        val nativePaste = nativeRendition != null
        val nativePhoto = nativePaste && target == MessagingTarget.INSTAGRAM && item?.hasMotion == false
        binding.pasteAction.isEnabled = !busy && targetPackage !in NativeBridgeRegistry.inserting.value && (nativePaste || item != null &&
            !(target == MessagingTarget.INSTAGRAM && options.preferStickers) &&
            DeliveryPolicy.supportsPaste(deliveryItem(item), target) && target != MessagingTarget.OTHER &&
            FloatingSession.active.value && options.pasteAssistance && (options.forcePasteAssistance || pasteAnchor != null) &&
            (options.forcePasteAssistance || PasteAssistService.connected()))
        val native = NativeBridgeRegistry.supports(targetPackage, nativeSession, "image/webp.wasticker")
        val gifChoice = item?.hasMotion == true
        binding.stickerAction.isCheckable = true
        binding.stickerAction.bindCheckedAction(enabled=!busy && gifChoice,
            checked=gifChoice && options.motionDelivery == MotionDelivery.GIF)
        if(dockLayoutMode!=2) binding.stickerAction.setText(R.string.picker_as_gif)
        binding.mediaAction.isEnabled = item != null && !busy && (nativePaste || target != MessagingTarget.INSTAGRAM || canAttachInstagram)
        val mediaLabel = getString(if(item != null && telegramStickerFallback(item)) R.string.picker_sticker else when (target) {
            MessagingTarget.DISCORD -> R.string.picker_attach
            MessagingTarget.INSTAGRAM -> R.string.picker_instagram_dm
            else -> R.string.picker_media
        })
        if (dockLayoutMode!=2 && binding.mediaAction.text.toString() != mediaLabel) binding.mediaAction.text = mediaLabel
        val hint = when {
            targetPackage in NativeBridgeRegistry.inserting.value -> getString(R.string.picker_native_in_progress)
            nativePaste && target == MessagingTarget.INSTAGRAM &&
                InstagramStickerFormat.isRendition(nativeMediaMime(item!!)) -> getString(R.string.picker_instagram_native_sticker_hint)
            target == MessagingTarget.INSTAGRAM && item != null && !options.preferStickers &&
                (item.mimeType == "image/gif" || item.isVideo && options.motionDelivery == MotionDelivery.GIF) -> getString(R.string.picker_instagram_select_sticker)
            target == MessagingTarget.INSTAGRAM && options.preferStickers && item?.isVideo == true &&
                options.motionDelivery != MotionDelivery.GIF -> getString(R.string.picker_instagram_enable_gif)
            target == MessagingTarget.INSTAGRAM && options.preferStickers && item?.hasMotion == false -> nativeUnavailableHint(sticker = true)
            nativePaste && target == MessagingTarget.INSTAGRAM && item?.mimeType == "image/gif" -> getString(R.string.picker_instagram_native_gif_hint)
            nativePaste && target == MessagingTarget.INSTAGRAM && item?.isVideo == true -> getString(
                if(nativeMediaMime(item)=="image/gif") R.string.picker_instagram_video_gif_hint else R.string.picker_instagram_native_video_hint)
            nativePhoto -> getString(R.string.picker_instagram_native_hint)
            gifChoice && options.motionDelivery == MotionDelivery.GIF && target != MessagingTarget.INSTAGRAM &&
                binding.pasteAction.isEnabled -> getString(R.string.picker_as_gif_description)
            target.isWhatsapp && item?.animated == true && !item.isVideo && item.mimeType != "image/gif" ->
                getString(R.string.picker_whatsapp_animation_hint)
            target.isWhatsapp && nativeRendition == ExportRendition.STICKER_WEBP -> getString(R.string.picker_whatsapp_native_paste_hint)
            nativePaste && target == MessagingTarget.DISCORD -> getString(R.string.picker_discord_native_hint)
            nativePaste -> getString(R.string.picker_native_image_hint)
            target == MessagingTarget.INSTAGRAM && item?.isVideo == true && NativeBridgeRegistry.available(targetPackage) -> nativeUnavailableHint(video = true)
            target == MessagingTarget.INSTAGRAM && item?.animated == true && NativeBridgeRegistry.available(targetPackage) -> getString(R.string.picker_instagram_motion_hint)
            target == MessagingTarget.INSTAGRAM && !canAttachInstagram -> getString(R.string.picker_instagram_unavailable)
            target == MessagingTarget.INSTAGRAM && NativeBridgeRegistry.available(targetPackage) -> nativeUnavailableHint()
            target == MessagingTarget.INSTAGRAM -> getString(R.string.picker_instagram_hint)
            target == MessagingTarget.DISCORD && item?.isVideo == true && options.motionDelivery != MotionDelivery.GIF -> getString(R.string.picker_discord_motion_hint)
            target == MessagingTarget.DISCORD && !binding.pasteAction.isEnabled && NativeBridgeRegistry.available(targetPackage) -> nativeUnavailableHint()
            target == MessagingTarget.DISCORD && !binding.pasteAction.isEnabled -> getString(R.string.picker_discord_paste_inactive)
            target == MessagingTarget.DISCORD -> getString(R.string.picker_discord_hint)
            item?.isVideo == true && options.motionDelivery != MotionDelivery.GIF -> getString(R.string.picker_video_hint)
            item?.animated == true -> getString(R.string.picker_gif_hint)
            target.isWhatsapp && !native -> nativeUnavailableHint()
            target == MessagingTarget.TELEGRAM && !canShareSticker -> getString(R.string.floating_app_unavailable)
            !binding.pasteAction.isEnabled -> getString(R.string.picker_assist_hint)
            else -> ""
        }
        val message = when {
            status.isEmpty() -> hint
            hint.isEmpty() -> status
            else -> getString(R.string.picker_dock_message, status, hint)
        }
        dockMarquees.text(binding.selectionMessage, message)
        binding.selectionMessage.contentDescription = message
        updateMessageVisibility()
        if (target != MessagingTarget.OTHER && binding.targetList.isVisible) showTargets(false)
        updateActionAccessibility()
    }
    private fun updateActionAccessibility() {
        val destination = targetName?.let { ": $it" }.orEmpty()
        binding.pasteAction.contentDescription = getString(if (target == MessagingTarget.INSTAGRAM)
            R.string.picker_instagram_paste_description else R.string.picker_paste_description) + destination
        binding.stickerAction.contentDescription = getString(R.string.picker_as_gif_description)
        val nativeMedia = nativePasteRendition(carousel.centeredItem) != null
        binding.mediaAction.contentDescription = getString(when {
            nativeMedia && target == MessagingTarget.INSTAGRAM -> R.string.picker_instagram_native_dm_description
            nativeMedia && target == MessagingTarget.DISCORD -> R.string.picker_discord_native_attach_description
            target == MessagingTarget.DISCORD -> R.string.picker_discord_attach_description
            target == MessagingTarget.INSTAGRAM -> R.string.picker_instagram_dm_description
            else -> R.string.picker_share_media_description
        }) + destination
    }
    private fun reserveModeWidth() {
        val chip = binding.preferStickers
        if (modeChipWidth == 0) {
            val current = chip.text
            val longest = listOf(getString(R.string.picker_sticker), getString(R.string.picker_media))
                .maxBy { chip.paint.measureText(it) }
            // Measure once using the drawable's own typography/checked-icon metrics, before drawing.
            chip.text = longest
            modeChipWidth = kotlin.math.ceil((chip.chipDrawable?.intrinsicWidth ?: 0) +
                4 * resources.displayMetrics.density).toInt()
            chip.text = current
        }
        chip.minWidth = modeChipWidth
    }
    private fun showTargets(show: Boolean) {
        if (show) { sourceGesture.cancel(); searchController.close(); motion.visible(binding.sourcePanel,false) }
        motion.visible(binding.targetList,show); showCarousels()
        updatePlayback()
        if (show) binding.message.isVisible = false
    }
    private fun showSource(show: Boolean) {
        if (show) { sourceGesture.cancel(); searchController.close(); motion.visible(binding.targetList,false) }
        motion.visible(binding.sourcePanel,show); showCarousels()
        updatePlayback()
        binding.message.isVisible = catalog.selected!=null && !show && !binding.targetList.isVisible && !searchController.visible &&
            (model.state.value.error || (!model.state.value.loading && model.state.value.items.isEmpty()))
    }
    private fun renderEmojiShortcuts() {
        val values=if(options.showEmojiShortcuts) EmojiShortcuts.parse(options.emojiShortcuts) else emptyList()
        val current=(0 until binding.filters.childCount).map { (binding.filters.getChildAt(it) as Chip).text.toString() }
        syncingQuery=true
        if(current!=values) {
            binding.filters.removeAllViews()
            values.forEach { value -> binding.filters.addView(Chip(this).apply {
                id=View.generateViewId(); text=value; isCheckable=true
                checkedIcon=androidx.appcompat.content.res.AppCompatResources.getDrawable(context,R.drawable.ic_picker_check)
                checkedIconTint=textColors
            }) }
        }
        for(index in 0 until binding.filters.childCount) (binding.filters.getChildAt(index) as Chip).isChecked=model.query.value.text==values[index]
        binding.filterRow.isVisible=values.isNotEmpty() && catalog.selected!=null && !searchController.visible && !binding.sourcePanel.isVisible && !binding.targetList.isVisible && model.currentSequenceId==null
        syncingQuery=false
    }
    private fun renderEmptySource() {
        val empty = sourcesModel.state.value.loaded && catalog.selected == null
        val configured = sourcesModel.state.value.catalog.profiles.isNotEmpty()
        binding.noSourceTitle.setText(if (configured) R.string.source_floating_empty_title else R.string.source_empty_title)
        binding.noSourceMessage.setText(if (configured) R.string.source_floating_empty_message else R.string.source_empty_message)
        binding.addFirstSource.setText(if (configured) R.string.source_manage else R.string.source_add)
        binding.noSource.isVisible = empty && !binding.sourcePanel.isVisible && !binding.targetList.isVisible && !searchController.visible
        if(empty) { binding.message.isVisible=false; showProgress(false) }
    }
    private fun sourceGestureChoices(): List<SourceGestureChoice> {
        val state = sourcesModel.state.value
        if (!state.loaded || state.saving) return emptyList()
        return catalog.profiles.map { SourceGestureChoice(it.id, it.displayName(this)) }
    }
    private fun cancelPickerGesture(): Boolean {
        val search = searchController.cancelGesture()
        val sources = if (::sourceGesture.isInitialized) sourceGesture.cancel() else false
        return search || sources
    }
    private fun loadTargets() {
        lifecycleScope.launch {
            appChoices = apps.load(options.telegramPackages).filter { it.installed && AppFamilyResolver.resolve(it.packageName, options.telegramPackages) != MessagingTarget.OTHER }
            targetName = appChoices.firstOrNull { it.packageName == targetPackage }?.label
            binding.targetList.adapter = AppChoiceAdapter(appChoices) { app ->
                targetPackage = app.packageName; targetName = app.label; pasteAnchor = null; nativeSession = null
                intent.putExtra(EXTRA_TARGET, targetPackage).removeExtra(EXTRA_ANCHOR)
                intent.removeExtra(EXTRA_NATIVE)
                showTargets(false); refreshCapability(); renderHeader(); renderDock()
            }
            renderHeader(); renderDock()
        }
    }
    private fun refreshCapability() {
        capabilityJob?.cancel(); canShareSticker = false
        val pkg = targetPackage ?: run { canAttachInstagram = false; return }
        val instagram = target == MessagingTarget.INSTAGRAM
        if (!instagram) canAttachInstagram = false
        val mime = carousel.centeredItem?.mimeType ?: "image/jpeg"
        capabilityMime = mime
        capabilityJob = lifecycleScope.launch {
            if (instagram) {
                val supported = withContext(dispatchers.io) { InstagramDelivery.receiver(packageManager, mime) != null ||
                    mime == "video/webm" && InstagramDelivery.receiver(packageManager, "video/mp4") != null }
                if (targetPackage == pkg) { canAttachInstagram = supported; renderDock() }
                return@launch
            }
            val supported = withContext(dispatchers.io) { packageManager.resolveActivity(
                Intent(Intent.ACTION_SEND).setType(TelegramDelivery.DOCUMENT_MIME).setPackage(pkg), android.content.pm.PackageManager.MATCH_DEFAULT_ONLY) != null }
            if (targetPackage == pkg) { canShareSticker = supported; renderDock() }
        }
    }
    private fun updateCarouselStrategy() {
        val density=resources.displayMetrics.density
        val params=binding.pickerPanel.layoutParams
        carousel.useFullScreen(editing || imeHeight>0 || params.height<360*density || resources.configuration.fontScale>=1.3f)
    }
    private fun resize(imeHeight: Int) {
        if(isFinishing || isDestroyed) return
        this.imeHeight = imeHeight
        val searchPanel = searchController.visible
        val bars = metrics.windowInsets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
        val density = resources.displayMetrics.density
        val rawAvailable = maxOf(1, metrics.bounds.height() - bars.top - maxOf(bars.bottom, imeHeight))
        val available = maxOf(1, rawAvailable - (24 * density).toInt())
        val largeText = resources.configuration.fontScale >= 1.3f
        val shortViewport = available < 360 * density
        compactSequence = model.state.value.sequenceId != null && shortViewport && largeText
        val maxWidth = if (shortViewport && largeText) 640 else 400
        val width = minOf((maxWidth * density).toInt(), metrics.bounds.width() - (24 * density).toInt())
        val tight = !searchPanel && imeHeight > 0 && available < 180 * density
        val height = minOf((520 * density).toInt(), if (tight) rawAvailable else available)
        compactEditing = !searchPanel && imeHeight > 0 && available < 300 * density
        binding.pickerHeader.isVisible = !searchPanel
        binding.searchControls.isVisible = editing && searchController.controlsAvailable && !searchPanel && !tight
        binding.dockSurface.isVisible = !searchPanel
        searchController.adapt(imeHeight, available / density)
        binding.filterRow.isVisible = options.showEmojiShortcuts && binding.filters.childCount>0 && catalog.selected!=null && model.state.value.sequenceId == null && !searchPanel && !compactEditing && height >= 320 * density && !(largeText && (shortViewport || imeHeight > 0))
        binding.sequenceBack.isVisible = model.state.value.sequenceId != null && !searchPanel && !binding.sourcePanel.isVisible && !binding.targetList.isVisible
        binding.selectionRow.isVisible = !searchPanel && !compactEditing && !compactSequence
        binding.carouselArea.isVisible = searchPanel || !compactEditing
        updatePlayback()
        updateMessageVisibility()
        val twoRows = largeText && width < 560 * density && !tight
        val mode = if (tight) 2 else if (twoRows) 1 else 0
        if (mode != dockLayoutMode) {
            dockLayoutMode = mode
            binding.pickerContent.orientation = if (tight) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            val padding = ((if (tight) 0 else 12) * density).toInt()
            binding.pickerContent.setPadding(padding, padding, padding, padding)
            binding.pickerContent.gravity = if (tight) Gravity.CENTER_VERTICAL else Gravity.TOP
            binding.pickerPanel.radius = (if (tight) 16 else 28) * density
            binding.pickerHeader.layoutParams = LinearLayout.LayoutParams(if (tight) 0 else -1, if (tight) -1 else -2, if (tight) 1f else 0f)
            binding.dockSurface.layoutParams = LinearLayout.LayoutParams(if (tight) (192 * density).toInt() else -1, if (tight) -1 else -2)
            binding.actionDock.orientation = if (twoRows) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            binding.actionDock.gravity = Gravity.CENTER_VERTICAL
            for (i in 0 until binding.actionDock.childCount) binding.actionDock.getChildAt(i).layoutParams =
                LinearLayout.LayoutParams(if (twoRows) -1 else 0, -2, if (twoRows) 0f else 1f)
            binding.searchField.isHintEnabled = !tight
            binding.search.setPadding(binding.search.paddingLeft, ((if (tight) 4 else 16) * density).toInt(),
                binding.search.paddingRight, ((if (tight) 4 else 16) * density).toInt())
            val buttons = listOf(binding.copyAction, binding.pasteAction, binding.stickerAction, binding.mediaAction)
            val labels = listOf(R.string.picker_copy, R.string.picker_paste, R.string.picker_as_gif, R.string.picker_media)
            val icons = listOf(R.drawable.ic_picker_copy, R.drawable.ic_picker_paste, R.drawable.ic_picker_gif, R.drawable.ic_picker_media)
            buttons.forEachIndexed { index, button ->
                button.text = if (tight) "" else getString(labels[index])
                button.icon = if (tight) androidx.appcompat.content.res.AppCompatResources.getDrawable(this, icons[index]) else null
                button.iconPadding = 0; button.contentDescription = getString(labels[index])
                androidx.appcompat.widget.TooltipCompat.setTooltipText(button, if (tight) getString(labels[index]) else null)
            }
        }
        binding.dockDivider.isVisible = !searchPanel && !tight
        showProgress(busy || model.state.value.loading || model.state.value.loadingMore)
        val y = bars.top + if (tight) 0 else (12 * density).toInt() + (available-height)/2
        val params = binding.pickerPanel.layoutParams as FrameLayout.LayoutParams
        if (params.width != width || params.height != height || params.topMargin != y) binding.pickerPanel.layoutParams = params.apply {
            this.width = width; this.height = height; gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; topMargin = y
        }
        if(!::windowMotion.isInitialized || !windowMotion.animating) updateCarouselStrategy()
        updateActionAccessibility()
    }
    private fun showProgress(show: Boolean) {
        binding.progress.visibility=when {
            dockLayoutMode==2 -> View.GONE
            show -> View.VISIBLE
            else -> View.INVISIBLE
        }
    }
    private fun dispatch(action: suspend () -> Unit) {
        if (busy) return
        busy = true; showProgress(true); renderDock()
        lifecycleScope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: android.content.ActivityNotFoundException) { inlineFailure(R.string.floating_app_unavailable) }
            catch (error: Exception) { inlineFailure((error as? MediaExportException)?.messageRes ?: R.string.floating_failure) }
            finally { busy = false; showProgress(model.state.value.loading); renderDock() }
        }
    }
    private fun inlineFailure(message: Int) { model.copyStatus.value = message }
    private fun rootPaste(pkg: String, event: UsageEvent) {
        val context = applicationContext
        deliveryScope.launch {
            val pasted = withContext(dispatchers.io) { RootPaste.paste(context, pkg) }
            usage.record(event.copy(outcome = if (pasted) UsageOutcome.ACCEPTED else UsageOutcome.FAILED))
            if (!pasted) Toast.makeText(context, R.string.floating_paste_unavailable, Toast.LENGTH_SHORT).show()
        }
    }
    private suspend fun share(item: MediaItem, rendition: ExportRendition) {
        val receivingPackage = targetPackage
        val receivingTarget = target
        val instagramGifFallback=receivingTarget==MessagingTarget.INSTAGRAM &&
            (nativeMediaMime(item) == "image/gif" || InstagramStickerFormat.isRendition(nativeMediaMime(item)))
        if (rendition == ExportRendition.MEDIA && receivingTarget in setOf(MessagingTarget.INSTAGRAM, MessagingTarget.DISCORD) &&
            !instagramGifFallback && nativePasteRendition(item) != null) {
            nativeInsert(item, ExportRendition.MEDIA,UsageAction.SHARE)
            return
        }
        var mime=DeliveryPolicy.mediaMime(item.mimeType,receivingTarget,item.hasMotion)
        if (rendition==ExportRendition.MEDIA && mime=="video/webm" && receivingPackage != null && receivingTarget != MessagingTarget.OTHER) {
            mime = withContext(dispatchers.io) {
                VideoCompatibility.mime(mime) { candidate ->
                    if (receivingTarget == MessagingTarget.INSTAGRAM) InstagramDelivery.receiver(packageManager, candidate) != null
                    else packageManager.resolveActivity(Intent(Intent.ACTION_SEND).setType(candidate).setPackage(receivingPackage),
                        android.content.pm.PackageManager.MATCH_DEFAULT_ONLY) != null
                }
            }
        }
        var media = if(rendition==ExportRendition.MEDIA) exports.compatible(item,mime) { GifConversionDialog.confirm(this,it) }
            else exports.prepare(item,rendition,DeliveryPolicy.stickerRequirements(receivingTarget,options.fitTelegramStickers))
        if(rendition==ExportRendition.MEDIA) media=limitAttachment(item,media)
        if (receivingTarget == MessagingTarget.INSTAGRAM) {
            val receiver = withContext(dispatchers.io) { InstagramDelivery.receiver(packageManager, media.mimeType) }
            if (receiver == null) {
                canAttachInstagram = false; renderDock(); inlineFailure(R.string.picker_instagram_unavailable)
                return
            }
            startActivity(InstagramDelivery.intent(media, receiver, item.title))
            usage.record(mediaUsage(UsageAction.SHARE,UsageSurface.PICKER,item,receivingTarget.usageTarget(),UsageRoute.ATTACHMENT))
            finish(); return
        }
        if (receivingTarget == MessagingTarget.TELEGRAM && rendition == ExportRendition.STICKER_WEBP) {
            startActivity(TelegramDelivery.stickerIntent(media, requireNotNull(receivingPackage), item.title))
            usage.record(mediaUsage(UsageAction.STICKER,UsageSurface.PICKER,item,receivingTarget.usageTarget(),UsageRoute.ATTACHMENT))
            finish(); return
        }
        val send = MediaDelivery.intent(media, receivingPackage.takeIf { receivingTarget != MessagingTarget.OTHER }, item.title)
        startActivity(if (send.`package` == null) Intent.createChooser(send, getString(R.string.floating_share)) else send)
        usage.record(mediaUsage(UsageAction.SHARE,UsageSurface.PICKER,item,receivingTarget.usageTarget(),UsageRoute.ATTACHMENT))
        finish()
    }
    private suspend fun nativeInsert(item: MediaItem, rendition: ExportRendition = ExportRendition.STICKER_WEBP, action: UsageAction = UsageAction.PASTE) {
        val pkg = targetPackage ?: return; val session = nativeSession ?: return
        var mime = if (rendition == ExportRendition.STICKER_WEBP) "image/webp.wasticker" else nativeMediaMime(item)
        if (!NativeBridgeRegistry.supports(pkg, session, mime)) { inlineFailure(R.string.floating_native_rejected); return }
        val instagram = target == MessagingTarget.INSTAGRAM
        val discord = target == MessagingTarget.DISCORD
        var media = when {
            instagram && InstagramStickerFormat.isRendition(mime) -> exports.nativeStickerInput(item)
            rendition==ExportRendition.MEDIA -> exports.compatible(item,mime) { GifConversionDialog.confirm(this,it) }
            else -> exports.prepare(item,rendition,DeliveryPolicy.stickerRequirements(target,options.fitTelegramStickers))
        }
        if(rendition==ExportRendition.MEDIA) {
            media=limitAttachment(item,media)
            if (!InstagramStickerFormat.isRendition(mime)) mime=media.mimeType
            if(!NativeBridgeRegistry.supports(pkg,session,mime)) { inlineFailure(R.string.floating_native_rejected); return }
        }
        val context = applicationContext
        val event=mediaUsage(action,UsageSurface.PICKER,item,target.usageTarget(),UsageRoute.NATIVE)
        val analytics=usage
        // Explicit handoff must outlive this activity while the original host regains focus.
        deliveryScope.launch {
            val sticker = instagram && InstagramStickerFormat.isRendition(mime)
            if(sticker) Toast.makeText(context,R.string.picker_instagram_sticker_queued,Toast.LENGTH_LONG).show()
            val outcome = NativeBridgeRegistry.insert(context, pkg, media.uri, mime, session)
            analytics.record(event.copy(outcome=when(outcome) {
                NativeInsertResult.ACCEPTED -> UsageOutcome.ACCEPTED
                NativeInsertResult.REJECTED,
                NativeInsertResult.PREPARATION_FAILED -> UsageOutcome.FAILED
                NativeInsertResult.UNKNOWN -> UsageOutcome.UNCERTAIN
            }))
            // The native host already displayed preparation details; keep that feedback.
            if(outcome==NativeInsertResult.PREPARATION_FAILED ||
                sticker && outcome==NativeInsertResult.ACCEPTED) return@launch
            if(discord && outcome==NativeInsertResult.REJECTED) {
                nativeRejectedFallback(pkg,item,action)
                return@launch
            }
            Toast.makeText(context, when {
                outcome == NativeInsertResult.UNKNOWN -> R.string.picker_native_uncertain
                outcome == NativeInsertResult.REJECTED -> R.string.floating_native_rejected
                instagram && InstagramStickerFormat.isRendition(mime) -> R.string.picker_instagram_sticker_queued
                instagram && mime == "image/gif" -> R.string.picker_instagram_native_gif_accepted
                instagram && item.isVideo -> R.string.picker_instagram_native_video_accepted
                instagram -> R.string.picker_instagram_native_accepted
                discord -> R.string.picker_discord_native_accepted
                rendition == ExportRendition.STICKER_WEBP -> R.string.floating_native_accepted
                else -> R.string.picker_native_media_accepted
            }, Toast.LENGTH_LONG).show()
        }
        finish()
    }
    /** A definitive native rejection dispatched nothing, so the explicit Paste may continue
     *  through the already prepared clipboard editor (or Root Paste when opted in). UNKNOWN
     *  never reaches here: an uncertain host operation is never repeated. */
    private suspend fun nativeRejectedFallback(pkg: String, item: MediaItem, action: UsageAction) {
        val context = applicationContext
        val clip = withContext(dispatchers.main) {
            context.getSystemService(ClipboardManager::class.java)?.primaryClip
        }
        if (clip == null || clip.itemCount == 0 || clip.description.getMimeType(0).startsWith("text/")) {
            withContext(dispatchers.main) { inlineFailure(R.string.floating_native_rejected) }
            return
        }
        val event = mediaUsage(action, UsageSurface.PICKER, item, target.usageTarget(), UsageRoute.ACCESSIBILITY)
        val token = PasteAssistService.prepareTarget()?.takeIf { it.packageName == pkg }?.token
        if (token != null && PasteAssistService.requestPaste(token, pkg, event)) return
        if (options.forcePasteAssistance) {
            val pasted = withContext(dispatchers.io) { RootPaste.paste(context, pkg) }
            usage.record(event.copy(outcome = if (pasted) UsageOutcome.ACCEPTED else UsageOutcome.FAILED))
            if (!pasted) Toast.makeText(context, R.string.floating_paste_unavailable, Toast.LENGTH_SHORT).show()
        } else usage.record(event.copy(outcome = UsageOutcome.FAILED))
    }
    private suspend fun limitAttachment(item: MediaItem, media: ExportedMedia): ExportedMedia {
        val maximum=AttachmentSizePolicy.warningLimit(target) ?: return media
        val bytes=withContext(dispatchers.io) { media.file.length() }
        if(bytes<=maximum) return media
        return when(AttachmentLimitDialog.choose(this,bytes,AttachmentSizePolicy.canReduce(media.mimeType,item.hasMotion))) {
            false -> media
            true -> exports.smaller(item,media,maximum)
            null -> throw CancellationException("Attachment delivery cancelled")
        }
    }
    companion object {
        private const val EXTRA_TARGET = "target_package"
        private const val EXTRA_ANCHOR = "paste_anchor"
        private const val EXTRA_NATIVE = "native_session"
        private val deliveryScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        fun intent(context: Context, packageName: String?, anchor: String?, nativeSession: String? = null) =
            Intent(context, PickerActivity::class.java).putExtra(EXTRA_TARGET, packageName).putExtra(EXTRA_ANCHOR, anchor).putExtra(EXTRA_NATIVE, nativeSession)
    }
}

/** MDC ignores setChecked while disabled. Bind the logical state atomically on Main. */
internal fun com.google.android.material.button.MaterialButton.bindCheckedAction(enabled: Boolean,checked: Boolean) {
    if(!isEnabled && isChecked!=checked) isEnabled=true
    isChecked=checked
    isEnabled=enabled
}

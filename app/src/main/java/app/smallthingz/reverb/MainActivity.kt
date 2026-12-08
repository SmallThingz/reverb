package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.deliverFeedbackEvent
import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.NativeAboutScreen

import app.smallthingz.nativecomponents.reverb.NativeScreenResultHost
import app.smallthingz.nativecomponents.reverb.closePreservingPrimaryFailure
import app.smallthingz.nativecomponents.reverb.NativeLibraryDetailBack
import app.smallthingz.nativecomponents.reverb.NativeLibraryRenameMount
import app.smallthingz.nativecomponents.reverb.NativeLibraryRevealPlacement
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeBack
import app.smallthingz.nativecomponents.reverb.NativeOnboardingBack
import app.smallthingz.nativecomponents.reverb.NativeWindowInsetsFrame

import app.smallthingz.nativecomponents.reverb.EntryPolicy.restoreRoutes
import app.smallthingz.nativecomponents.reverb.ReverbEntryWindow
import app.smallthingz.nativecomponents.reverb.FeedbackTimeout
import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.android.awaitFrame

class MainActivity : ReverbEntryWindow() {
    private lateinit var motion: NativeScreenMotion
    private lateinit var root: FrameLayout
    private lateinit var insetHost: NativeWindowInsetsFrame
    private var rangeGeometryRoot: FrameLayout? = null
    private val blobBinding by lazy { NativeBlobBinding(this) { rangeGeometryRoot } }
    private val incidentHistory by lazy(LazyThreadSafetyMode.NONE) { NativeIncidentHistory(this) }
    private lateinit var renderer: NativeReverbWindow
    private var onboardingBack: NativeOnboardingBack? = null
    private var homeRangeBack: NativeHomeRangeBack? = null
    private var libraryDetailBack: NativeLibraryDetailBack<NativeLibraryDetailBackTarget>? = null
    private var librarySelectionBack: NativeLibraryDetailBack<NativeLibrarySelectionBackTarget>? = null
    private enum class BackTarget { ONBOARDING, HOME_RANGE, LIBRARY_SELECTION, LIBRARY_DETAIL, PANEL }
    private var backContextRevision = 0L
    private var trackedPanel: NativeScreen<NativePage>? = null
    private lateinit var routes: NativeRouteStack
    private lateinit var theme: ThemePresentationOwner
    private val owners = mutableMapOf<String, NativeScreen<NativePage>>()
    private var coveredHomeRange: NativeHomeScreen? = null
    private val feedbackVisible = MutableStateFlow(false)
    private val displayNightObserver get() = (application as ReverbApplication).displayNightObserver
    private var pendingState = Bundle()
    private var started = false
    private var closed = false
    private var refreshPending = false
    private var dark: Boolean? = null
    private var presented: NativePage? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val renderFrame = Runnable {
        refreshPending = false
        if (started && !closed) {
            val screen = owner()
            refreshPanelBackEligibility(screen)
            val page = screen.page()
            if (page != presented) {
                renderer.present(routes.current, page)
                presented = page
                onboardingBack?.refresh()
                homeRangeBack?.refresh()
                libraryDetailBack?.refresh()
                librarySelectionBack?.refresh()
                motion.presented()
            }
            updateFeedbackVisibility()
        }
    }
    private lateinit var resultHost: NativeScreenResultHost

    private fun screenHost(route: String): NativeScreenHost = object : NativeScreenHost {
        private val caller = resultHost.caller(route)
        override val activity: ComponentActivity get() = this@MainActivity
        override val effectiveDark: Boolean get() = theme.mode.nativeIsDark(systemDark())
        private val destination = route
        override val isCurrentRoute: Boolean get() = routes.current == destination && !closed
        override fun navigate(route: String) {
            if (routes.current == destination && !closed) changeRoute { routes.navigate(route) }
        }
        override fun openBufferSettings(slot: ReverbService.BufferSlot) {
            if (!isCurrentRoute || destination != "home" || resultHost.caller(destination) !== caller) return
            changeRoute {
                if (!routes.navigate("settings")) return@changeRoute false
                val state = NativeSettingsScreen.readingPositionState(pendingState.getBundle("settings")) ?: Bundle()
                state.putInt("buffer_target", slot.storageCode.toInt())
                pendingState.putBundle("settings", state)
                true
            }
        }
        override fun closeAfterSettingsAction() {
            if (isCurrentRoute && destination == "settings" && resultHost.caller(destination) === caller) {
                changeRoute(change = routes::back)
            }
        }
        override fun viewportPosition(rows: List<String>) = renderer.viewportPosition(destination, rows)
        override fun restoreViewport(rows: List<String>, index: Int, offset: Int) {
            if (routes.current == destination) renderer.restoreViewport(destination, rows, index, offset) {
                !closed && routes.current == destination && resultHost.caller(destination) === caller
            }
        }
        override fun restoreLibraryReveal(rows: List<String>, index: Int, placement: NativeLibraryRevealPlacement) {
            if (!isCurrentRoute || resultHost.caller(destination) !== caller) {
                placement.finish()
                return
            }
            renderer.restoreViewport(destination, rows, index, 0, reveal = placement) {
                !closed && routes.current == destination && resultHost.caller(destination) === caller
            }
        }
        override fun invalidate() {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                mainHandler.post { invalidate() }
            } else if (routes.current == destination && !closed) {
                // A child can acquire and release Back again before the next display frame.
                owners[destination]?.let(::refreshPanelBackEligibility)
                requestRender()
            } else if (destination == "home" && !closed) {
                val covered = coveredHomeRange ?: return
                if (covered.coveredRangePreviewPage() == null) {
                    renderer.clearCoveredHomeRangePreview()
                    motion.retireCoveredHome()
                    if (started && routes.current == "library" && presented == null) {
                        root.removeCallbacks(renderFrame)
                        renderFrame.run()
                    }
                }
            }
        }
        override fun launchPicker(code: Int, intent: Intent) =
            resultHost.launchPicker(caller, code, intent)
        override fun requestPermissions(code: Int, names: Array<String>) =
            resultHost.requestPermissions(caller, code, names)
        override fun previewTheme(mode: AppThemeMode?) {
            theme.preview(mode, processCommittedTheme.state.value)
            publishTheme()
        }
    }
    private var deletionConsentToken: String? = null
    private var deletionConsentLauncher: ActivityResultLauncher<IntentSenderRequest>? = null
    private var playbackRequest: RecordingPlaybackRequest? = null
    private var hiddenLibraryRefresh: Job? = null

    override fun resolveLaunchTheme(): Int {
        theme = ThemePresentationOwner(getConfiguredThemeMode(this))
        theme.observeCommitted(processCommittedTheme.state.value)
        return if (theme.mode.nativeIsDark(systemDark())) R.style.Theme_Reverb_Dark else R.style.Theme_Reverb_Light
    }

    override fun mountRecorderWindow(savedInstanceState: Bundle?) {
        insetHost = NativeWindowInsetsFrame(this)
        motion = NativeScreenMotion(
            this, R.drawable.reverb_icon_arrow_back, R.drawable.reverb_icon_warning, R.string.back,
        ) { reverbButtonPresentation }
        root = motion.content
        insetHost.addView(motion, FrameLayout.LayoutParams(-1, -1))
        pendingState = migratedNativeScreenStates(savedStateRegistry, savedInstanceState) ?: Bundle()
        routes = restoreRoutes(
            onboardingPendingForUi(processOnboardingFinish.state.value) { isOnboardingPending(this) },
            savedInstanceState, pendingState,
        )
        pendingState.remove(NATIVE_ROUTES)
        resultHost = NativeScreenResultHost(activityResultRegistry, routes,
            savedInstanceState?.getStringArrayList(STATE_REQUESTS), ::owner)
        val feedbackHost = FrameLayout(this)
        renderer = NativeReverbWindow(this, root, blobBinding, feedbackHost = feedbackHost,
            admitsLibraryBodyDismiss = ::admitsLibraryBodyDismiss, didDismissLibrary = ::dismissLibraryFromBody,
            admitsIncidentOccurrenceMenu = {
                (owners["incidents"] as? NativeIncidentsScreen)?.admitsOccurrenceMenu == true
            },
            onRenameEditorSubmit = ::dispatchNativeRenameEditorSubmit,
        ) { id, value ->
            dispatchNativeAction(id, value)
        }
        motion.admitsHomeOrigin = ::canRevealHomePanel
        motion.admitsHome = { _, _ -> canRevealHomePanel() }
        motion.trackingHomeSwipe = { blobBinding.trackingHomeSwipe }
        motion.navigate = { route ->
            if (canRevealHomePanel()) changeRoute { routes.navigate(route) }
        }
        motion.preview = ::panelPreview
        motion.movementChanged = ::updateFeedbackVisibility
        val outer = FrameLayout(this).apply {
            addView(insetHost, FrameLayout.LayoutParams(-1, -1))
            addView(feedbackHost, FrameLayout.LayoutParams(-1, -1))
        }
        rangeGeometryRoot = outer
        setContentView(outer)
        publishTheme()
        if (savedInstanceState != null && routes.current != "onboarding") {
            restoreReleasedHomePermissions(this, savedInstanceState, pendingState.getBundle("home")) {
                owner("home") as NativeHomeScreen
            }
        }
        resultHost.restoreRegistrations()
        val backCallback = object : OnBackPressedCallback(true) {
            private var target = BackTarget.PANEL
            private var gestureRevision: Long? = null

            override fun handleOnBackStarted(backEvent: androidx.activity.BackEventCompat) {
                gestureRevision = backContextRevision
                trackedPanel = null
                target = when {
                    !motion.moving && routes.current == "onboarding" && onboardingBack?.start(backEvent) == true ->
                        BackTarget.ONBOARDING
                    !motion.moving && routes.current == "home" && homeRangeBack?.start(backEvent.progress) == true ->
                        BackTarget.HOME_RANGE
                    !motion.moving && routes.current == "library" && librarySelectionBack?.start(backEvent) == true ->
                        BackTarget.LIBRARY_SELECTION
                    !motion.moving && routes.current == "library" && libraryDetailBack?.start(backEvent) == true ->
                        BackTarget.LIBRARY_DETAIL
                    else -> BackTarget.PANEL
                }
                if (target != BackTarget.PANEL) return
                val route = routes.current.takeIf { started && routes.previousRoute() == "home" &&
                    owner().previewsRouteBack }
                // Pin the logical owner even before the new Library page gets its first frame.
                if (route != null) trackedPanel = owner()
                motion.startBack(route?.takeIf { presented != null }, backEvent.swipeEdge, backEvent.progress)
            }
            override fun handleOnBackProgressed(backEvent: androidx.activity.BackEventCompat) {
                if (gestureRevision != backContextRevision) return
                when (target) {
                    BackTarget.ONBOARDING -> onboardingBack?.progress(backEvent)
                    BackTarget.HOME_RANGE -> homeRangeBack?.progress(backEvent.progress)
                    BackTarget.LIBRARY_SELECTION -> librarySelectionBack?.progress(backEvent)
                    BackTarget.LIBRARY_DETAIL -> libraryDetailBack?.progress(backEvent)
                    BackTarget.PANEL -> if (owner().previewsRouteBack) motion.progressBack(backEvent.progress) else motion.cancelBack()
                }
            }
            override fun handleOnBackCancelled() {
                trackedPanel = null
                val current = gestureRevision == backContextRevision
                gestureRevision = null
                if (current) when (target) {
                    BackTarget.ONBOARDING -> onboardingBack?.cancel()
                    BackTarget.HOME_RANGE -> homeRangeBack?.cancel()
                    BackTarget.LIBRARY_SELECTION -> librarySelectionBack?.cancel()
                    BackTarget.LIBRARY_DETAIL -> libraryDetailBack?.cancel()
                    BackTarget.PANEL -> motion.cancelBack()
                }
                target = BackTarget.PANEL
            }
            override fun handleOnBackPressed() {
                trackedPanel = null
                val claimed = target
                target = BackTarget.PANEL
                val revision = gestureRevision
                gestureRevision = null
                // A notification or focus change can replace the caller before Android delivers Back.
                if (revision != null && revision != backContextRevision) return
                when (claimed) {
                    BackTarget.ONBOARDING -> { onboardingBack?.pressed(tracked = true); return }
                    BackTarget.HOME_RANGE -> { homeRangeBack?.pressed(tracked = true); return }
                    BackTarget.LIBRARY_SELECTION -> { librarySelectionBack?.pressed(tracked = true); return }
                    BackTarget.LIBRARY_DETAIL -> { libraryDetailBack?.pressed(tracked = true); return }
                    BackTarget.PANEL -> Unit
                }
                if (motion.closingToHome) return
                if (!motion.moving && routes.current == "onboarding" && onboardingBack?.pressed() == true) return
                if (!motion.moving && (homeRangeBack?.pressed() == true || librarySelectionBack?.pressed() == true ||
                        libraryDetailBack?.pressed() == true)) return
                val screen = owner()
                val route = routes.current
                if (started && routes.previousRoute() == "home" && screen.previewsRouteBack) {
                    val revisionAtCommit = backContextRevision
                    val finish: () -> Unit = {
                        if (started && !closed && backContextRevision == revisionAtCommit && owners[route] === screen &&
                            screen.previewsRouteBack) {
                            if (screen.back()) requestRender() else changeRoute(animate = false, change = routes::back)
                        }
                    }
                    if (!motion.commitBack(route, finish)) finish()
                    return
                }
                if (screen.back()) {
                    motion.cancelBack()
                    requestRender()
                } else if (routes.previousRoute() != null) {
                    changeRoute(change = routes::back)
                } else {
                    isEnabled = false
                    try { onBackPressedDispatcher.onBackPressed() } finally { isEnabled = true }
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, backCallback)
        ViewModelProvider(this)[RecordingRenameConsentHostViewModel::class.java]
        playbackRequest = if (savedInstanceState?.containsKey(STATE_PLAYBACK_REQUEST) == true)
            RecordingPlaybackRequest.fromBundle(savedInstanceState.getBundle(STATE_PLAYBACK_REQUEST))
        else RecordingPlaybackRequest.consume(intent)
        deletionConsentToken = savedInstanceState?.getString(STATE_DELETION_CONSENT_TOKEN)
            ?.takeIf(RecordingDeletionConsent::owns)
        deletionConsentToken?.let(::registerDeletionConsent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                RecordingDeletionConsent.changes.collect {
                    if (!closed && !isFinishing && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        deletionConsentToken == null
                    ) {
                        val request = RecordingDeletionConsent.claim(this@MainActivity) ?: return@collect
                        deletionConsentToken = request.token
                        try {
                            registerDeletionConsent(request.token)
                            deletionConsentLauncher?.takeIf { deletionConsentToken == request.token }?.let { launcher ->
                                request.launchAfterStoppingPlayback { sender ->
                                    launcher.launch(IntentSenderRequest.Builder(sender).build())
                                }
                            }
                        } catch (error: android.content.IntentSender.SendIntentException) {
                            abandonDeletionConsentLauncher(request.token)
                            RecordingDeletionConsent.finish(this@MainActivity, request.token, false, launchFailed = true, launchFailure = error)
                        } catch (error: ActivityNotFoundException) {
                            abandonDeletionConsentLauncher(request.token)
                            RecordingDeletionConsent.finish(this@MainActivity, request.token, false, launchFailed = true, launchFailure = error)
                        } catch (error: SecurityException) {
                            abandonDeletionConsentLauncher(request.token)
                            RecordingDeletionConsent.finish(this@MainActivity, request.token, false, launchFailed = true, launchFailure = error)
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                processCommittedTheme.state.collect {
                    theme.observeCommitted(it)
                    publishTheme()
                }
            }
        }
        displayNightObserver?.let { observer ->
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) { observer.dark.collect { publishTheme() } }
            }
        }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                deliverPlaybackRequest()
            }
        })
        val timeouts = FeedbackTimeout.bind(this)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                feedbackVisible.collectLatest { visible ->
                    if (!visible) return@collectLatest
                    AppFeedbackCenter.events.map { it.firstOrNull() }.distinctUntilChanged().collect { event ->
                        if (event != null) deliverFeedbackEvent(event,
                            canDisplay = { !isFinishing && feedbackVisible.value && renderer.canShowFeedback },
                            display = renderer::showFeedback,
                            awaitVisibleFrame = { awaitFrame(); awaitFrame() },
                            acknowledge = AppFeedbackCenter::acknowledge, accessibilityManager = timeouts)
                    }
                }
            }
        }
    }

    private fun canRevealHomePanel() = started && !closed && root.hasWindowFocus() &&
        admitsNativeHomePull(routes.current, presented)

    private fun panelPreview(route: String): android.graphics.Picture? {
        if (route == "home") {
            val covered = coveredHomeRange
            val page = if (covered == null) owner("home").page() else covered.coveredRangePreviewPage() ?: return null
            return renderer.motionPreview("home", page)
        }
        // Construct only the screen's pre-start declaration. Navigation, hydration and
        // result registrations still belong to the committed screen.
        val passive = object : NativeScreenHost by screenHost("home") {
            override val isCurrentRoute: Boolean get() = false
            override fun invalidate() {}
            override fun previewTheme(mode: AppThemeMode?) {}
        }
        val screen = when (route) {
            "settings" -> NativeSettingsScreen(passive)
            "library" -> NativeLibraryScreen(passive)
            else -> return null
        }
        return screen.use { renderer.motionPreview(route, it.page()) }
    }

    private fun owner(name: String = routes.current): NativeScreen<NativePage> = owners.getOrPut(name) {
        val host = screenHost(name)
        val screen = when (name) {
            "settings" -> NativeSettingsScreen(host)
            "library" -> NativeLibraryScreen(host).also { library ->
                librarySelectionBack = NativeLibraryDetailBack(library::currentSelectionBack,
                    renderer::librarySelectionBackFrame, library::commitSelectionBack,
                    library::cancelSelectionBack)
                libraryDetailBack = NativeLibraryDetailBack(library::currentDetailBack, renderer::libraryDetailBackFrame,
                    library::commitDetailBack, library::cancelDetailBack,
                    admitsHardwareBack = library::hasAttachedDetailForBack, isCurrent = library::isCurrentDetailBack)
            }
            "incidents" -> NativeIncidentsScreen(host, incidentHistory)
            "onboarding" -> NativeOnboardingScreen(host).also { screen ->
                onboardingBack = NativeOnboardingBack(screen, renderer::mountedOnboardingPager)
            }
            "home" -> NativeHomeScreen(host, blobBinding, incidentHistory).also { home ->
                homeRangeBack = NativeHomeRangeBack(root, renderer::mountedHomeRange,
                    home::beginRangeBack, home::cancelRangeBack, home::commitRangeBack,
                    home::closeRangeWithoutMotion, home::acquireRangeBackBody)
            }
            "about" -> createNativeAboutScreen(host)
            else -> error("Unknown native screen $name")
        }
        pendingState.getBundle(name)?.let(screen::restoreState)
        pendingState.remove(name)
        screen
    }

    private inline fun changeRoute(animate: Boolean = true, change: () -> Boolean) {
        val previous = routes.current
        val settingsPosition = (owners["settings"] as? NativeSettingsScreen)?.readingPositionState()
            ?: NativeSettingsScreen.readingPositionState(pendingState.getBundle("settings"))
        if (!change()) return
        retireBackGestures()
        if (animate) motion.changed(previous, routes.current)
        if (previous == "home" && coveredHomeRange != null) motion.discardHomePicture()
        presented = null
        resultHost.retireRemoved()
        updateFeedbackVisibility()
        if (started) owners[previous]?.takeUnless { it === coveredHomeRange }?.stop()
        val retained = routes.snapshot()
        if ("onboarding" !in retained) onboardingBack = null
        if ("library" !in retained) {
            libraryDetailBack = null
            librarySelectionBack = null
        }
        owners.keys.filterNot { it in retained }.forEach { owners.remove(it)?.close() }
        pendingState.keySet().filterNot { it in retained }.forEach(pendingState::remove)
        if ("settings" !in retained && settingsPosition != null) pendingState.putBundle("settings", settingsPosition)
        if (routes.current == "home") {
            coveredHomeRange = null
            renderer.clearCoveredHomeRangePreview()
        }
        if (routes.current == "library") {
            hiddenLibraryRefresh?.cancel()
            hiddenLibraryRefresh = null
        } else if (previous == "library" && started) {
            // Persist the metadata needed for the next first paint. Waveform proof belongs to the visible Library.
            val app = applicationContext
            hiddenLibraryRefresh = lifecycleScope.launch {
                try {
                    RecordingRepository.refreshMetadata(app)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    android.util.Log.w("Reverb", "Could not refresh recording metadata after leaving Library", failure)
                }
            }
        }
        if (started) owner().start()
        if (animate) requestRender() else {
            // The last Back frame has already uncovered Home. Install its live content
            // before this traversal can draw the outgoing screen again.
            root.removeCallbacks(renderFrame)
            renderFrame.run()
        }
        if (previous == "onboarding") deliverPlaybackRequest()
    }

    private fun requestRender() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(::requestRender)
        } else if (started && !closed && !refreshPending) {
            refreshPending = true
            root.postOnAnimation(renderFrame)
        }
    }

    internal fun nativeScreenPage(): NativePage? = if (started && !closed && !motion.moving) presented else null
    internal fun nativeScreenRoute(): String? = if (nativeScreenPage() != null) routes.current else null
    internal fun nativeNavigationObservation(): Pair<String, android.view.View?>? {
        if (!::routes.isInitialized || closed) return null
        val route = routes.current
        return route to if (route == "about") (owners[route] as? NativeAboutScreen<*>)?.mountedCloseControl() else motion
    }
    internal fun nativeLibraryViewport(): android.view.View? =
        if (nativeScreenRoute() == "library") renderer.libraryViewport else null

    private fun admitsLibraryBodyDismiss(): Boolean {
        val page = presented ?: return false
        return started && !closed && !isFinishing && routes.current == "library" && !motion.moving &&
            trackedPanel == null && libraryDetailBack?.handlingBack != true && librarySelectionBack?.handlingBack != true &&
            page.sheet == null && page.anchoredMenu == null &&
            (owners["library"] as? NativeLibraryScreen)?.admitsBodyDismiss() == true
    }

    private fun dismissLibraryFromBody() {
        if (admitsLibraryBodyDismiss()) changeRoute(change = routes::back)
    }

    internal fun dispatchNativeAction(id: String, value: String): Boolean {
        if (!started || closed || isFinishing || motion.moving) return false
        val page = presented ?: return false
        if (routes.current == "home" && id == "export.cancel" && !renderer.admitsSavingCancel()) return false
        page.sheet?.let { sheet ->
            val progress = sheet.clearProgress
            if (!sheet.admits(id) || !renderer.consumeConfirmationAction(id, progress)) return false
            if (progress != null) {
                if (routes.current != "home") return false
                val home = owners["home"] as? NativeHomeScreen ?: return false
                presented = null
                val accepted = home.cancelClearProgress(progress)
                requestRender()
                return accepted
            }
            // The next frame may publish another sheet over the same route.
            // A second tap must not reuse the just-dispatched confirmation.
            presented = null
            owner().action(id, value)
            requestRender()
            return true
        }
        page.anchoredMenu?.let { menu ->
            if (id != menu.dismissId && menu.actions.none { it.id == id && it.enabled }) return false
            if (!renderer.consumeAnchoredMenuAction(id)) return false
            presented = null
            owner().action(id, value)
            requestRender()
            return true
        }
        if (page.items.none { it.id == id && it.enabled }) return false
        if (routes.current == "library" && id.startsWith("nav:") &&
            (!admitsLibraryBodyDismiss() || !(owner() as NativeLibraryScreen).admitsToolbarDismiss())) return false
        if (id == "nav:back" || (routes.current == "incidents" && id == "back")) {
            when (routes.current) {
                "library", "incidents", "settings" -> {
                    if (!window.decorView.hasWindowFocus() || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        return false
                    }
                    // An accepted toolbar click changes its owner before Android can revoke a gesture.
                    if (routes.current == "library" || !owner().back()) changeRoute(change = routes::back)
                    else requestRender()
                }
                else -> onBackPressedDispatcher.onBackPressed()
            }
            return true
        }
        val screen = owner()
        if (id.startsWith("nav:")) changeRoute { routes.navigate(id.removePrefix("nav:")) }
        else screen.action(id, value)
        requestRender()
        return true
    }

    private fun dispatchNativeRenameEditorSubmit(mount: NativeLibraryRenameMount, draft: String): Boolean {
        if (!started || closed || isFinishing || motion.moving || routes.current != "library" ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
        val page = presented ?: return false
        // The live name can change before the next publication; the mounted entry cannot.
        if (page.renameLiveMount !== mount || page.sheet != null || page.anchoredMenu != null ||
            page.items.none { it.id == mount.fieldId && it.kind == "edit" && it.enabled }) return false
        val library = owners["library"] as? NativeLibraryScreen ?: return false
        if (!library.submitRenameFromEditor(mount, draft)) return false
        requestRender()
        return true
    }

    private fun registerDeletionConsent(token: String) {
        // The registry key and callback both carry the request token. A process-death or
        // recreation result can never be attached to a newer queued recording.
        val launcher = resultHost.registerDeletionConsent(token) { result ->
            if (deletionConsentToken == token) {
                deletionConsentToken = null
                deletionConsentLauncher = null
            }
            @Suppress("DEPRECATION")
            val launchError = result.data?.getSerializableExtra(
                ActivityResultContracts.StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION) as? Exception
            RecordingDeletionConsent.finish(this, token, result.resultCode == RESULT_OK && !closed,
                launchFailed = launchError != null, launchFailure = launchError)
        }
        if (deletionConsentToken == token) deletionConsentLauncher = launcher
    }

    private fun abandonDeletionConsentLauncher(token: String) {
        if (deletionConsentToken == token) {
            deletionConsentToken = null
            deletionConsentLauncher = null
        }
        resultHost.abandonDeletionConsent(token)
    }

    private fun systemDark(): Boolean = displayNightObserver?.dark?.value ?:
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)

    private fun updateFeedbackVisibility() {
        if (!::renderer.isInitialized) return
        val inactive = !started || closed
        renderer.setControlsSuppressed(inactive || presented == null || motion.moving)
        val logicalRoute = if (routes.current == "library" && motion.closingToHome) "home" else routes.current
        val placement = motion.feedbackRoute(logicalRoute)
        val undoVisible = logicalRoute == "library" && placement != "incidents" &&
            (owners["library"] as? NativeLibraryScreen)?.showsUndo == true
        renderer.setFeedbackPlacement(placement,
            inactive || undoVisible || logicalRoute == "about" || logicalRoute == "onboarding")
        feedbackVisible.value = renderer.canShowFeedback
    }

    private fun publishTheme() {
        val selected = theme.mode.nativeIsDark(systemDark())
        if (closed || dark == selected) return
        dark = selected
        if (started) insetHost.setMaterialTheme(selected)
        motion.retire()
        motion.setBackgroundColor(getColor(if (selected) R.color.reverb_window_dark else R.color.reverb_window_light))
        presented = null
        setTheme(if (selected) R.style.Theme_Reverb_Dark else R.style.Theme_Reverb_Light)
        window.setBackgroundDrawableResource(if (selected) R.color.reverb_window_dark else R.color.reverb_window_light)
        renderer.setDark(selected)
        if (started) owners[routes.current]?.themeChanged()
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = !selected
        }
        requestRender()
    }

    override fun onStart() {
        super.onStart()
        started = true
        BootResumeActivity.mainStarted(this, ::captureWindowVisible)
        renderer.setStarted(true)
        owner().start()
        publishTheme()
        insetHost.setMaterialTheme(dark)
        requestRender()
    }

    override fun onResume() {
        super.onResume()
        displayNightObserver?.resample()
        updateFeedbackVisibility()
        BootResumeActivity.mainVisibilityChanged(this)
    }

    override fun onPause() {
        retireBackGestures()
        motion.revokePanelBack()
        super.onPause()
        BootResumeActivity.mainVisibilityChanged(this)
    }

    private fun retireBackGestures() {
        backContextRevision++
        trackedPanel = null
        onboardingBack?.clear()
        homeRangeBack?.clear()
        libraryDetailBack?.clear()
        librarySelectionBack?.clear()
    }

    private fun refreshPanelBackEligibility(screen: NativeScreen<NativePage>) {
        if ((trackedPanel === screen || motion.ownsPanelBack) && !screen.previewsRouteBack) {
            backContextRevision++
            trackedPanel = null
            motion.revokePanelBack()
        }
    }

    override fun onStop() {
        started = false
        hiddenLibraryRefresh?.cancel()
        hiddenLibraryRefresh = null
        root.removeCallbacks(renderFrame)
        refreshPending = false
        presented = null
        val covered = coveredHomeRange
        coveredHomeRange = null
        BootResumeActivity.mainStopped(this)

        // A failure releasing one owner must not strand the other owner or the mounted window.
        var failure: Throwable? = null
        fun release(block: () -> Unit) {
            failure = closePreservingPrimaryFailure(failure, block)
        }
        release(::retireBackGestures)
        release(motion::retire)
        release(renderer::clearCoveredHomeRangePreview)
        release { insetHost.setMaterialTheme(null) }
        release(::updateFeedbackVisibility)
        release { owners[routes.current]?.stop() }
        release { covered?.stop() }
        release { renderer.setStarted(false) }
        release { super.onStop() }
        failure?.let { throw it }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus && ::motion.isInitialized) {
            retireBackGestures()
            motion.retire()
        }
        updateFeedbackVisibility()
        BootResumeActivity.mainVisibilityChanged(this)
    }

    private fun captureWindowVisible(): Boolean = !closed && ::root.isInitialized && mainWindowCanResumeCapture(
        resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED),
        attached = root.isAttachedToWindow, shown = root.isShown, focused = root.hasWindowFocus(),
        interactive = getSystemService(PowerManager::class.java)?.isInteractive == true,
        keyguardLocked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false,
    )

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        RecordingPlaybackRequest.consume(intent)?.let {
            retireBackGestures()
            motion.revokePanelBack()
            playbackRequest = it
            deliverPlaybackRequest()
        }
    }

    private fun deliverPlaybackRequest() {
        val request = playbackRequest ?: return
        if (closed || !started || routes.current == "onboarding" ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (routes.current == "home") {
            val home = owners["home"] as? NativeHomeScreen
            if (home?.coverRangeForLibrary() == true) {
                presented?.let(renderer::captureCoveredHomeRange)
                coveredHomeRange = home
            }
        }
        changeRoute(change = routes::openSavedRecordingLibrary)
        (owner() as NativeLibraryScreen).openSavedRecording(request) {
            if (playbackRequest?.token == request.token) playbackRequest = null
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putStringArrayList(NATIVE_ROUTES, routes.snapshot())
        outState.putStringArrayList(STATE_REQUESTS, resultHost.snapshot())
        outState.putBundle(NATIVE_SCREEN_STATES, Bundle(pendingState).apply {
            owners.forEach { (route, screen) -> screen.saveState()?.let { putBundle(route, it) } }
        })
        outState.putBundle(STATE_PLAYBACK_REQUEST, playbackRequest?.toBundle())
        outState.putString(STATE_DELETION_CONSENT_TOKEN, deletionConsentToken)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        closed = true
        BootResumeActivity.mainStopped(this)
        // A failed native unmount must not strand a service binding or a consent callback.
        var failure: Throwable? = null
        fun release(block: () -> Unit) {
            failure = closePreservingPrimaryFailure(failure, block)
        }
        deletionConsentLauncher = null
        if (!isChangingConfigurations) deletionConsentToken?.let { token ->
            release { RecordingDeletionConsent.finish(this, token, false) }
        }
        mainHandler.removeCallbacksAndMessages(null)
        release { onboardingBack?.clear() }
        release { homeRangeBack?.clear() }
        release { libraryDetailBack?.clear() }
        release { librarySelectionBack?.clear() }
        if (::resultHost.isInitialized) release(resultHost::close)
        owners.values.forEach { release(it::close) }
        if (::renderer.isInitialized) release(renderer::close)
        if (::theme.isInitialized) release(theme::close)
        release { super.onDestroy() }
        failure?.let { throw it }
    }

    companion object {
        private const val STATE_REQUESTS = "android_native_pending_requests"
        private const val STATE_DELETION_CONSENT_TOKEN = "native_recording_deletion_consent_token"
        private const val STATE_PLAYBACK_REQUEST = "native_saved_recording_playback_request"
    }
}

internal fun AppThemeMode.nativeIsDark(systemDark: Boolean) = when (this) {
    AppThemeMode.SYSTEM -> systemDark
    AppThemeMode.LIGHT -> false
    AppThemeMode.DARK -> true
}

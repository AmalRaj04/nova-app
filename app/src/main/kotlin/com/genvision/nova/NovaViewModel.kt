package com.genvision.nova

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.genvision.nova.camera.CameraLens
import com.genvision.nova.camera.FrameResult
import com.genvision.nova.core.Config
import com.genvision.nova.core.data.LoadResult
import com.genvision.nova.core.data.LoadedData
import com.genvision.nova.core.data.MapLoader
import com.genvision.nova.core.nav.Action
import com.genvision.nova.core.nav.Clock
import com.genvision.nova.core.nav.ErrorKind
import com.genvision.nova.core.nav.NavEvent
import com.genvision.nova.core.nav.NavState
import com.genvision.nova.core.nav.NavigationMachine
import com.genvision.nova.core.sighting.Detection
import com.genvision.nova.core.sighting.MarkerTracker
import com.genvision.nova.core.sighting.SightingFilter
import com.genvision.nova.core.speech.Phrases
import com.genvision.nova.core.voice.VoiceCommand
import com.genvision.nova.core.voice.VoiceCommandParser
import com.genvision.nova.log.EventLog
import com.genvision.nova.voice.VoiceListener
import com.genvision.nova.voice.VoiceProblem
import com.genvision.nova.settings.Settings
import com.genvision.nova.settings.SettingsStore
import com.genvision.nova.speech.AndroidSpeaker
import com.genvision.nova.speech.Speaker
import com.genvision.nova.speech.SpeechRoute
import com.genvision.nova.speech.SpeechRouting
import android.view.accessibility.AccessibilityManager
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class DestinationItem(val id: String, val name: String)

/** Everything the screens need. The screens hold no logic of their own. */
data class UiState(
    val navState: NavState = NavState.LOADING,
    val destinations: List<DestinationItem> = emptyList(),
    val destinationName: String = "",
    /** Text for the Guidance screen: the last instruction, or the start prompt. */
    val guidanceText: String = "",
    val currentPlace: String = "none yet",
    val errorMessage: String = "",
    val errorKind: ErrorKind = ErrorKind.DATA,
    val showSettingsButton: Boolean = false,
    val requestPermission: Boolean = false,
    val settingsOpen: Boolean = false,
    /** Marker analysis frames per second, shown in the developer panel. */
    val analysisRate: Double = 0.0,
    /** True when voice commands are switched on AND this phone can recognise speech offline. */
    val voiceReady: Boolean = false,
    /** True when this phone can recognise speech offline at all (shown in Settings). */
    val voiceAvailable: Boolean = false,
    /** Latest detections for the developer overlay (null when none). */
    val overlay: FrameResult? = null,
    val settings: Settings = Settings(),
    val markerIds: List<Int> = emptyList(),
    /** "Reached" distance in metres for each marker ID (developer panel). */
    val reachM: Map<Int, Double> = emptyMap(),
    val logLines: List<String> = emptyList(),
)

private object SystemClockSource : Clock {
    override fun nowMs() = SystemClock.elapsedRealtime()
}

/**
 * Connects the pure [NavigationMachine] to Android: it sends events in and carries out the
 * returned actions with the speaker, the event log and the UI state.
 */
class NovaViewModel(app: Application) : AndroidViewModel(app) {

    private val settingsStore = SettingsStore(app)
    private val log = EventLog(File(app.filesDir, "logs"), Config.LOG_MAX_BYTES)
    private val machine = NavigationMachine(SystemClockSource) { settingsStore.settings.value.stepLengthM }
    private var speaker: Speaker = createSpeaker()
    private val voiceAvailable = VoiceListener.isAvailable(app)
    /** Set by the activity: whether the camera permission is granted right now. */
    var hasCameraPermission: () -> Boolean = { false }

    // TalkBack (touch exploration) state, so the app's speech never talks over it.
    private val accessibilityManager = app.getSystemService(AccessibilityManager::class.java)
    private var touchExploration = accessibilityManager?.isTouchExplorationEnabled == true
    private val touchListener = AccessibilityManager.TouchExplorationStateChangeListener { touchExploration = it }
    private val announcementChannel = Channel<String>(Channel.BUFFERED)
    /** Messages to hand to the accessibility system (read by the activity). */
    val announcements = announcementChannel.receiveAsFlow()
    private var loaded: LoadedData? = null
    private var tracker = MarkerTracker({ null }, SightingFilter({ null }))
    /** When each marker's distance was last logged (developer mode), so the log is not flooded. */
    private val distanceLoggedAt = mutableMapOf<Int, Long>()

    private val _ui = MutableStateFlow(UiState(settings = settingsStore.settings.value))
    val ui: StateFlow<UiState> = _ui

    private val _cameraActive = MutableStateFlow(false)
    /** True while the camera should run (WAITING or GUIDING, and the app is in the foreground). */
    val cameraActive: StateFlow<Boolean> = _cameraActive
    private val _cameraGeneration = MutableStateFlow(0)
    /** Bumped by Retry after a camera error so the camera is started again. */
    val cameraGeneration: StateFlow<Int> = _cameraGeneration
    private var analysisRate = 0.0
    private var overlay: FrameResult? = null

    /** Dictionary named in markers.json (valid once the map has loaded). */
    val markerDictionary: String get() = loaded?.markers?.meta?.dictionary ?: "DICT_4X4_50"
    /** Printed marker width named in markers.json (valid once the map has loaded). */
    val markerSizeM: Double get() = (loaded?.markers?.meta?.markerSizeCm ?: 0.0) / 100.0
    private var cameraWanted = false
    private var cameraPaused = false

    private var errorMessage = ""
    private var errorKind = ErrorKind.DATA
    private var showSettingsButton = false
    private var requestPermission = false
    private var settingsOpen = false

    init {
        accessibilityManager?.addTouchExplorationStateChangeListener(touchListener)
        log.log("app_start", mapOf("version" to "1"))
        speaker.setRate(settingsStore.settings.value.speechRate.toFloat())
        viewModelScope.launch { log.tail.collect { publish() } }
        viewModelScope.launch { settingsStore.settings.collect { speaker.setRate(it.speechRate.toFloat()); publish() } }
        loadData()
        viewModelScope.launch { // reminders need the machine to see time pass
            while (true) {
                delay(1000)
                dispatch(NavEvent.Tick)
            }
        }
    }

    private fun createSpeaker(): Speaker = AndroidSpeaker(getApplication()) { message ->
        dispatch(NavEvent.ErrorOccurred(ErrorKind.SPEECH, message))
    }

    private fun loadData() {
        val assets = getApplication<Application>().assets
        val result = try {
            val map = assets.open("map.json").bufferedReader().use { it.readText() }
            val markers = assets.open("markers.json").bufferedReader().use { it.readText() }
            MapLoader.load(map, markers)
        } catch (e: Exception) {
            LoadResult.Failure(listOf("The map files could not be opened: ${e.message}"))
        }
        if (result is LoadResult.Success) {
            loaded = result.data
            val nodeOfMarker = result.data.markers.markers.associate { it.id to it.nodeId }
            tracker = MarkerTracker(result.data.markers::reachM, SightingFilter({ nodeOfMarker[it] }))
        }
        dispatch(NavEvent.DataLoaded(result))
    }

    // ---- Calls from the screens ----

    fun chooseDestination(id: String, cameraPermissionGranted: Boolean) {
        showSettingsButton = false
        dispatch(NavEvent.DestinationChosen(id, cameraPermissionGranted))
    }

    fun onPermissionResult(granted: Boolean) = dispatch(NavEvent.PermissionResult(granted))
    fun permissionRequestHandled() { requestPermission = false; publish() }
    fun repeat() = dispatch(NavEvent.RepeatPressed)
    fun whereAmI() = dispatch(NavEvent.WhereAmIPressed)
    fun stop() = dispatch(NavEvent.StopPressed)
    fun chooseAnother() = dispatch(NavEvent.ChooseAnotherPressed)
    fun retry() = dispatch(NavEvent.RetryPressed)
    fun back() = dispatch(NavEvent.BackPressed)
    fun appBackgrounded() = dispatch(NavEvent.AppBackgrounded)
    fun appForegrounded() = dispatch(NavEvent.AppForegrounded)

    /** Developer mode: enters the same code path as a real sighting (FR-18). */
    fun simulateSighting(markerId: Int) {
        log.log("simulated_sighting", mapOf("marker" to markerId.toString()))
        dispatch(NavEvent.Sighting(markerId))
    }

    /** One analysed camera frame: feeds the developer overlay and the sighting filter. */
    fun onFrameResult(result: FrameResult) {
        val hadOverlay = overlay != null
        overlay = result.takeIf { it.markers.isNotEmpty() && settingsStore.settings.value.developerMode }
        if (overlay != null || hadOverlay) publish()
        onFrameDetections(result.markers.map { Detection(it.id, it.distanceM) })
    }

    private fun onFrameDetections(detections: List<Detection>) {
        val data = loaded ?: return
        val now = SystemClockSource.nowMs()
        detections.map { it.markerId }.filter { data.markers.marker(it) == null }.distinct().forEach {
            log.log("unknown_marker", mapOf("marker" to it.toString()))
        }
        if (settingsStore.settings.value.developerMode) logDistances(detections, now)

        val result = tracker.onFrame(detections, now)
        result.reached.forEach { id ->
            val distance = detections.first { it.markerId == id }.distanceM
            log.log("marker_reached", mapOf("marker" to id.toString(), "distance_m" to metres(distance)))
            dispatch(NavEvent.Sighting(id))
        }
        if (result.ahead.isNotEmpty()) dispatch(NavEvent.MarkersAhead(result.ahead))
    }

    /** For checking distances against a tape measure: at most one line a second per marker. */
    private fun logDistances(detections: List<Detection>, now: Long) {
        for (d in detections) {
            if (now - (distanceLoggedAt[d.markerId] ?: Long.MIN_VALUE / 2) < 1000) continue
            distanceLoggedAt[d.markerId] = now
            log.log("marker_distance", mapOf("marker" to d.markerId.toString(), "distance_m" to metres(d.distanceM)))
        }
    }

    private fun metres(m: Double?) = if (m == null) "unknown" else "%.1f".format(java.util.Locale.ROOT, m)

    /** Logged so a field test shows whether distances came from the phone's real lens data. */
    fun onLens(lens: CameraLens) = log.log(
        "camera_lens",
        mapOf("known" to lens.known.toString(), "focal_px_at_1280" to lens.focalPx(1280, 720).toInt().toString()),
    )

    // ---- Voice commands (stretch goal) ----

    /** Call just before the microphone starts, so the phone's own speech does not get recorded. */
    fun beforeListening() {
        speaker.stop()
        log.log("voice_listen")
    }

    fun onVoiceProblem(problem: VoiceProblem) {
        log.log("voice_problem", mapOf("kind" to problem.name))
        say(
            when (problem) {
                VoiceProblem.NEEDS_PERMISSION -> Phrases.VOICE_NEEDS_MICROPHONE
                VoiceProblem.NOT_AVAILABLE -> Phrases.VOICE_NOT_AVAILABLE
                VoiceProblem.DID_NOT_HEAR, VoiceProblem.OTHER -> Phrases.VOICE_NOT_UNDERSTOOD
            },
        )
    }

    /** What the recogniser heard (best guess first). Does the same as the matching button. */
    fun onVoiceHeard(alternatives: List<String>) {
        val data = loaded ?: return
        val command = VoiceCommandParser(data.map.destinations).parseFirst(alternatives)
        log.log("voice_heard", mapOf("heard" to (alternatives.firstOrNull() ?: ""), "command" to (command?.toString() ?: "none")))
        val state = machine.state
        val guiding = state == NavState.WAITING || state == NavState.GUIDING
        when (command) {
            null -> say(Phrases.VOICE_NOT_UNDERSTOOD)
            is VoiceCommand.GoTo -> when (state) {
                NavState.HOME -> chooseDestination(command.destinationId, hasCameraPermission())
                NavState.ARRIVED -> {
                    chooseAnother()
                    chooseDestination(command.destinationId, hasCameraPermission())
                }
                else -> say(if (guiding) Phrases.VOICE_STOP_FIRST else Phrases.VOICE_NOT_UNDERSTOOD)
            }
            VoiceCommand.Repeat -> when {
                state == NavState.GUIDING -> repeat()
                state == NavState.WAITING -> say(Phrases.VOICE_NO_INSTRUCTION_YET)
                else -> say(Phrases.VOICE_NOT_GUIDING)
            }
            VoiceCommand.WhereAmI -> if (guiding) whereAmI() else say(Phrases.VOICE_NOT_GUIDING)
            VoiceCommand.Stop -> if (guiding) stop() else say(Phrases.VOICE_NOT_GUIDING)
            VoiceCommand.ChooseAnother -> when {
                state == NavState.ARRIVED -> chooseAnother()
                guiding -> stop()
                else -> say(Phrases.VOICE_NOT_GUIDING)
            }
        }
    }

    /** Developer panel: type a command instead of speaking it. Uses exactly the same path. */
    fun typedCommand(text: String) = onVoiceHeard(listOf(text))

    /** A destination from a link, shortcut or voice assistant. Ignored unless it is in map.json. */
    fun destinationIsKnown(id: String) = loaded?.map?.destinations?.contains(id) == true

    private fun say(text: String) {
        apply(Action.Speak(text))
        publish()
    }

    fun onCameraError(message: String) = dispatch(NavEvent.ErrorOccurred(ErrorKind.CAMERA, message))
    fun onAnalysisRate(rate: Double) { analysisRate = rate; publish() }
    fun logCamera(event: String) = log.log(event)

    fun openSettings() { settingsOpen = true; publish() }
    fun closeSettings() { settingsOpen = false; publish() }
    fun changeSettings(change: (Settings) -> Settings) = settingsStore.update(change)
    fun logFile(): File = log.file

    // ---- Machine plumbing ----

    private fun dispatch(event: NavEvent) {
        val actions = machine.handle(event)
        actions.forEach(::apply)
        publish()
    }

    private fun apply(action: Action) {
        when (action) {
            is Action.Speak -> when (SpeechRouting.route(touchExploration, machine.state)) {
                SpeechRoute.OWN_SPEECH -> {
                    log.log("speak", mapOf("text" to action.text))
                    speaker.speak(action.text, action.interrupt, action.protected)
                }
                SpeechRoute.ACCESSIBILITY -> {
                    log.log("speak", mapOf("text" to action.text, "via" to "accessibility"))
                    announcementChannel.trySend(action.text)
                }
            }
            Action.StartCamera -> { tracker.reset(); cameraWanted = true; cameraPaused = false; updateCamera() }
            Action.StopCamera -> { cameraWanted = false; updateCamera() }
            Action.PauseCamera -> { cameraPaused = true; updateCamera() }
            Action.ResumeCamera -> { cameraPaused = false; updateCamera() }
            Action.RequestPermission -> requestPermission = true
            Action.ShowSettingsButton -> showSettingsButton = true
            is Action.ShowError -> { errorMessage = action.message; errorKind = action.kind }
            is Action.RetryStep -> retryStep(action.kind)
            is Action.Log -> log.log(action.event, action.fields)
        }
    }

    private fun retryStep(kind: ErrorKind) {
        when (kind) {
            ErrorKind.DATA -> loadData()
            ErrorKind.SPEECH -> { speaker.shutdown(); speaker = createSpeaker(); speaker.setRate(settingsStore.settings.value.speechRate.toFloat()) }
            ErrorKind.CAMERA -> { cameraWanted = true; updateCamera(); _cameraGeneration.value++ }
        }
    }

    private fun updateCamera() { _cameraActive.value = cameraWanted && !cameraPaused }

    private fun publish() {
        val data = loaded
        val dest = machine.destinationId
        val destName = dest?.let { data?.map?.node(it)?.speechName } ?: ""
        val place = machine.currentNodeId?.let { data?.map?.node(it)?.speechName } ?: "none yet"
        _ui.update {
            UiState(
                navState = machine.state,
                destinations = data?.map?.destinations?.map { id ->
                    DestinationItem(id, data.map.node(id)?.speechName ?: id)
                } ?: emptyList(),
                destinationName = destName,
                guidanceText = machine.lastInstruction ?: if (destName.isEmpty()) "" else Phrases.destinationChosen(destName),
                currentPlace = place,
                errorMessage = errorMessage,
                errorKind = errorKind,
                showSettingsButton = showSettingsButton,
                requestPermission = requestPermission,
                settingsOpen = settingsOpen,
                analysisRate = analysisRate,
                voiceReady = voiceAvailable && settingsStore.settings.value.voiceCommands,
                voiceAvailable = voiceAvailable,
                overlay = overlay,
                settings = settingsStore.settings.value,
                markerIds = data?.markers?.markers?.map { it.id }?.sorted() ?: emptyList(),
                reachM = data?.markers?.let { all -> all.markers.associate { it.id to (it.reachM ?: all.meta.reachM) } } ?: emptyMap(),
                logLines = log.tail.value,
            )
        }
    }

    override fun onCleared() {
        accessibilityManager?.removeTouchExplorationStateChangeListener(touchListener)
        speaker.shutdown()
    }
}

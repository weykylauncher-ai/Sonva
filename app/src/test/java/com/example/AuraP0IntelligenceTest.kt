package com.example

import android.app.Application
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.aura.AuraDatabase
import com.example.data.aura.AuraEventEntity
import com.example.data.aura.AuraEventTypes
import com.example.data.aura.AuraFeedbackEntity
import com.example.data.aura.AuraFeedbackOutcome
import com.example.data.aura.AuraHomeInsight
import com.example.data.aura.AuraPreferenceEngine
import com.example.data.aura.AuraRepository
import com.example.data.aura.AuraStatsSnapshot
import com.example.data.aura.AuraSuggestion
import com.example.data.aura.AuraSuggestionKind
import com.example.data.aura.AuraTasteStage
import com.example.data.aura.AuraTimeAnalyzer
import com.example.data.aura.AuraTimeBucket
import com.example.data.model.AppLanguage
import com.example.data.model.AudioTrack
import com.example.data.model.CanvasFrequencyTilt
import com.example.data.model.CanvasRefreshRateMode
import com.example.data.model.CanvasSettings
import com.example.data.model.CanvasSmoothingPreset
import com.example.data.model.PlaybackSnapshot
import com.example.data.model.SonvaThemeMode
import com.example.data.model.TrackSortOrder
import com.example.data.model.VideoItem
import com.example.data.model.VisualizerStyle
import com.example.data.pegel.PegelSettingsStore
import com.example.data.pegel.SonvaPegelDatabase
import com.example.data.pegel.SonvaPegelRepository
import com.example.data.preferences.UserPreferencesRepository
import com.example.playback.EchoAdaptivePrefs
import com.example.playback.events.SonvaDomainEvent
import com.example.playback.events.TransitionReason
import com.example.playback.pegel.SoundState
import com.example.ui.screens.AuraPlaylistSuggestionStrip
import com.example.ui.screens.AuraProfileScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.theme.SonvaTheme
import com.example.ui.viewmodel.SonvaAuraViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.Calendar
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AuraP0IntelligenceTest {

  @get:Rule
  val tempFolder = TemporaryFolder()

  @get:Rule
  val composeRule = createComposeRule()

  private lateinit var app: Application
  private lateinit var auraDb: AuraDatabase
  private val vmStores = mutableListOf<ViewModelStore>()

  @Before
  fun setUp() {
    app = ApplicationProvider.getApplicationContext()
    auraDb = AuraDatabase.inMemory(app)
    EchoAdaptivePrefs.resetForTesting(app)
  }

  @After
  fun tearDown() {
    vmStores.forEach { it.clear() }
    vmStores.clear()
    EchoAdaptivePrefs.resetForTesting(app)
    auraDb.close()
  }

  private fun track(id: String, title: String = "Song $id", artist: String = "Artist $id") = AudioTrack(
    id = id,
    uri = "content://media/external/audio/media/$id",
    title = title,
    artist = artist,
    album = "Album",
    albumId = "1",
    albumArtUri = "",
    durationMs = 200_000L,
    displayName = "$id.mp3",
    path = "/music/$id.mp3",
  )

  private fun video(id: String, title: String) = VideoItem(
    id = id,
    uri = "content://media/external/video/media/$id",
    title = title,
    displayName = "$id.mp4",
    durationMs = 120_000L,
    width = 1920,
    height = 1080,
    dateAddedSec = 1000L,
    sizeBytes = 10_000_000L,
    bucketName = "Movies",
  )

  private fun tsDaysAgo(daysAgo: Int, hourOfDay: Int = 20): Long {
    val now = Calendar.getInstance().apply {
      set(Calendar.YEAR, 2026)
      set(Calendar.MONTH, Calendar.DECEMBER)
      set(Calendar.DAY_OF_MONTH, 12)
      set(Calendar.HOUR_OF_DAY, hourOfDay)
      set(Calendar.MINUTE, 10)
      set(Calendar.SECOND, 0)
      set(Calendar.MILLISECOND, 0)
    }
    return now.timeInMillis - TimeUnit.DAYS.toMillis(daysAgo.toLong())
  }

  @Test
  fun `1 UI dismissal from Home, AuraProfile, and PlaylistStrip passes real AuraSuggestionKind through ViewModel and persistence`() {
    val storeJob = SupervisorJob()
    val dsScope = CoroutineScope(storeJob + Dispatchers.IO)
    val prefsDs = PreferenceDataStoreFactory.create(
      scope = dsScope,
      produceFile = { File(tempFolder.root, "ui_dismiss_prefs.preferences_pb") },
    )
    val pegelDs = PreferenceDataStoreFactory.create(
      scope = dsScope,
      produceFile = { File(tempFolder.root, "ui_dismiss_pegel.preferences_pb") },
    )
    val prefs = UserPreferencesRepository.createForTesting(app, prefsDs, autoMigrate = false)
    val pegelDb = SonvaPegelDatabase.inMemory(app)
    val pegelRepo = SonvaPegelRepository(db = pegelDb, store = PegelSettingsStore(pegelDs))
    val auraRepo = AuraRepository(auraDb, prefs, UnconfinedTestDispatcher())
    runBlocking {
      auraRepo.setLearningEnabled(true)
    }

    val store = ViewModelStore()
    vmStores += store
    val viewModel = ViewModelProvider(
      store,
      viewModelFactory { initializer { SonvaAuraViewModel(app, auraRepo, prefs, pegelRepo) } },
    )[SonvaAuraViewModel::class.java]

    val homeSug = AuraSuggestion(
      key = "artist_focus_fairouz",
      kind = AuraSuggestionKind.ARTIST_FOCUS,
      targetArtist = "Fairouz",
      targetTrackIds = listOf("t1"),
      evidenceCount = 4,
      confidencePercent = 82,
    )
    val profileSug = AuraSuggestion(
      key = "emerging_taste_cairokee",
      kind = AuraSuggestionKind.EMERGING_TASTE_MIX,
      targetArtist = "Cairokee",
      targetTrackIds = listOf("t2"),
      evidenceCount = 3,
      confidencePercent = 78,
      isEmergingSignal = true,
    )
    val stripSug = AuraSuggestion(
      key = "time_mix_EVENING",
      kind = AuraSuggestionKind.CONTEXTUAL_TIME_MIX,
      timeBucket = AuraTimeBucket.EVENING,
      targetTrackIds = listOf("t3"),
      evidenceCount = 5,
      confidencePercent = 84,
    )

    var screenStep by mutableIntStateOf(0)

    composeRule.setContent {
      SonvaTheme(themeMode = SonvaThemeMode.DARK, language = AppLanguage.EN) {
        when (screenStep) {
          0 -> HomeScreen(
            userName = "Ali",
            allTracks = listOf(track("t1")),
            filteredTracks = listOf(track("t1")),
            artists = emptyList(),
            customPlaylists = emptyList(),
            favoriteIds = emptySet(),
            favoriteTracks = emptyList(),
            mostPlayedTracks = emptyList(),
            recentlyPlayedTracks = emptyList(),
            videos = emptyList(),
            audioQuery = "",
            videoQuery = "",
            sortOrder = TrackSortOrder.DEFAULT,
            hasMediaPermission = true,
            playbackState = PlaybackSnapshot(),
            onGrantPermission = {},
            onAudioQueryChange = {},
            onVideoQueryChange = {},
            onSortOrderChange = {},
            onPlayQueue = { _, _ -> },
            onShuffleAll = {},
            onToggleFavorite = {},
            onCreatePlaylist = {},
            onRenamePlaylist = { _, _ -> },
            onDeletePlaylist = {},
            onAddTrackToPlaylist = { _, _ -> },
            onOpenArtist = {},
            onOpenPlaylist = { _, _ -> },
            onOpenVideo = {},
            onOpenFullPlayer = {},
            onOpenLyrics = {},
            onOpenEqualizer = {},
            onOpenCutter = {},
            onOpenSettings = {},
            onMiniPlayPause = {},
            onMiniNext = {},
            onMiniPrevious = {},
            auraHomeInsight = AuraHomeInsight(hasMeaningfulSignal = true, topSuggestion = homeSug),
            onDismissAuraSuggestion = viewModel::dismissSuggestion,
          )
          1 -> AuraProfileScreen(
            learningEnabled = true,
            stats = AuraStatsSnapshot(),
            suggestions = listOf(profileSug),
            onSetLearningEnabled = {},
            onAcceptSuggestion = {},
            onDismissSuggestion = viewModel::dismissSuggestion,
            onClearAllData = {},
            onBack = {},
          )
          else -> AuraPlaylistSuggestionStrip(
            suggestions = listOf(stripSug),
            onAcceptSuggestion = {},
            onDismissSuggestion = viewModel::dismissSuggestion,
            onOpenAuraProfile = {},
          )
        }
      }
    }

    composeRule.waitForIdle()
    composeRule.onNodeWithTag("home_aura_top_dismiss_btn").performClick()
    composeRule.waitForIdle()

    screenStep = 1
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("aura_dismiss_emerging_taste_cairokee").performScrollTo().performClick()
    composeRule.waitForIdle()

    screenStep = 2
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("aura_dismiss_time_mix_EVENING").assertIsDisplayed().performClick()
    composeRule.waitForIdle()

    composeRule.waitUntil(timeoutMillis = 5_000L) {
      Shadows.shadowOf(Looper.getMainLooper()).idle()
      runBlocking { auraDb.feedbackDao().getRecent().size >= 3 }
    }

    val (feedbackRows, dismissed) = runBlocking(Dispatchers.IO) {
      auraDb.feedbackDao().getRecent() to prefs.dismissedAuraSuggestionKeysFlow.first()
    }
    val byKey = feedbackRows.associateBy { it.suggestionKey }
    assertEquals(AuraSuggestionKind.ARTIST_FOCUS.name, byKey["artist_focus_fairouz"]?.suggestionKind)
    assertEquals(AuraSuggestionKind.EMERGING_TASTE_MIX.name, byKey["emerging_taste_cairokee"]?.suggestionKind)
    assertEquals(AuraSuggestionKind.CONTEXTUAL_TIME_MIX.name, byKey["time_mix_EVENING"]?.suggestionKind)
    assertTrue(feedbackRows.none { it.suggestionKind == "SUGGESTION" })
    assertTrue(dismissed.containsAll(setOf("artist_focus_fairouz", "emerging_taste_cairokee", "time_mix_EVENING")))

    store.clear()
    pegelDb.close()
    runBlocking { withTimeoutOrNull(3_000L) { storeJob.cancelAndJoin() } }
  }

  @Test
  fun `2 Feedback changes real suggestion priority ordering and suppresses repeatedly dismissed kinds`() {
    val baseTs = tsDaysAgo(2, 20)
    val t1 = track("t1", "Evening Tune", "Artist Alpha")
    val t2 = track("t2", "Evening Song", "Artist Beta")
    val allTracks = listOf(t1, t2)

    val events = listOf(
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "t1", artist = "Artist Alpha", title = "Evening Tune", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = baseTs, hourOfDay = 20, dayOfWeek = 5, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "t1", artist = "Artist Alpha", title = "Evening Tune", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = baseTs + 1_200_000L, hourOfDay = 20, dayOfWeek = 5, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "t1", artist = "Artist Alpha", title = "Evening Tune", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = baseTs + 2_400_000L, hourOfDay = 20, dayOfWeek = 5, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "t2", artist = "Artist Beta", title = "Evening Song", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = baseTs + 3_600_000L, hourOfDay = 20, dayOfWeek = 5, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "t2", artist = "Artist Beta", title = "Evening Song", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = baseTs + 4_800_000L, hourOfDay = 20, dayOfWeek = 5, isWeekend = false),
    )

    val baseline = AuraPreferenceEngine.generateSuggestions(
      events = events,
      favoriteIds = emptySet(),
      allTracks = allTracks,
      currentBucket = AuraTimeBucket.EVENING,
      nowMs = baseTs + 5_000_000L,
    )
    assertEquals(AuraSuggestionKind.CONTEXTUAL_TIME_MIX, baseline.first().kind)
    assertTrue(baseline.any { it.kind == AuraSuggestionKind.ARTIST_FOCUS })

    // 2 dismissals of CONTEXTUAL_TIME_MIX + 1 acceptance of ARTIST_FOCUS swaps top priority
    val rankingFeedback = listOf(
      AuraFeedbackEntity(suggestionKey = "time_mix_MORNING", suggestionKind = AuraSuggestionKind.CONTEXTUAL_TIME_MIX.name, outcome = AuraFeedbackOutcome.DISMISSED.name, timestampMs = baseTs),
      AuraFeedbackEntity(suggestionKey = "time_mix_NIGHT", suggestionKind = AuraSuggestionKind.CONTEXTUAL_TIME_MIX.name, outcome = AuraFeedbackOutcome.DISMISSED.name, timestampMs = baseTs + 10_000L),
      AuraFeedbackEntity(suggestionKey = "artist_focus_other", suggestionKind = AuraSuggestionKind.ARTIST_FOCUS.name, outcome = AuraFeedbackOutcome.ACCEPTED.name, timestampMs = baseTs + 20_000L),
    )
    val reRanked = AuraPreferenceEngine.generateSuggestions(
      events = events,
      favoriteIds = emptySet(),
      allTracks = allTracks,
      currentBucket = AuraTimeBucket.EVENING,
      feedback = rankingFeedback,
      nowMs = baseTs + 5_000_000L,
    )
    assertEquals(AuraSuggestionKind.ARTIST_FOCUS, reRanked.first().kind)

    // 3 net dismissals suppress CONTEXTUAL_TIME_MIX even for a different bucket key
    val suppressingFeedback = rankingFeedback + AuraFeedbackEntity(
      suggestionKey = "time_mix_AFTERNOON",
      suggestionKind = AuraSuggestionKind.CONTEXTUAL_TIME_MIX.name,
      outcome = AuraFeedbackOutcome.DISMISSED.name,
      timestampMs = baseTs + 30_000L,
    )
    val suppressed = AuraPreferenceEngine.generateSuggestions(
      events = events,
      favoriteIds = emptySet(),
      allTracks = allTracks,
      currentBucket = AuraTimeBucket.EVENING,
      feedback = suppressingFeedback,
      nowMs = baseTs + 5_000_000L,
    )
    assertFalse(suppressed.any { it.kind == AuraSuggestionKind.CONTEXTUAL_TIME_MIX })
  }

  @Test
  fun `3 Exploration phase collects events locally without preferences or suggestions and unlocks post-24h only with subsequent evidence`() = runBlocking {
    val storeJob = SupervisorJob()
    val ds = PreferenceDataStoreFactory.create(
      scope = CoroutineScope(storeJob + Dispatchers.IO),
      produceFile = { File(tempFolder.root, "exploration_boundary.preferences_pb") },
    )
    val prefs = UserPreferencesRepository.createForTesting(app, ds, autoMigrate = false)
    val repo = AuraRepository(auraDb, prefs, UnconfinedTestDispatcher())

    val t0 = tsDaysAgo(3, 18)
    prefs.setAuraLearningEnabled(true)
    val persistedStart = repo.ensureExplorationStarted(t0)
    assertEquals(t0, persistedStart)

    val day1Tracks = listOf(track("t1", "Day1 Song", "Day1 Artist"), track("t_skip", "Skipped Song", "Skip Artist"))
    // Record Day-1 listening, skips, and domain updates within first 24 hours
    repeat(3) { idx ->
      repo.handleIncomingEvent(
        SonvaDomainEvent.TrackEndedOrTransitioned(
          trackId = "t1",
          artist = "Day1 Artist",
          title = "Day1 Song",
          listenedMs = 180_000L,
          durationMs = 180_000L,
          completionRatio = 1.0f,
          reason = TransitionReason.COMPLETED,
          timestampMs = t0 + TimeUnit.MINUTES.toMillis((idx * 25).toLong()),
        )
      )
    }
    repeat(2) { idx ->
      repo.handleIncomingEvent(
        SonvaDomainEvent.TrackEndedOrTransitioned(
          trackId = "t_skip",
          artist = "Skip Artist",
          title = "Skipped Song",
          listenedMs = 10_000L,
          durationMs = 180_000L,
          completionRatio = 0.05f,
          reason = TransitionReason.MANUAL_SKIP,
          timestampMs = t0 + TimeUnit.HOURS.toMillis(2) + idx * 30_000L,
        )
      )
    }
    repo.handleIncomingEvent(
      SonvaDomainEvent.CanvasPreferenceUpdated(
        visualizerStyle = VisualizerStyle.RADIAL_PULSE.wireName,
        smoothing = CanvasSmoothingPreset.BALANCED.wireName,
        frequencyTilt = CanvasFrequencyTilt.NEUTRAL.wireName,
        sensitivity = 1.0f,
        refreshRateMode = CanvasRefreshRateMode.ECO_30HZ.wireName,
        trigger = "style_picker",
        timestampMs = t0 + TimeUnit.HOURS.toMillis(4),
      )
    )

    val day1Events = auraDb.eventDao().getRecent()
    assertTrue("Events must still be recorded during exploration", day1Events.size >= 6)

    // Still within 24h (t0 + 23h)
    val insideExplorationNow = t0 + TimeUnit.HOURS.toMillis(23)
    val day1Stats = AuraTimeAnalyzer.analyzeStats(
      events = day1Events,
      sessions = auraDb.sessionDao().getRecent(),
      favoriteIds = emptySet(),
      allTracks = day1Tracks,
      nowMs = insideExplorationNow,
      firstUseTimestampMs = persistedStart,
    )
    assertTrue(day1Stats.isExplorationPhase)
    assertTrue(day1Stats.longTermArtists.isEmpty())
    assertTrue(day1Stats.emergingArtists.isEmpty())
    assertTrue(day1Stats.behavioralShifts.isEmpty())
    assertNull(day1Stats.soundInsight)
    assertNull(day1Stats.canvasInsight)
    assertNull(day1Stats.verseInsight)

    val day1Scores = AuraPreferenceEngine.scoreTracks(
      events = day1Events,
      favoriteIds = emptySet(),
      currentBucket = AuraTimeBucket.EVENING,
      nowMs = insideExplorationNow,
      firstUseTimestampMs = persistedStart,
    )
    assertFalse(day1Scores["t_skip"]?.suppressed == true)
    assertEquals(0f, day1Scores["t1"]?.score)
    assertTrue(
      AuraPreferenceEngine.generateSuggestions(
        events = day1Events,
        favoriteIds = emptySet(),
        allTracks = day1Tracks,
        currentBucket = AuraTimeBucket.EVENING,
        nowMs = insideExplorationNow,
        firstUseTimestampMs = persistedStart,
      ).isEmpty()
    )

    // Crossed 24h (t0 + 25h) WITHOUT any post-24h supporting events -> Day-1 remains low-weight context only
    val post24NoNewNow = t0 + TimeUnit.HOURS.toMillis(25)
    val scoresNoPost = AuraPreferenceEngine.scoreTracks(
      events = day1Events,
      favoriteIds = emptySet(),
      currentBucket = AuraTimeBucket.EVENING,
      nowMs = post24NoNewNow,
      firstUseTimestampMs = persistedStart,
    )
    assertFalse(scoresNoPost["t_skip"]?.suppressed == true)
    assertEquals(0f, scoresNoPost["t1"]?.score)
    assertTrue(
      AuraPreferenceEngine.generateSuggestions(
        events = day1Events,
        favoriteIds = emptySet(),
        allTracks = day1Tracks,
        currentBucket = AuraTimeBucket.EVENING,
        nowMs = post24NoNewNow,
        firstUseTimestampMs = persistedStart,
      ).isEmpty()
    )

    // Add post-24h supporting completions across distinct sessions
    val postSession1 = t0 + TimeUnit.HOURS.toMillis(25)
    val postSession2 = t0 + TimeUnit.HOURS.toMillis(27)
    repo.handleIncomingEvent(
      SonvaDomainEvent.TrackEndedOrTransitioned(
        trackId = "t1",
        artist = "Day1 Artist",
        title = "Day1 Song",
        listenedMs = 180_000L,
        durationMs = 180_000L,
        completionRatio = 1.0f,
        reason = TransitionReason.COMPLETED,
        timestampMs = postSession1,
      )
    )
    repo.handleIncomingEvent(
      SonvaDomainEvent.TrackEndedOrTransitioned(
        trackId = "t1",
        artist = "Day1 Artist",
        title = "Day1 Song",
        listenedMs = 180_000L,
        durationMs = 180_000L,
        completionRatio = 1.0f,
        reason = TransitionReason.COMPLETED,
        timestampMs = postSession2,
      )
    )

    val allEventsAfter = auraDb.eventDao().getRecent()
    val statsAfter = AuraTimeAnalyzer.analyzeStats(
      events = allEventsAfter,
      sessions = auraDb.sessionDao().getRecent(),
      favoriteIds = emptySet(),
      allTracks = day1Tracks,
      nowMs = postSession2 + 60_000L,
      firstUseTimestampMs = persistedStart,
    )
    assertFalse(statsAfter.isExplorationPhase)
    val scoresAfter = AuraPreferenceEngine.scoreTracks(
      events = allEventsAfter,
      favoriteIds = emptySet(),
      currentBucket = AuraTimeBucket.EVENING,
      nowMs = postSession2 + 60_000L,
      firstUseTimestampMs = persistedStart,
    )
    assertTrue((scoresAfter["t1"]?.score ?: 0f) > 0f)
    val suggestionsAfter = AuraPreferenceEngine.generateSuggestions(
      events = allEventsAfter,
      favoriteIds = emptySet(),
      allTracks = day1Tracks,
      currentBucket = AuraTimeBucket.EVENING,
      nowMs = postSession2 + 60_000L,
      firstUseTimestampMs = persistedStart,
    )
    assertTrue(suggestionsAfter.isNotEmpty())

    withTimeoutOrNull(3_000L) { storeJob.cancelAndJoin() }
    Unit
  }

  @Test
  fun `4 Exploration start timestamp persists across repository and process restarts`() = runBlocking {
    val prefsFile = File(tempFolder.root, "restart_exploration.preferences_pb")

    val job1 = SupervisorJob()
    val ds1 = PreferenceDataStoreFactory.create(
      scope = CoroutineScope(job1 + Dispatchers.IO),
      produceFile = { prefsFile },
    )
    val prefs1 = UserPreferencesRepository.createForTesting(app, ds1, autoMigrate = false)
    val repo1 = AuraRepository(auraDb, prefs1, UnconfinedTestDispatcher())
    prefs1.setAuraLearningEnabled(true)
    val originalStart = 1_765_000_000_000L
    val recorded = repo1.ensureExplorationStarted(originalStart)
    assertEquals(originalStart, recorded)
    withTimeoutOrNull(3_000L) { job1.cancelAndJoin() }

    // Simulate process restart with new DataStore + UserPreferencesRepository + AuraRepository on same file
    val job2 = SupervisorJob()
    val ds2 = PreferenceDataStoreFactory.create(
      scope = CoroutineScope(job2 + Dispatchers.IO),
      produceFile = { prefsFile },
    )
    val prefs2 = UserPreferencesRepository.createForTesting(app, ds2, autoMigrate = false)
    val repo2 = AuraRepository(auraDb, prefs2, UnconfinedTestDispatcher())
    val laterCandidate = originalStart + TimeUnit.DAYS.toMillis(5)
    val afterRestart = repo2.ensureExplorationStarted(laterCandidate)
    assertEquals(originalStart, afterRestart)
    assertEquals(originalStart, repo2.firstUseTimestampMsFlow.first())

    withTimeoutOrNull(3_000L) { job2.cancelAndJoin() }
    Unit
  }

  @Test
  fun `5 Single-session burst does NOT promote an artist to emerging interest or EMERGING_TASTE_MIX`() {
    val recentTs = tsDaysAgo(1, 20)
    val burstTrack = track("b1", "Burst Song", "Burst Artist")
    // 5 completions all within 8 minutes (< 15 min SESSION_GAP_MS => single session)
    val events = (0 until 5).map { idx ->
      AuraEventEntity(
        eventType = AuraEventTypes.TRACK_SESSION,
        mediaId = burstTrack.id,
        artist = burstTrack.artist,
        title = burstTrack.title,
        reasonOrDetail = TransitionReason.COMPLETED.name,
        listenedMs = 180_000L,
        durationMs = 180_000L,
        completionRatio = 1.0f,
        timestampMs = recentTs + idx * 120_000L,
        hourOfDay = 20,
        dayOfWeek = 6,
        isWeekend = true,
      )
    }

    val stats = AuraTimeAnalyzer.analyzeStats(
      events = events,
      sessions = emptyList(),
      favoriteIds = emptySet(),
      allTracks = listOf(burstTrack),
      nowMs = recentTs + 600_000L,
    )
    assertFalse(stats.emergingArtists.contains("Burst Artist"))
    assertEquals(AuraTasteStage.TEMPORARY_ACTIVITY, stats.artistTasteStages["Burst Artist"])

    val suggestions = AuraPreferenceEngine.generateSuggestions(
      events = events,
      favoriteIds = emptySet(),
      allTracks = listOf(burstTrack),
      currentBucket = AuraTimeBucket.EVENING,
      nowMs = recentTs + 600_000L,
    )
    assertFalse(suggestions.any { it.kind == AuraSuggestionKind.EMERGING_TASTE_MIX })
  }

  @Test
  fun `6 Multi-session recent interest distinguishes emerging preference from exploration, recent interest, and stable preference`() {
    val firstUse = tsDaysAgo(15, 8)
    val day1Ts = firstUse + TimeUnit.HOURS.toMillis(2)
    val olderStableTs = tsDaysAgo(10, 9)
    val emergingSession1 = tsDaysAgo(2, 20)
    val emergingSession2 = emergingSession1 + TimeUnit.MINUTES.toMillis(30)
    val burstTs = tsDaysAgo(1, 21)

    val stableTrack = track("s1", "Anchor Song", "Anchor Artist")
    val emergingTrack = track("e1", "Rising Song", "Rising Artist")
    val burstTrack = track("r1", "Fresh Song", "Recent Only Artist")
    val engagedTrack = track("q1", "Engaged Song", "Engaged Recent Artist")
    val day1OnlyTrack = track("x1", "Day1 Song", "Day1 Only Artist")
    val allTracks = listOf(stableTrack, emergingTrack, burstTrack, engagedTrack, day1OnlyTrack)

    val events = listOf(
      // Day-1 exploration-only artist
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "x1", artist = "Day1 Only Artist", title = "Day1 Song", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = day1Ts, hourOfDay = 10, dayOfWeek = 2, isWeekend = false),
      // Stable older artist (5 plays across older sessions)
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "s1", artist = "Anchor Artist", title = "Anchor Song", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = olderStableTs, hourOfDay = 9, dayOfWeek = 3, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "s1", artist = "Anchor Artist", title = "Anchor Song", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = olderStableTs + 1_200_000L, hourOfDay = 9, dayOfWeek = 3, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "s1", artist = "Anchor Artist", title = "Anchor Song", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = olderStableTs + 2_400_000L, hourOfDay = 9, dayOfWeek = 3, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "s1", artist = "Anchor Artist", title = "Anchor Song", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = olderStableTs + 86_400_000L, hourOfDay = 9, dayOfWeek = 4, isWeekend = false),
      // Emerging artist across 2 distinct recent sessions (> 15 min apart)
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "e1", artist = "Rising Artist", title = "Rising Song", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = emergingSession1, hourOfDay = 20, dayOfWeek = 5, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "e1", artist = "Rising Artist", title = "Rising Song", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = emergingSession2, hourOfDay = 20, dayOfWeek = 5, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "e1", artist = "Rising Artist", title = "Rising Song", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = emergingSession2 + 1_200_000L, hourOfDay = 21, dayOfWeek = 5, isWeekend = false),
      // Shallow single-session recent burst without qualitative depth -> TEMPORARY_ACTIVITY
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "r1", artist = "Recent Only Artist", title = "Fresh Song", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = burstTs, hourOfDay = 21, dayOfWeek = 6, isWeekend = true),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "r1", artist = "Recent Only Artist", title = "Fresh Song", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = burstTs + 120_000L, hourOfDay = 21, dayOfWeek = 6, isWeekend = true),
      // Engaged recent single play backed by Verse engagement -> RECENT_INTEREST
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "q1", artist = "Engaged Recent Artist", title = "Engaged Song", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = burstTs + 180_000L, hourOfDay = 21, dayOfWeek = 6, isWeekend = true),
      AuraEventEntity(eventType = AuraEventTypes.VERSE_ACTION, mediaId = "q1", reasonOrDetail = "opened|1|0", timestampMs = burstTs + 190_000L, hourOfDay = 21, dayOfWeek = 6, isWeekend = true),
    )

    val now = burstTs + 600_000L
    val stats = AuraTimeAnalyzer.analyzeStats(
      events = events,
      sessions = emptyList(),
      favoriteIds = emptySet(),
      allTracks = allTracks,
      nowMs = now,
      firstUseTimestampMs = firstUse,
    )
    assertEquals(AuraTasteStage.EXPLORATION, stats.artistTasteStages["Day1 Only Artist"])
    assertEquals(AuraTasteStage.STABLE_PREFERENCE, stats.artistTasteStages["Anchor Artist"])
    assertEquals(AuraTasteStage.EMERGING_REPEATED, stats.artistTasteStages["Rising Artist"])
    assertEquals(AuraTasteStage.TEMPORARY_ACTIVITY, stats.artistTasteStages["Recent Only Artist"])
    assertEquals(AuraTasteStage.RECENT_INTEREST, stats.artistTasteStages["Engaged Recent Artist"])
    assertTrue(stats.emergingArtists.contains("Rising Artist"))
    assertFalse(stats.emergingArtists.contains("Recent Only Artist"))

    val suggestions = AuraPreferenceEngine.generateSuggestions(
      events = events,
      favoriteIds = emptySet(),
      allTracks = allTracks,
      currentBucket = AuraTimeBucket.EVENING,
      nowMs = now,
      firstUseTimestampMs = firstUse,
    )
    assertTrue(suggestions.any { it.kind == AuraSuggestionKind.EMERGING_TASTE_MIX && it.targetArtist == "Rising Artist" })
    assertFalse(suggestions.any { it.kind == AuraSuggestionKind.EMERGING_TASTE_MIX && it.targetArtist == "Recent Only Artist" })
  }

  @Test
  fun `7 Deliberate recent Canvas and Verse changes are protected from historical reversal and adapt only with new post-change evidence`() {
    val firstUse = tsDaysAgo(14, 10)
    val recentChangeTs = tsDaysAgo(0, 18) - TimeUnit.HOURS.toMillis(6)
    val nowDuringCooldown = recentChangeTs + TimeUnit.HOURS.toMillis(6)

    // Historical preference: RADIAL_PULSE & Verse fontScale = 2
    val historicalEvents = (6..9).flatMap { d ->
      val t = tsDaysAgo(d, 20)
      listOf(
        AuraEventEntity(
          eventType = AuraEventTypes.CANVAS_UPDATED,
          reasonOrDetail = "radial_pulse|silky|bass_focus|1.20|eco_30hz|style_picker",
          timestampMs = t,
          hourOfDay = 20,
          dayOfWeek = 3,
          isWeekend = false,
        ),
        AuraEventEntity(
          eventType = AuraEventTypes.VERSE_ACTION,
          mediaId = "t1",
          reasonOrDetail = "font_scale|2",
          timestampMs = t,
          hourOfDay = 20,
          dayOfWeek = 3,
          isWeekend = false,
        ),
      )
    }

    // User intentionally switches Canvas -> LED_MATRIX and Verse -> font_scale 0
    val deliberateChanges = listOf(
      AuraEventEntity(
        eventType = AuraEventTypes.CANVAS_UPDATED,
        reasonOrDetail = "led_matrix|balanced|neutral|1.00|standard_60hz|style_picker",
        timestampMs = recentChangeTs,
        hourOfDay = 12,
        dayOfWeek = 6,
        isWeekend = true,
      ),
      AuraEventEntity(
        eventType = AuraEventTypes.VERSE_ACTION,
        mediaId = "t1",
        reasonOrDetail = "font_scale|0",
        timestampMs = recentChangeTs,
        hourOfDay = 12,
        dayOfWeek = 6,
        isWeekend = true,
      ),
    )

    val combined = historicalEvents + deliberateChanges
    val statsCooldown = AuraTimeAnalyzer.analyzeStats(
      events = combined,
      sessions = emptyList(),
      nowMs = nowDuringCooldown,
      firstUseTimestampMs = firstUse,
    )
    assertEquals(VisualizerStyle.LED_MATRIX, statsCooldown.canvasInsight?.preferredStyle)
    assertEquals(0, statsCooldown.verseInsight?.preferredFontScaleLevel)

    val insightsCooldown = AuraPreferenceEngine.synthesizeUnifiedInsights(
      events = combined,
      stats = statsCooldown,
      suggestions = emptyList(),
      visibleVideos = emptyList(),
      hiddenVideoIds = emptySet(),
      activeDevice = null,
      savedDevices = emptyList(),
      currentSoundState = SoundState(),
      activeProfileId = null,
      currentVisualizerStyle = VisualizerStyle.LED_MATRIX,
      currentCanvasSettings = CanvasSettings(),
      currentVerseFontScale = 0,
      dismissedKeys = emptySet(),
      learningEnabled = true,
      nowMs = nowDuringCooldown,
      firstUseTimestampMs = firstUse,
    )
    assertNull(insightsCooldown.canvasRecommendation)
    assertNull(insightsCooldown.verseRecommendation)

    // Even after 48h cooldown passes, pre-change history alone must not counter user's latest choice
    val afterCooldownNoNew = recentChangeTs + TimeUnit.HOURS.toMillis(60)
    val statsAfterCooldown = AuraTimeAnalyzer.analyzeStats(
      events = combined,
      sessions = emptyList(),
      nowMs = afterCooldownNoNew,
      firstUseTimestampMs = firstUse,
    )
    val insightsNoNew = AuraPreferenceEngine.synthesizeUnifiedInsights(
      events = combined,
      stats = statsAfterCooldown,
      suggestions = emptyList(),
      visibleVideos = emptyList(),
      hiddenVideoIds = emptySet(),
      activeDevice = null,
      savedDevices = emptyList(),
      currentSoundState = SoundState(),
      activeProfileId = null,
      currentVisualizerStyle = VisualizerStyle.LED_MATRIX,
      currentCanvasSettings = CanvasSettings(),
      currentVerseFontScale = 0,
      dismissedKeys = emptySet(),
      learningEnabled = true,
      nowMs = afterCooldownNoNew,
      firstUseTimestampMs = firstUse,
    )
    assertNull(insightsNoNew.canvasRecommendation)
    assertNull(insightsNoNew.verseRecommendation)

    // Once new post-change behavioral evidence accumulates after cooldown, recommendations recover
    val postChangeEvidence = combined + listOf(
      AuraEventEntity(
        eventType = AuraEventTypes.CANVAS_UPDATED,
        reasonOrDetail = "spectrum_bars|silky|vocal_clarity|1.10|eco_30hz|style_picker",
        timestampMs = afterCooldownNoNew - 60_000L,
        hourOfDay = 20,
        dayOfWeek = 1,
        isWeekend = false,
      ),
      AuraEventEntity(
        eventType = AuraEventTypes.CANVAS_UPDATED,
        reasonOrDetail = "spectrum_bars|silky|vocal_clarity|1.10|eco_30hz|style_picker",
        timestampMs = afterCooldownNoNew - 30_000L,
        hourOfDay = 20,
        dayOfWeek = 1,
        isWeekend = false,
      ),
      AuraEventEntity(
        eventType = AuraEventTypes.VERSE_ACTION,
        mediaId = "t2",
        reasonOrDetail = "font_scale|1",
        timestampMs = afterCooldownNoNew - 60_000L,
        hourOfDay = 20,
        dayOfWeek = 1,
        isWeekend = false,
      ),
      AuraEventEntity(
        eventType = AuraEventTypes.VERSE_ACTION,
        mediaId = "t2",
        reasonOrDetail = "font_scale|1",
        timestampMs = afterCooldownNoNew - 30_000L,
        hourOfDay = 20,
        dayOfWeek = 1,
        isWeekend = false,
      ),
    )

    val statsRecovered = AuraTimeAnalyzer.analyzeStats(
      events = postChangeEvidence,
      sessions = emptyList(),
      nowMs = afterCooldownNoNew,
      firstUseTimestampMs = firstUse,
    )
    val insightsRecovered = AuraPreferenceEngine.synthesizeUnifiedInsights(
      events = postChangeEvidence,
      stats = statsRecovered,
      suggestions = emptyList(),
      visibleVideos = emptyList(),
      hiddenVideoIds = emptySet(),
      activeDevice = null,
      savedDevices = emptyList(),
      currentSoundState = SoundState(),
      activeProfileId = null,
      currentVisualizerStyle = VisualizerStyle.LED_MATRIX,
      currentCanvasSettings = CanvasSettings(),
      currentVerseFontScale = 0,
      dismissedKeys = emptySet(),
      learningEnabled = true,
      nowMs = afterCooldownNoNew,
      firstUseTimestampMs = firstUse,
    )
    assertEquals(VisualizerStyle.SPECTRUM_BARS, insightsRecovered.canvasRecommendation?.targetStyle)
    assertEquals(1, insightsRecovered.verseRecommendation?.targetFontScaleLevel)
  }

  @Test
  fun `8 Learning toggle, clearAllAuraData exploration reset, and Hidden Vault exclusion remain intact`() = runBlocking {
    val job = SupervisorJob()
    val ds = PreferenceDataStoreFactory.create(
      scope = CoroutineScope(job + Dispatchers.IO),
      produceFile = { File(tempFolder.root, "privacy_p0.preferences_pb") },
    )
    val prefs = UserPreferencesRepository.createForTesting(app, ds, autoMigrate = false)
    val repo = AuraRepository(auraDb, prefs, UnconfinedTestDispatcher())

    // Disabling learning avoids initializing exploration timestamp and ignores events
    repo.setLearningEnabled(false)
    assertNull(repo.ensureExplorationStarted(1_765_000_000_000L))
    assertNull(repo.firstUseTimestampMsFlow.first())

    repo.handleIncomingEvent(
      SonvaDomainEvent.TrackEndedOrTransitioned(
        trackId = "ignored_1",
        artist = "Ignored Artist",
        title = "Ignored Song",
        listenedMs = 180_000L,
        durationMs = 180_000L,
        completionRatio = 1.0f,
        reason = TransitionReason.COMPLETED,
        timestampMs = tsDaysAgo(1, 20),
      )
    )
    assertEquals(0, auraDb.eventDao().count())

    // Enable learning, seed data + exploration start + feedback, then clearAllAuraData
    val firstUse = tsDaysAgo(5, 10)
    assertEquals(firstUse, prefs.ensureAuraFirstUseTimestamp(firstUse))
    repo.setLearningEnabled(true)
    assertEquals(firstUse, repo.ensureExplorationStarted(firstUse))
    repo.dismissSuggestion("artist_focus_test", AuraSuggestionKind.ARTIST_FOCUS.name)

    val visibleVid = video("v_pub", "Public Video")
    val secretVid = video("v_vault", "Vault Secret Video")
    val events = listOf(
      AuraEventEntity(eventType = AuraEventTypes.VIDEO_SESSION, mediaId = "v_pub", title = "Public Video", reasonOrDetail = "COMPLETED", pauseOrigin = "REWATCH", listenedMs = 90_000L, durationMs = 120_000L, completionRatio = 0.85f, timestampMs = tsDaysAgo(1, 20), hourOfDay = 20, dayOfWeek = 6, isWeekend = true),
      AuraEventEntity(eventType = AuraEventTypes.VIDEO_SESSION, mediaId = "v_vault", title = "Vault Secret Video", reasonOrDetail = "COMPLETED", pauseOrigin = "REWATCH", listenedMs = 90_000L, durationMs = 120_000L, completionRatio = 0.85f, timestampMs = tsDaysAgo(1, 20), hourOfDay = 20, dayOfWeek = 6, isWeekend = true),
    )
    val stats = AuraTimeAnalyzer.analyzeStats(events, emptyList(), nowMs = tsDaysAgo(0, 20), firstUseTimestampMs = firstUse)
    val insights = AuraPreferenceEngine.synthesizeUnifiedInsights(
      events = events,
      stats = stats,
      suggestions = emptyList(),
      visibleVideos = listOf(visibleVid, secretVid),
      hiddenVideoIds = setOf("v_vault"),
      activeDevice = null,
      savedDevices = emptyList(),
      currentSoundState = SoundState(),
      activeProfileId = null,
      currentVisualizerStyle = VisualizerStyle.LED_MATRIX,
      currentCanvasSettings = CanvasSettings(),
      currentVerseFontScale = 1,
      dismissedKeys = emptySet(),
      learningEnabled = true,
      nowMs = tsDaysAgo(0, 20),
      firstUseTimestampMs = firstUse,
    )
    assertEquals(listOf("v_pub"), insights.videoRecommendations.map { it.videoId })

    repo.clearAllAuraData()
    assertEquals(0, auraDb.eventDao().count())
    assertEquals(0, auraDb.feedbackDao().getRecent().size)
    assertTrue(prefs.dismissedAuraSuggestionKeysFlow.first().isEmpty())
    assertNull(repo.firstUseTimestampMsFlow.first())
    assertTrue(prefs.auraLearningEnabledFlow.first())

    withTimeoutOrNull(3_000L) { job.cancelAndJoin() }
    Unit
  }
}

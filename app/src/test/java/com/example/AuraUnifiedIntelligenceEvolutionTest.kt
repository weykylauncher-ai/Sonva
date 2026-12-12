package com.example

import android.app.Application
import android.os.Looper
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
import com.example.data.aura.AuraPreferenceEngine
import com.example.data.aura.AuraPredictionKind
import com.example.data.aura.AuraPredictiveEngine
import com.example.data.aura.AuraRepository
import com.example.data.aura.AuraRestraintReason
import com.example.data.aura.AuraSessionMomentum
import com.example.data.aura.AuraStatsSnapshot
import com.example.data.aura.AuraSuggestion
import com.example.data.aura.AuraSuggestionKind
import com.example.data.aura.AuraTasteStage
import com.example.data.aura.AuraTimeAnalyzer
import com.example.data.aura.AuraTimeBucket
import com.example.data.aura.UnifiedBehavioralModel
import com.example.data.model.AppLanguage
import com.example.data.model.AudioTrack
import com.example.data.model.SonvaThemeMode
import com.example.data.model.VideoItem
import com.example.data.pegel.PegelProfile
import com.example.data.pegel.PegelSettingsStore
import com.example.data.pegel.SonvaPegelDatabase
import com.example.data.pegel.SonvaPegelRepository
import com.example.data.preferences.UserPreferencesRepository
import com.example.playback.EchoAdaptivePrefs
import com.example.playback.device.DeviceKind
import com.example.playback.device.OutputDevice
import com.example.playback.events.TransitionReason
import com.example.playback.pegel.ReverbRoom
import com.example.playback.pegel.SoundState
import com.example.ui.screens.AuraProfileScreen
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
import org.junit.Assert.assertNotNull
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
class AuraUnifiedIntelligenceEvolutionTest {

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

  private fun track(
    id: String,
    title: String = "Song $id",
    artist: String = "Artist $id",
    album: String = "Album",
  ) = AudioTrack(
    id = id,
    uri = "content://media/external/audio/media/$id",
    title = title,
    artist = artist,
    album = album,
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
  fun `1 Unified Behavioral Model discovers cross-domain links and excludes Hidden Vault videos`() {
    val firstUse = tsDaysAgo(10, 9)
    val s1 = tsDaysAgo(4, 20)
    val s2 = tsDaysAgo(2, 20)
    val headphones = OutputDevice(key = "bt_sony", label = "Sony WH-1000XM5", kind = DeviceKind.BLUETOOTH)
    val tracks = listOf(
      track("t1", "Nocturne", "Artist One"),
    )
    val visibleVideos = listOf(video("vis_1", "Live Concert"))
    val hiddenIds = setOf("vault_secret_1")

    val events = listOf(
      // Session 1 co-occurrence: Artist One + Profile 42 on bt_sony + Verse + Visible Video + Hidden Video
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "t1", artist = "Artist One", title = "Nocturne", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 190_000L, durationMs = 190_000L, completionRatio = 1.0f, timestampMs = s1, hourOfDay = 20, dayOfWeek = 3, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.PROFILE_APPLIED, reasonOrDetail = "Studio Warmth", deviceKey = "bt_sony", profileId = 42L, timestampMs = s1 + 120_000L, hourOfDay = 20, dayOfWeek = 3, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.VERSE_ACTION, mediaId = "t1", reasonOrDetail = "opened|1|0", timestampMs = s1 + 180_000L, hourOfDay = 20, dayOfWeek = 3, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.VIDEO_SESSION, mediaId = "vis_1", title = "Live Concert", reasonOrDetail = "COMPLETED", listenedMs = 120_000L, durationMs = 120_000L, completionRatio = 1.0f, timestampMs = s1 + 240_000L, hourOfDay = 20, dayOfWeek = 3, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.VIDEO_SESSION, mediaId = "vault_secret_1", title = "Secret", reasonOrDetail = "COMPLETED", listenedMs = 120_000L, durationMs = 120_000L, completionRatio = 1.0f, timestampMs = s1 + 300_000L, hourOfDay = 20, dayOfWeek = 3, isWeekend = false),

      // Session 2 (>24h later) co-occurrence confirming multi-session links
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "t1", artist = "Artist One", title = "Nocturne", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 190_000L, durationMs = 190_000L, completionRatio = 1.0f, timestampMs = s2, hourOfDay = 20, dayOfWeek = 5, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.PROFILE_APPLIED, reasonOrDetail = "Studio Warmth", deviceKey = "bt_sony", profileId = 42L, timestampMs = s2 + 120_000L, hourOfDay = 20, dayOfWeek = 5, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.VERSE_ACTION, mediaId = "t1", reasonOrDetail = "opened|1|0", timestampMs = s2 + 180_000L, hourOfDay = 20, dayOfWeek = 5, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.VIDEO_SESSION, mediaId = "vis_1", title = "Live Concert", reasonOrDetail = "COMPLETED", listenedMs = 120_000L, durationMs = 120_000L, completionRatio = 1.0f, timestampMs = s2 + 240_000L, hourOfDay = 20, dayOfWeek = 5, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.VIDEO_SESSION, mediaId = "vault_secret_1", title = "Secret", reasonOrDetail = "COMPLETED", listenedMs = 120_000L, durationMs = 120_000L, completionRatio = 1.0f, timestampMs = s2 + 300_000L, hourOfDay = 20, dayOfWeek = 5, isWeekend = false),
    )

    val modelState = UnifiedBehavioralModel.build(
      events = events,
      allTracks = tracks,
      activeDevice = headphones,
      activeTrack = tracks.first(),
      hiddenVideoIds = hiddenIds,
      nowMs = s2 + 600_000L,
      firstUseTimestampMs = firstUse,
    )

    assertTrue(modelState.crossDomainLinks.any { it.sourceDomain == "DEVICE" && it.sourceKey == "bt_sony" && it.targetDomain == "RESONANCE_PROFILE" && it.targetKey == "42" })
    assertTrue(modelState.crossDomainLinks.any { it.sourceDomain == "ARTIST" && it.sourceKey == "Artist One" && it.targetDomain == "VERSE" })
    assertTrue(modelState.crossDomainLinks.any { it.sourceDomain == "ARTIST" && it.sourceKey == "Artist One" && it.targetDomain == "VIDEO" && it.targetKey == "vis_1" })
    assertFalse(modelState.crossDomainLinks.any { it.targetKey == "vault_secret_1" })

    val predictions = AuraPredictiveEngine.predict(
      modelState = modelState,
      events = events,
      favoriteIds = emptySet(),
      allTracks = tracks,
      profiles = listOf(PegelProfile(id = 42L, name = "Studio Warmth", state = SoundState(), updatedAt = s2)),
      visibleVideos = visibleVideos,
      hiddenVideoIds = hiddenIds,
    )
    assertTrue(predictions.any { it.kind == AuraPredictionKind.NEXT_SOUND_NEED && it.targetId == "42" })
    assertTrue(predictions.any { it.kind == AuraPredictionKind.CROSS_APP_CONTINUITY && it.targetId == "vis_1" })
    assertFalse(predictions.any { it.targetId == "vault_secret_1" })
  }

  @Test
  fun `2 Depth vs repetition classifies recurring habits and separates single-session loops as temporary`() {
    val firstUse = tsDaysAgo(14, 9)
    val now = tsDaysAgo(0, 20)
    val tracks = listOf(
      track("a1", "Deep Song 1", "Depth Artist"),
      track("a2", "Deep Song 2", "Depth Artist"),
      track("loop1", "Shallow Loop", "Loop Artist"),
    )

    val events = listOf(
      // Depth Artist: 3 distinct sessions across 2 days, 2 distinct tracks + Verse open -> RECURRING_HABIT
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "a1", artist = "Depth Artist", title = "Deep Song 1", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 190_000L, durationMs = 190_000L, completionRatio = 1.0f, timestampMs = tsDaysAgo(3, 19), hourOfDay = 19, dayOfWeek = 4, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "a2", artist = "Depth Artist", title = "Deep Song 2", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 190_000L, durationMs = 190_000L, completionRatio = 1.0f, timestampMs = tsDaysAgo(2, 20), hourOfDay = 20, dayOfWeek = 5, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "a2", artist = "Depth Artist", title = "Deep Song 2", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 190_000L, durationMs = 190_000L, completionRatio = 1.0f, timestampMs = tsDaysAgo(1, 20), hourOfDay = 20, dayOfWeek = 6, isWeekend = true),
      AuraEventEntity(eventType = AuraEventTypes.VERSE_ACTION, mediaId = "a1", reasonOrDetail = "opened|1|0", timestampMs = tsDaysAgo(2, 20) + 60_000L, hourOfDay = 20, dayOfWeek = 5, isWeekend = false),

      // Loop Artist: 4 repeats of 1 track in a single 6-minute window without favorites/verse -> TEMPORARY_ACTIVITY
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "loop1", artist = "Loop Artist", title = "Shallow Loop", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = now - 360_000L, hourOfDay = 20, dayOfWeek = 7, isWeekend = true),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "loop1", artist = "Loop Artist", title = "Shallow Loop", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = now - 240_000L, hourOfDay = 20, dayOfWeek = 7, isWeekend = true),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "loop1", artist = "Loop Artist", title = "Shallow Loop", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = now - 120_000L, hourOfDay = 20, dayOfWeek = 7, isWeekend = true),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "loop1", artist = "Loop Artist", title = "Shallow Loop", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = now - 30_000L, hourOfDay = 20, dayOfWeek = 7, isWeekend = true),
    )

    val stats = AuraTimeAnalyzer.analyzeStats(
      events = events,
      sessions = emptyList(),
      allTracks = tracks,
      nowMs = now,
      firstUseTimestampMs = firstUse,
    )
    assertEquals(AuraTasteStage.RECURRING_HABIT, stats.artistTasteStages["Depth Artist"])
    assertEquals(AuraTasteStage.TEMPORARY_ACTIVITY, stats.artistTasteStages["Loop Artist"])
    assertTrue(stats.recurringHabitArtists.contains("Depth Artist"))
    assertFalse(stats.recurringHabitArtists.contains("Loop Artist"))
  }

  @Test
  fun `3 Device-specific DSP overrides static global average and skip fatigue triggers FLOW_RECOVERY_NEED while blocking speculative guesses`() {
    val firstUse = tsDaysAgo(14, 9)
    val now = tsDaysAgo(0, 20)
    val speaker = OutputDevice(key = "speaker", label = "Phone Speaker", kind = DeviceKind.SPEAKER)
    val btBuds = OutputDevice(key = "bt_buds", label = "Pixel Buds", kind = DeviceKind.BLUETOOTH)

    val tracks = listOf(
      track("fav1", "Trusted Song", "Trusted Artist"),
      track("skip1", "Wrong Track 1", "Random Artist"),
      track("skip2", "Wrong Track 2", "Random Artist"),
    )

    val events = listOf(
      // Global speaker adjustments (4x): LARGE_HALL reverb, low bass
      AuraEventEntity(eventType = AuraEventTypes.SOUND_ADJUSTED, deviceKey = "speaker", reasonOrDetail = "none|0.10|0.20|0.10|0.00|100|LARGE_HALL|manual", timestampMs = tsDaysAgo(5, 19), hourOfDay = 19, dayOfWeek = 2, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.SOUND_ADJUSTED, deviceKey = "speaker", reasonOrDetail = "none|0.10|0.20|0.10|0.00|100|LARGE_HALL|manual", timestampMs = tsDaysAgo(4, 19), hourOfDay = 19, dayOfWeek = 3, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.SOUND_ADJUSTED, deviceKey = "speaker", reasonOrDetail = "none|0.10|0.20|0.10|0.00|100|LARGE_HALL|manual", timestampMs = tsDaysAgo(3, 19), hourOfDay = 19, dayOfWeek = 4, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.SOUND_ADJUSTED, deviceKey = "speaker", reasonOrDetail = "none|0.10|0.20|0.10|0.00|100|LARGE_HALL|manual", timestampMs = tsDaysAgo(2, 19), hourOfDay = 19, dayOfWeek = 5, isWeekend = false),

      // bt_buds adjustments across 2 distinct sessions: PLATE reverb + strong bass
      AuraEventEntity(eventType = AuraEventTypes.SOUND_ADJUSTED, deviceKey = "bt_buds", reasonOrDetail = "none|0.75|0.50|0.35|0.00|100|PLATE|manual", timestampMs = tsDaysAgo(2, 20), hourOfDay = 20, dayOfWeek = 5, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.SOUND_ADJUSTED, deviceKey = "bt_buds", reasonOrDetail = "none|0.80|0.55|0.40|0.00|100|PLATE|manual", timestampMs = tsDaysAgo(1, 20), hourOfDay = 20, dayOfWeek = 6, isWeekend = true),

      // Trusted track + recent consecutive manual skips triggering SKIP_FATIGUE
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "fav1", artist = "Trusted Artist", title = "Trusted Song", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 190_000L, durationMs = 190_000L, completionRatio = 1.0f, timestampMs = tsDaysAgo(3, 20), hourOfDay = 20, dayOfWeek = 4, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "fav1", artist = "Trusted Artist", title = "Trusted Song", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 190_000L, durationMs = 190_000L, completionRatio = 1.0f, timestampMs = tsDaysAgo(2, 20), hourOfDay = 20, dayOfWeek = 5, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "skip1", artist = "Random Artist", title = "Wrong Track 1", reasonOrDetail = TransitionReason.MANUAL_SKIP.name, listenedMs = 8_000L, durationMs = 180_000L, completionRatio = 0.04f, timestampMs = now - 120_000L, hourOfDay = 20, dayOfWeek = 7, isWeekend = true),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "skip2", artist = "Random Artist", title = "Wrong Track 2", reasonOrDetail = TransitionReason.MANUAL_SKIP.name, listenedMs = 6_000L, durationMs = 180_000L, completionRatio = 0.03f, timestampMs = now - 60_000L, hourOfDay = 20, dayOfWeek = 7, isWeekend = true),
    )

    val stats = AuraTimeAnalyzer.analyzeStats(
      events = events,
      sessions = emptyList(),
      favoriteIds = setOf("fav1"),
      allTracks = tracks,
      nowMs = now,
      firstUseTimestampMs = firstUse,
      activeDevice = btBuds,
    )
    assertEquals(AuraSessionMomentum.SKIP_FATIGUE, stats.activeContext?.recentSessionMomentum)

    val insights = AuraPreferenceEngine.synthesizeUnifiedInsights(
      events = events,
      stats = stats,
      suggestions = emptyList(),
      visibleVideos = emptyList(),
      hiddenVideoIds = emptySet(),
      activeDevice = btBuds,
      savedDevices = emptyList(),
      currentSoundState = SoundState(reverb = ReverbRoom.NONE, bassStrength = 0f),
      activeProfileId = null,
      currentVisualizerStyle = com.example.data.model.VisualizerStyle.LED_MATRIX,
      currentCanvasSettings = com.example.data.model.CanvasSettings(),
      currentVerseFontScale = 1,
      dismissedKeys = emptySet(),
      learningEnabled = true,
      nowMs = now,
      firstUseTimestampMs = firstUse,
      allTracks = tracks,
    )
    assertNotNull(insights.soundRecommendation)
    assertEquals(ReverbRoom.PLATE, insights.soundRecommendation?.reverbRoom)
    assertTrue((insights.soundRecommendation?.bassStrength ?: 0f) > 0.7f)
    assertTrue(insights.predictions.any { it.kind == AuraPredictionKind.FLOW_RECOVERY_NEED })

    // Verify 1 isolated event does NOT trigger speculative predictions
    val singleEvent = listOf(
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "fav1", artist = "Trusted Artist", title = "Trusted Song", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 190_000L, durationMs = 190_000L, completionRatio = 1.0f, timestampMs = now - 60_000L, hourOfDay = 20, dayOfWeek = 7, isWeekend = true),
    )
    val sparseModel = UnifiedBehavioralModel.build(singleEvent, allTracks = tracks, nowMs = now, firstUseTimestampMs = firstUse)
    val sparsePredictions = AuraPredictiveEngine.predict(sparseModel, singleEvent, emptySet(), tracks)
    assertTrue(sparsePredictions.isEmpty())
    assertNotNull(speaker)
  }

  @Test
  fun `4 Controlled Discovery proposes bridged unfamiliar tracks without auto-promoting and hides under skip fatigue`() {
    val firstUse = tsDaysAgo(14, 9)
    val s1 = tsDaysAgo(3, 20)
    val s2 = tsDaysAgo(1, 20)
    val now = s2 + 300_000L

    val familiar = track("f1", "Known Hit", "Rising Star", album = "Midnight Echoes")
    val freshBridge = track("d1", "Hidden Gem", "Rising Star", album = "Midnight Echoes")
    val albumBridge = track("d2", "Album Companion", "Adjacent Artist", album = "Midnight Echoes")
    val noise = track("n1", "Unrelated Track", "Other Artist", album = "Completely Different")
    val allTracks = listOf(familiar, freshBridge, albumBridge, noise)

    val events = listOf(
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "f1", artist = "Rising Star", title = "Known Hit", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 190_000L, durationMs = 190_000L, completionRatio = 1.0f, timestampMs = s1, hourOfDay = 20, dayOfWeek = 4, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "f1", artist = "Rising Star", title = "Known Hit", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 190_000L, durationMs = 190_000L, completionRatio = 1.0f, timestampMs = s2, hourOfDay = 20, dayOfWeek = 6, isWeekend = true),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "f1", artist = "Rising Star", title = "Known Hit", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 190_000L, durationMs = 190_000L, completionRatio = 1.0f, timestampMs = s2 + 120_000L, hourOfDay = 20, dayOfWeek = 6, isWeekend = true),
    )

    val decision = AuraPreferenceEngine.evaluateDecision(
      events = events,
      favoriteIds = setOf("f1"),
      allTracks = allTracks,
      currentBucket = AuraTimeBucket.EVENING,
      nowMs = now,
      firstUseTimestampMs = firstUse,
    )
    val discovery = decision.suggestions.firstOrNull { it.kind == AuraSuggestionKind.CONTROLLED_DISCOVERY }
    assertNotNull(discovery)
    assertTrue(discovery!!.targetTrackIds.contains("d1"))
    assertTrue(discovery.targetTrackIds.contains("d2"))
    assertFalse(discovery.targetTrackIds.contains("f1"))
    assertFalse(discovery.targetTrackIds.contains("n1"))
    assertTrue(discovery.isDiscovery)

    // Discovery recommendation must NOT automatically mark d2's artist as an established/stable preference
    val statsAfter = AuraTimeAnalyzer.analyzeStats(
      events = events,
      sessions = emptyList(),
      favoriteIds = setOf("f1"),
      allTracks = allTracks,
      nowMs = now,
      firstUseTimestampMs = firstUse,
    )
    assertFalse(statsAfter.longTermArtists.contains("Adjacent Artist"))
    assertFalse(statsAfter.artistTasteStages.containsKey("Adjacent Artist"))

    // Under skip fatigue, controlled discovery must be suppressed
    val fatiguedEvents = events + listOf(
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "n1", artist = "Other Artist", title = "Unrelated Track", reasonOrDetail = TransitionReason.MANUAL_SKIP.name, listenedMs = 7_000L, durationMs = 180_000L, completionRatio = 0.04f, timestampMs = now + 10_000L, hourOfDay = 20, dayOfWeek = 6, isWeekend = true),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "d2", artist = "Adjacent Artist", title = "Album Companion", reasonOrDetail = TransitionReason.MANUAL_SKIP.name, listenedMs = 7_000L, durationMs = 180_000L, completionRatio = 0.04f, timestampMs = now + 20_000L, hourOfDay = 20, dayOfWeek = 6, isWeekend = true),
    )
    val fatiguedDecision = AuraPreferenceEngine.evaluateDecision(
      events = fatiguedEvents,
      favoriteIds = setOf("f1"),
      allTracks = allTracks,
      currentBucket = AuraTimeBucket.EVENING,
      nowMs = now + 30_000L,
      firstUseTimestampMs = firstUse,
    )
    assertFalse(fatiguedDecision.suggestions.any { it.kind == AuraSuggestionKind.CONTROLLED_DISCOVERY })
  }

  @Test
  fun `5 Restraint and recency-weighted feedback intentionally pauses on recent dismissals and decays stale history`() {
    val firstUse = tsDaysAgo(50, 9)
    val now = tsDaysAgo(0, 20)
    val tracks = listOf(
      track("t1", "Song 1", "Anchor"),
      track("t2", "Song 2", "Anchor"),
    )
    val events = listOf(
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "t1", artist = "Anchor", title = "Song 1", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = tsDaysAgo(3, 20), hourOfDay = 20, dayOfWeek = 4, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "t1", artist = "Anchor", title = "Song 1", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = tsDaysAgo(2, 20), hourOfDay = 20, dayOfWeek = 5, isWeekend = false),
      AuraEventEntity(eventType = AuraEventTypes.TRACK_SESSION, mediaId = "t1", artist = "Anchor", title = "Song 1", reasonOrDetail = TransitionReason.COMPLETED.name, listenedMs = 180_000L, durationMs = 180_000L, completionRatio = 1.0f, timestampMs = tsDaysAgo(1, 20), hourOfDay = 20, dayOfWeek = 6, isWeekend = true),
    )

    // 3 consecutive recent dismissals within 6h and 0 accepts -> global FEEDBACK_FATIGUE restraint
    val recentFatigueFeedback = listOf(
      AuraFeedbackEntity(suggestionKey = "k1", suggestionKind = AuraSuggestionKind.ARTIST_FOCUS.name, outcome = AuraFeedbackOutcome.DISMISSED.name, timestampMs = now - TimeUnit.HOURS.toMillis(3)),
      AuraFeedbackEntity(suggestionKey = "k2", suggestionKind = AuraSuggestionKind.CONTEXTUAL_TIME_MIX.name, outcome = AuraFeedbackOutcome.DISMISSED.name, timestampMs = now - TimeUnit.HOURS.toMillis(2)),
      AuraFeedbackEntity(suggestionKey = "k3", suggestionKind = AuraSuggestionKind.CONTROLLED_DISCOVERY.name, outcome = AuraFeedbackOutcome.DISMISSED.name, timestampMs = now - TimeUnit.HOURS.toMillis(1)),
    )
    val restrained = AuraPreferenceEngine.evaluateDecision(
      events = events,
      favoriteIds = setOf("t1"),
      allTracks = tracks,
      currentBucket = AuraTimeBucket.EVENING,
      feedback = recentFatigueFeedback,
      nowMs = now,
      firstUseTimestampMs = firstUse,
    )
    assertTrue(restrained.suggestions.isEmpty())
    assertEquals(AuraRestraintReason.FEEDBACK_FATIGUE, restrained.restraintReason)

    // 3 stale dismissals from 45 days ago decay gracefully so fresh positive evidence can resurface
    val staleFeedback = (0 until 3).map { i ->
      AuraFeedbackEntity(
        suggestionKey = "old_$i",
        suggestionKind = AuraSuggestionKind.CONTEXTUAL_TIME_MIX.name,
        outcome = AuraFeedbackOutcome.DISMISSED.name,
        timestampMs = tsDaysAgo(45, 20) + i * 60_000L,
      )
    }
    val recovered = AuraPreferenceEngine.evaluateDecision(
      events = events,
      favoriteIds = setOf("t1"),
      allTracks = tracks,
      currentBucket = AuraTimeBucket.EVENING,
      feedback = staleFeedback,
      nowMs = now,
      firstUseTimestampMs = firstUse,
    )
    assertEquals(AuraRestraintReason.NONE, recovered.restraintReason)
    assertTrue(recovered.suggestions.any { it.kind == AuraSuggestionKind.CONTEXTUAL_TIME_MIX })
  }

  @Test
  fun `6 UI renders CONTROLLED_DISCOVERY cleanly and clearAllAuraData wipes persisted intelligence`() {
    val storeJob = SupervisorJob()
    val dsScope = CoroutineScope(storeJob + Dispatchers.IO)
    val prefsDs = PreferenceDataStoreFactory.create(
      scope = dsScope,
      produceFile = { File(tempFolder.root, "evolution_ui_prefs.preferences_pb") },
    )
    val pegelDs = PreferenceDataStoreFactory.create(
      scope = dsScope,
      produceFile = { File(tempFolder.root, "evolution_ui_pegel.preferences_pb") },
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
    val vm = ViewModelProvider(
      store,
      viewModelFactory { initializer { SonvaAuraViewModel(app, auraRepo, prefs, pegelRepo) } },
    )[SonvaAuraViewModel::class.java]

    val discoverySug = AuraSuggestion(
      key = "controlled_discovery_artist",
      kind = AuraSuggestionKind.CONTROLLED_DISCOVERY,
      targetTrackIds = listOf("d1"),
      targetArtist = "Rising Star",
      evidenceCount = 2,
      confidencePercent = 72,
      isDiscovery = true,
      contextReason = "Unexplored track by rising artist Rising Star",
    )

    composeRule.setContent {
      SonvaTheme(themeMode = SonvaThemeMode.DARK, language = AppLanguage.EN) {
        AuraProfileScreen(
          learningEnabled = true,
          stats = AuraStatsSnapshot(totalListeningMinutes = 15, totalSessions = 2, completedTracksCount = 3),
          suggestions = listOf(discoverySug),
          onSetLearningEnabled = {},
          onAcceptSuggestion = {},
          onDismissSuggestion = vm::dismissSuggestion,
          onClearAllData = vm::clearAllAuraData,
          onBack = {},
        )
      }
    }

    composeRule.waitForIdle()
    composeRule.onNodeWithTag("aura_suggestion_card_controlled_discovery_artist").assertIsDisplayed()
    composeRule.onNodeWithTag("aura_dismiss_controlled_discovery_artist").performScrollTo().performClick()
    composeRule.waitForIdle()

    composeRule.waitUntil(timeoutMillis = 5_000L) {
      Shadows.shadowOf(Looper.getMainLooper()).idle()
      runBlocking { auraDb.feedbackDao().getRecent().isNotEmpty() }
    }
    val savedFeedback = runBlocking { auraDb.feedbackDao().getRecent().first() }
    assertEquals(AuraSuggestionKind.CONTROLLED_DISCOVERY.name, savedFeedback.suggestionKind)

    vm.clearAllAuraData()
    composeRule.waitUntil(timeoutMillis = 5_000L) {
      Shadows.shadowOf(Looper.getMainLooper()).idle()
      runBlocking {
        auraDb.feedbackDao().getRecent().isEmpty() &&
          prefs.dismissedAuraSuggestionKeysFlow.first().isEmpty()
      }
    }

    store.clear()
    pegelDb.close()
    runBlocking { withTimeoutOrNull(3_000L) { storeJob.cancelAndJoin() } }
  }
}

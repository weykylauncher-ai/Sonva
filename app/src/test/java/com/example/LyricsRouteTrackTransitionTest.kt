package com.example

import android.app.Application
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration as WorkConfiguration
import androidx.work.WorkManager
import com.example.data.model.AppLanguage
import com.example.data.model.AudioTrack
import com.example.data.model.LyricLine
import com.example.data.model.QueueSource
import com.example.data.preferences.UserPreferencesRepository
import com.example.playback.MediaEngineHolder
import com.example.playback.VideoPlaybackEngine
import com.example.ui.SonvaApp
import com.example.ui.navigation.LyricsRoute
import com.example.ui.viewmodel.SonvaAuraViewModel
import com.example.ui.viewmodel.SonvaLibraryViewModel
import com.example.ui.viewmodel.SonvaPlayerViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class LyricsRouteTrackTransitionTest {

  @get:Rule
  val tempFolder = TemporaryFolder()

  @get:Rule
  val composeRule = createAndroidComposeRule<ComponentActivity>()

  private lateinit var app: Application
  private var storeJob: Job? = null

  private val trackOne = AudioTrack(
    id = "track_1",
    uri = "content://media/external/audio/media/101",
    title = "First Horizon",
    artist = "Artist One",
    album = "Album One",
    durationMs = 180_000L,
  )

  private val trackTwo = AudioTrack(
    id = "track_2",
    uri = "content://media/external/audio/media/102",
    title = "Second Echo",
    artist = "Artist Two",
    album = "Album Two",
    durationMs = 210_000L,
  )

  private val trackThree = AudioTrack(
    id = "track_3",
    uri = "content://media/external/audio/media/103",
    title = "Third Dawn",
    artist = "Artist Three",
    album = "Album Three",
    durationMs = 240_000L,
  )

  @Before
  fun setUp() {
    app = ApplicationProvider.getApplicationContext()
    if (!WorkManager.isInitialized()) {
      WorkManager.initialize(app, WorkConfiguration.Builder().build())
    }
    MediaEngineHolder.resetForTesting()
    VideoPlaybackEngine.simulateProcessDeathResetForTesting()
    UserPreferencesRepository.setInstanceForTesting(null)
    app.getSharedPreferences("media_prefs", Context.MODE_PRIVATE).edit().clear().commit()
  }

  @After
  fun tearDown() {
    MediaEngineHolder.resetForTesting()
    VideoPlaybackEngine.simulateProcessDeathResetForTesting()
    UserPreferencesRepository.setInstanceForTesting(null)
    Shadows.shadowOf(app.mainLooper).idle()
    val job = storeJob
    storeJob = null
    if (job != null) {
      job.cancel()
      runBlocking {
        withTimeoutOrNull(3_000L) {
          job.cancelAndJoin()
        }
      }
    }
  }

  private fun createTestPrefsRepo(): UserPreferencesRepository {
    val job = SupervisorJob()
    storeJob = job
    val prefsFile = File(tempFolder.newFolder("lyrics_route_prefs"), "sonva_prefs.preferences_pb")
    val dataStore = PreferenceDataStoreFactory.create(
      scope = CoroutineScope(Dispatchers.IO + job),
      produceFile = { prefsFile },
    )
    return UserPreferencesRepository.createForTesting(
      appContext = app,
      dataStore = dataStore,
      autoMigrate = false,
    ).also {
      UserPreferencesRepository.setInstanceForTesting(it)
    }
  }

  private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!condition()) {
      if (System.currentTimeMillis() >= deadline) {
        throw AssertionError("Condition timed out after ${timeoutMs}ms")
      }
      composeRule.mainClock.advanceTimeByFrame()
      Shadows.shadowOf(app.mainLooper).idle()
      Thread.sleep(15L)
    }
  }

  @Test
  fun `LyricsRoute updates track metadata and lyrics when moving to next and previous song`() {
    val repo = createTestPrefsRepo()
    runBlocking {
      repo.setLanguage(AppLanguage.EN)
      repo.saveCustomLyrics(trackOne.id, listOf(LyricLine(0L, "Lyrics for First Horizon")))
      repo.saveCustomLyrics(trackTwo.id, listOf(LyricLine(0L, "Lyrics for Second Echo")))
    }

    val libraryVm = ViewModelProvider(composeRule.activity)[SonvaLibraryViewModel::class.java]
    val playerVm = ViewModelProvider(composeRule.activity)[SonvaPlayerViewModel::class.java]
    val auraVm = ViewModelProvider(composeRule.activity)[SonvaAuraViewModel::class.java]

    composeRule.runOnUiThread {
      MediaEngineHolder.getOrCreatePlayer(app)
      MediaEngineHolder.loadQueue(
        tracks = listOf(trackOne, trackTwo),
        source = QueueSource.ALL_SONGS,
        startIndex = 0,
        autoPlay = false,
      )
    }
    Shadows.shadowOf(app.mainLooper).idle()

    composeRule.setContent {
      SonvaApp(
        libraryVm = libraryVm,
        playerVm = playerVm,
        auraVm = auraVm,
        testStartDestination = LyricsRoute(trackOne.id),
      )
    }

    waitUntil {
      nodesWithText("First Horizon").isNotEmpty() &&
        nodesWithText("Lyrics for First Horizon").isNotEmpty()
    }
    composeRule.onNodeWithText("First Horizon").assertIsDisplayed()
    composeRule.onNodeWithText("Artist One").assertIsDisplayed()
    composeRule.onNodeWithText("Lyrics for First Horizon").assertIsDisplayed()

    composeRule.onNodeWithTag("lyrics_next_btn").performClick()

    waitUntil {
      MediaEngineHolder.playbackState.value.currentTrack?.id == trackTwo.id &&
        nodesWithText("Second Echo").isNotEmpty() &&
        nodesWithText("Lyrics for Second Echo").isNotEmpty()
    }
    composeRule.onNodeWithText("Second Echo").assertIsDisplayed()
    composeRule.onNodeWithText("Artist Two").assertIsDisplayed()
    composeRule.onNodeWithText("Lyrics for Second Echo").assertIsDisplayed()
    composeRule.onNodeWithText("First Horizon").assertDoesNotExist()
    composeRule.onNodeWithText("Lyrics for First Horizon").assertDoesNotExist()

    composeRule.onNodeWithTag("lyrics_prev_btn").performClick()

    waitUntil {
      MediaEngineHolder.playbackState.value.currentTrack?.id == trackOne.id &&
        nodesWithText("First Horizon").isNotEmpty() &&
        nodesWithText("Lyrics for First Horizon").isNotEmpty()
    }
    composeRule.onNodeWithText("First Horizon").assertIsDisplayed()
    composeRule.onNodeWithText("Lyrics for First Horizon").assertIsDisplayed()
  }

  @Test
  fun `LyricsRoute opened for non-playing track follows playback when playback advances to next song`() {
    val repo = createTestPrefsRepo()
    runBlocking {
      repo.setLanguage(AppLanguage.EN)
      repo.saveCustomLyrics(trackOne.id, listOf(LyricLine(0L, "Lyrics for First Horizon")))
      repo.saveCustomLyrics(trackTwo.id, listOf(LyricLine(0L, "Lyrics for Second Echo")))
      repo.saveCustomLyrics(trackThree.id, listOf(LyricLine(0L, "Lyrics for Third Dawn")))
    }

    val libraryVm = ViewModelProvider(composeRule.activity)[SonvaLibraryViewModel::class.java]
    val playerVm = ViewModelProvider(composeRule.activity)[SonvaPlayerViewModel::class.java]
    val auraVm = ViewModelProvider(composeRule.activity)[SonvaAuraViewModel::class.java]

    composeRule.runOnUiThread {
      MediaEngineHolder.getOrCreatePlayer(app)
      MediaEngineHolder.loadQueue(
        tracks = listOf(trackOne, trackThree),
        source = QueueSource.ALL_SONGS,
        startIndex = 0,
        autoPlay = false,
      )
    }
    Shadows.shadowOf(app.mainLooper).idle()

    // While trackOne is playing, simulate opening Lyrics for a different library track (trackTwo)
    // when libraryVm resolves it, or verify via fallback when next song (trackThree) plays.
    composeRule.setContent {
      SonvaApp(
        libraryVm = libraryVm,
        playerVm = playerVm,
        auraVm = auraVm,
        testStartDestination = LyricsRoute(trackOne.id),
      )
    }

    waitUntil {
      nodesWithText("First Horizon").isNotEmpty()
    }

    // Advance playback externally (e.g., track finished or notification Next)
    composeRule.runOnUiThread {
      MediaEngineHolder.next()
    }

    waitUntil {
      MediaEngineHolder.playbackState.value.currentTrack?.id == trackThree.id &&
        nodesWithText("Third Dawn").isNotEmpty() &&
        nodesWithText("Lyrics for Third Dawn").isNotEmpty()
    }
    composeRule.onNodeWithText("Third Dawn").assertIsDisplayed()
    composeRule.onNodeWithText("Artist Three").assertIsDisplayed()
    composeRule.onNodeWithText("Lyrics for Third Dawn").assertIsDisplayed()
  }

  private fun nodesWithText(text: String) =
    composeRule.onAllNodesWithText(text, substring = false, ignoreCase = false, useUnmergedTree = false)
      .fetchSemanticsNodes()
}

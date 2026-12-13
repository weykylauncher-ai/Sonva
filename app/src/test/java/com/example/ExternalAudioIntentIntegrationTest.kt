package com.example

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration as WorkConfiguration
import androidx.work.WorkManager
import com.example.data.model.AppLanguage
import com.example.data.model.AudioTrack
import com.example.data.model.QueueSource
import com.example.data.preferences.LegacyFlutterPrefsMigrator
import com.example.data.preferences.UserPreferencesRepository
import com.example.playback.ExternalAudioErrorReason
import com.example.playback.ExternalAudioProbeMetadata
import com.example.playback.ExternalAudioResolution
import com.example.playback.ExternalAudioResolver
import com.example.playback.MediaEngineHolder
import com.example.playback.PlaybackService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExternalAudioIntentIntegrationTest {

  @get:Rule
  val tempFolder = TemporaryFolder()

  @get:Rule
  val composeRule = createEmptyComposeRule()

  private lateinit var app: Application
  private var storeJob: Job? = null

  @Before
  fun setUp() {
    app = ApplicationProvider.getApplicationContext()
    if (!WorkManager.isInitialized()) {
      WorkManager.initialize(app, WorkConfiguration.Builder().build())
    }
    MediaEngineHolder.resetForTesting()
    ExternalAudioResolver.metadataProbeForTesting = null
    FakeExternalFilesProvider.reset()
    UserPreferencesRepository.setInstanceForTesting(null)
    app.getSharedPreferences("media_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    app.getSharedPreferences(LegacyFlutterPrefsMigrator.LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .clear()
      .commit()
    Shadows.shadowOf(app).grantPermissions(
      android.Manifest.permission.READ_MEDIA_AUDIO,
      android.Manifest.permission.READ_MEDIA_VIDEO,
      android.Manifest.permission.POST_NOTIFICATIONS,
      android.Manifest.permission.READ_EXTERNAL_STORAGE,
    )
    Robolectric.buildContentProvider(FakeExternalFilesProvider::class.java)
      .create(FakeExternalFilesProvider.AUTHORITY)
  }

  @After
  fun tearDown() {
    ExternalAudioResolver.metadataProbeForTesting = null
    FakeExternalFilesProvider.reset()
    MediaEngineHolder.resetForTesting()
    UserPreferencesRepository.setInstanceForTesting(null)
    Shadows.shadowOf(app.mainLooper).idle()
    val job = storeJob
    storeJob = null
    if (job != null) {
      closeStoreJob(job)
    }
  }

  private fun closeStoreJob(job: Job) {
    job.cancel()
    val drainDeadline = System.currentTimeMillis() + 500L
    while (!job.isCompleted && System.currentTimeMillis() < drainDeadline) {
      Shadows.shadowOf(app.mainLooper).idle()
      Thread.sleep(5L)
    }
    val completed = runBlocking {
      kotlinx.coroutines.withTimeoutOrNull(3_000L) {
        job.cancelAndJoin()
        true
      }
    }
    if (completed != true) {
      throw AssertionError("DataStore storeJob failed to complete cleanly")
    }
  }

  private fun createCompletedUserRepo(
    fileName: String = "external_audio.preferences_pb",
    language: AppLanguage = AppLanguage.AR,
  ): UserPreferencesRepository {
    val storeFile = File(tempFolder.root, fileName)
    val job = SupervisorJob()
    storeJob = job
    val repo = UserPreferencesRepository.createForTesting(
      appContext = app,
      dataStore = PreferenceDataStoreFactory.create(
        scope = CoroutineScope(job + Dispatchers.IO),
      ) { storeFile },
    )
    runBlocking {
      repo.setWelcomeCompleted("Listener", language, 0xFFE86C4AL)
      repo.setMinAudioDurationSec(0)
    }
    UserPreferencesRepository.setInstanceForTesting(repo)
    return repo
  }

  private fun awaitCondition(
    timeoutMs: Long = 5_000L,
    advanceCompose: Boolean = true,
    condition: () -> Boolean,
  ) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!condition() && System.currentTimeMillis() < deadline) {
      Shadows.shadowOf(app.mainLooper).idle()
      if (advanceCompose) {
        composeRule.mainClock.advanceTimeByFrame()
      }
      Thread.sleep(10L)
    }
    assertTrue("Timed out waiting for condition within ${timeoutMs}ms", condition())
  }

  private fun resolvesToMainActivity(uri: Uri, mimeType: String?): Boolean {
    val intent = Intent(Intent.ACTION_VIEW).apply {
      setDataAndType(uri, mimeType)
      addCategory(Intent.CATEGORY_DEFAULT)
    }
    val matches = app.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
    return matches.any {
      it.activityInfo.packageName == app.packageName &&
        it.activityInfo.name == MainActivity::class.java.name
    }
  }

  @Test
  fun `manifest_intent_filter_matches_audio_mime_types_and_schemes_and_excludes_non_audio`() {
    val contentUri = Uri.parse("content://com.android.externalstorage.documents/document/track.mp3")
    val telegramContentUri = Uri.parse("content://org.telegram.messenger.provider/media/voice.ogg")
    val fileUri = Uri.parse("file:///storage/emulated/0/Music/song.flac")

    val supportedAudioMimes = listOf(
      "audio/mpeg",
      "audio/mp4",
      "audio/aac",
      "audio/flac",
      "application/x-flac",
      "audio/ogg",
      "application/ogg",
      "audio/opus",
      "audio/wav",
      "audio/x-wav",
      "audio/amr",
      "audio/3gpp",
      "audio/webm",
      "audio/midi",
      "audio/*",
    )

    supportedAudioMimes.forEach { mime ->
      assertTrue("Expected MainActivity to match content:// for $mime", resolvesToMainActivity(contentUri, mime))
      assertTrue("Expected MainActivity to match Telegram URI for $mime", resolvesToMainActivity(telegramContentUri, mime))
      assertTrue("Expected MainActivity to match file:// for $mime", resolvesToMainActivity(fileUri, mime))
    }

    val unsupportedMimes = listOf(
      "image/png",
      "image/jpeg",
      "video/mp4",
      "application/pdf",
      "text/plain",
    )
    unsupportedMimes.forEach { mime ->
      assertFalse("Did not expect MainActivity to match $mime", resolvesToMainActivity(contentUri, mime))
    }
  }

  @Test
  fun `resolver_handles_temporary_content_uri_telegram_generic_mime_and_errors`() = runBlocking {
    val validFile = File(tempFolder.root, "sample_external.mp3").apply {
      writeBytes(byteArrayOf(0x49, 0x44, 0x33, 0x03, 0x00, 0x00, 0x00))
    }
    val emptyFile = File(tempFolder.root, "empty_external.mp3").apply {
      writeBytes(byteArrayOf())
    }

    val fileManagerUri = Uri.parse("content://${FakeExternalFilesProvider.AUTHORITY}/filemanager/sample_external.mp3")
    val telegramUri = Uri.parse("content://${FakeExternalFilesProvider.AUTHORITY}/telegram/Telegram_Track_09.opus")
    val deniedUri = Uri.parse("content://${FakeExternalFilesProvider.AUTHORITY}/denied/secret.mp3")
    val emptyUri = Uri.parse("content://${FakeExternalFilesProvider.AUTHORITY}/empty/empty_external.mp3")
    val missingUri = Uri.parse("content://${FakeExternalFilesProvider.AUTHORITY}/missing/does_not_exist.mp3")
    val pdfUri = Uri.parse("content://${FakeExternalFilesProvider.AUTHORITY}/docs/notes.pdf")

    FakeExternalFilesProvider.entries[fileManagerUri] = FakeExternalFilesProvider.Entry(
      file = validFile,
      displayName = "sample_external.mp3",
      mimeType = "audio/mpeg",
    )
    FakeExternalFilesProvider.entries[telegramUri] = FakeExternalFilesProvider.Entry(
      file = validFile,
      displayName = "Telegram_Track_09.opus",
      // Simulate Telegram / file managers supplying a generic octet-stream MIME type
      mimeType = "application/octet-stream",
    )
    FakeExternalFilesProvider.entries[deniedUri] = FakeExternalFilesProvider.Entry(
      file = validFile,
      displayName = "secret.mp3",
      mimeType = "audio/mpeg",
      throwSecurity = true,
    )
    FakeExternalFilesProvider.entries[emptyUri] = FakeExternalFilesProvider.Entry(
      file = emptyFile,
      displayName = "empty_external.mp3",
      mimeType = "audio/mpeg",
    )
    FakeExternalFilesProvider.entries[missingUri] = FakeExternalFilesProvider.Entry(
      file = File(tempFolder.root, "deleted.mp3"),
      displayName = "does_not_exist.mp3",
      mimeType = "audio/mpeg",
    )
    FakeExternalFilesProvider.entries[pdfUri] = FakeExternalFilesProvider.Entry(
      file = validFile,
      displayName = "notes.pdf",
      mimeType = "application/pdf",
    )

    ExternalAudioResolver.metadataProbeForTesting = { _, uri, _ ->
      when (uri) {
        fileManagerUri -> ExternalAudioProbeMetadata(
          title = "Desert Dawn",
          artist = "Fayrouz",
          album = "Single",
          durationMs = 215_000L,
          hasAudio = true,
          embeddedArt = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()),
        )
        telegramUri -> ExternalAudioProbeMetadata(
          title = null,
          artist = "",
          album = "",
          durationMs = 94_000L,
          hasAudio = true,
          embeddedArt = null,
        )
        else -> null
      }
    }

    // 1. Valid MP3 content:// URI with ephemeral FLAG_GRANT_READ_URI_PERMISSION
    val okIntent = Intent(Intent.ACTION_VIEW).apply {
      setDataAndType(fileManagerUri, "audio/mpeg")
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val okRes = ExternalAudioResolver.resolve(app, okIntent)
    assertTrue(okRes is ExternalAudioResolution.Success)
    val okTrack = (okRes as ExternalAudioResolution.Success).track
    assertEquals(fileManagerUri.toString(), okTrack.uri)
    assertEquals("Desert Dawn", okTrack.title)
    assertEquals("Fayrouz", okTrack.artist)
    assertEquals(215_000L, okTrack.durationMs)
    assertTrue(okTrack.albumArtUri.startsWith("file://"))
    assertTrue(File(Uri.parse(okTrack.albumArtUri).path!!).exists())

    // 2. Existing library track matching reuses library ID cleanly
    val libraryTrack = AudioTrack(
      id = "lib-42",
      uri = fileManagerUri.toString(),
      title = "Library Title",
      artist = "Library Artist",
      album = "Library Album",
      durationMs = 215_000L,
    )
    val matchedRes = ExternalAudioResolver.resolve(app, okIntent, listOf(libraryTrack))
    assertTrue(matchedRes is ExternalAudioResolution.Success)
    assertTrue((matchedRes as ExternalAudioResolution.Success).matchedLibraryTrack)
    assertEquals("lib-42", matchedRes.track.id)

    // 3. Telegram-like generic octet-stream with .opus display name
    val tgIntent = Intent(Intent.ACTION_VIEW).apply {
      setDataAndType(telegramUri, "application/octet-stream")
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val tgRes = ExternalAudioResolver.resolve(app, tgIntent)
    assertTrue(tgRes is ExternalAudioResolution.Success)
    val tgTrack = (tgRes as ExternalAudioResolution.Success).track
    assertEquals("Telegram_Track_09", tgTrack.title)
    assertEquals(94_000L, tgTrack.durationMs)

    // 4. Permission denied
    val deniedRes = ExternalAudioResolver.resolve(
      app,
      Intent(Intent.ACTION_VIEW).setDataAndType(deniedUri, "audio/mpeg"),
    )
    assertEquals(
      ExternalAudioErrorReason.PERMISSION_DENIED,
      (deniedRes as ExternalAudioResolution.Error).reason,
    )

    // 5. Empty or missing file -> FILE_UNREADABLE
    val emptyRes = ExternalAudioResolver.resolve(
      app,
      Intent(Intent.ACTION_VIEW).setDataAndType(emptyUri, "audio/mpeg"),
    )
    assertEquals(
      ExternalAudioErrorReason.FILE_UNREADABLE,
      (emptyRes as ExternalAudioResolution.Error).reason,
    )
    val missingRes = ExternalAudioResolver.resolve(
      app,
      Intent(Intent.ACTION_VIEW).setDataAndType(missingUri, "audio/mpeg"),
    )
    assertEquals(
      ExternalAudioErrorReason.FILE_UNREADABLE,
      (missingRes as ExternalAudioResolution.Error).reason,
    )

    // 6. Unsupported MIME type -> UNSUPPORTED_FORMAT
    val pdfRes = ExternalAudioResolver.resolve(
      app,
      Intent(Intent.ACTION_VIEW).setDataAndType(pdfUri, "application/pdf"),
    )
    assertEquals(
      ExternalAudioErrorReason.UNSUPPORTED_FORMAT,
      (pdfRes as ExternalAudioResolution.Error).reason,
    )

    // 7. Missing URI -> INVALID_URI
    val noUriRes = ExternalAudioResolver.resolve(app, Intent(Intent.ACTION_VIEW))
    assertEquals(
      ExternalAudioErrorReason.INVALID_URI,
      (noUriRes as ExternalAudioResolution.Error).reason,
    )
  }

  @Test
  fun `cold_launch_warm_new_intent_and_recreate_wire_into_existing_playback_pipeline`() {
    createCompletedUserRepo()

    val mp3File = File(tempFolder.root, "external_mp3.mp3").apply {
      writeBytes(byteArrayOf(0x49, 0x44, 0x33, 0x04, 0x00, 0x00, 0x00))
    }
    val telegramOggFile = File(tempFolder.root, "telegram_voice.ogg").apply {
      writeBytes(byteArrayOf(0x4F, 0x67, 0x67, 0x53, 0x00, 0x02))
    }

    val mp3Uri = Uri.parse("content://${FakeExternalFilesProvider.AUTHORITY}/downloads/Midnight_Sonva.mp3")
    val telegramUri = Uri.parse("content://${FakeExternalFilesProvider.AUTHORITY}/telegram/Voice_Memo.ogg")

    FakeExternalFilesProvider.entries[mp3Uri] = FakeExternalFilesProvider.Entry(
      file = mp3File,
      displayName = "Midnight_Sonva.mp3",
      mimeType = "audio/mpeg",
    )
    FakeExternalFilesProvider.entries[telegramUri] = FakeExternalFilesProvider.Entry(
      file = telegramOggFile,
      displayName = "Voice_Memo.ogg",
      mimeType = "audio/ogg",
    )

    ExternalAudioResolver.metadataProbeForTesting = { _, uri, _ ->
      when (uri) {
        mp3Uri -> ExternalAudioProbeMetadata(
          title = "Midnight Echoes",
          artist = "Sonva External",
          album = "Singles",
          durationMs = 180_000L,
          hasAudio = true,
        )
        telegramUri -> ExternalAudioProbeMetadata(
          title = "Telegram Dispatch",
          artist = "Voice Note",
          album = "Telegram",
          durationMs = 45_000L,
          hasAudio = true,
        )
        else -> null
      }
    }

    Shadows.shadowOf(app).clearStartedServices()
    composeRule.mainClock.autoAdvance = false

    val launchIntent = Intent(Intent.ACTION_VIEW).apply {
      setDataAndType(mp3Uri, "audio/mpeg")
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val controller = Robolectric.buildActivity(MainActivity::class.java, launchIntent).setup()

    // Playback enters SONVA's existing MediaEngineHolder + PlaybackService pipeline immediately
    awaitCondition {
      MediaEngineHolder.playbackState.value.currentTrack?.uri == mp3Uri.toString() &&
        MediaEngineHolder.player?.playWhenReady == true
    }
    val startedService = Shadows.shadowOf(app).nextStartedService
    assertNotNull(startedService)
    assertEquals(PlaybackService::class.java.name, startedService!!.component?.className)
    assertEquals("Midnight Echoes", MediaEngineHolder.playbackState.value.currentTrack?.title)
    assertEquals(QueueSource.UNKNOWN, MediaEngineHolder.currentQueueSource)

    // Completed-welcome launches go straight to HomeRoute, which expands the Full Player overlay
    awaitCondition {
      composeRule.onAllNodesWithTag("music_player_root_dark").fetchSemanticsNodes().isNotEmpty()
    }
    composeRule.mainClock.advanceTimeBy(600L, ignoreFrameDuration = true)
    Shadows.shadowOf(app.mainLooper).idle()
    assertFalse(composeRule.onAllNodesWithText("Midnight Echoes").fetchSemanticsNodes().isEmpty())

    // Warm start: opening another file from Telegram routes through onNewIntent
    val secondIntent = Intent(Intent.ACTION_VIEW).apply {
      setDataAndType(telegramUri, "audio/ogg")
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    controller.newIntent(secondIntent)

    awaitCondition {
      MediaEngineHolder.playbackState.value.currentTrack?.uri == telegramUri.toString() &&
        MediaEngineHolder.player?.playWhenReady == true
    }
    assertEquals("Telegram Dispatch", MediaEngineHolder.playbackState.value.currentTrack?.title)

    // User switches manually to another track; configuration recreate() must NOT replay the old external intent
    val localTrack = AudioTrack(
      id = "local-override-1",
      uri = "content://media/external/audio/media/991",
      title = "Local Override",
      artist = "User",
      album = "Local Album",
      durationMs = 100_000L,
    )
    MediaEngineHolder.loadQueue(listOf(localTrack), QueueSource.ALL_SONGS, 0, autoPlay = false)
    Shadows.shadowOf(app.mainLooper).idle()
    assertEquals("local-override-1", MediaEngineHolder.playbackState.value.currentTrack?.id)

    controller.recreate()
    Shadows.shadowOf(app.mainLooper).idle()
    composeRule.mainClock.advanceTimeByFrame()
    composeRule.mainClock.advanceTimeByFrame()
    assertEquals("local-override-1", MediaEngineHolder.playbackState.value.currentTrack?.id)

    controller.pause().stop().destroy()
  }

  @Test
  fun `invalid_or_denied_external_audio_intent_shows_snackbar_without_crashing`() {
    createCompletedUserRepo(
      fileName = "external_error_snackbar.preferences_pb",
      language = AppLanguage.AR,
    )

    val deniedUri = Uri.parse("content://${FakeExternalFilesProvider.AUTHORITY}/denied/locked_track.mp3")
    FakeExternalFilesProvider.entries[deniedUri] = FakeExternalFilesProvider.Entry(
      file = File(tempFolder.root, "locked.mp3").apply { writeBytes(byteArrayOf(1, 2, 3)) },
      displayName = "locked_track.mp3",
      mimeType = "audio/mpeg",
      throwSecurity = true,
    )

    composeRule.mainClock.autoAdvance = false
    val deniedIntent = Intent(Intent.ACTION_VIEW).apply {
      setDataAndType(deniedUri, "audio/mpeg")
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val controller = Robolectric.buildActivity(MainActivity::class.java, deniedIntent).setup()

    awaitCondition {
      composeRule.onAllNodesWithTag("sonva_external_error_snackbar").fetchSemanticsNodes().isNotEmpty()
    }
    controller.pause().stop().destroy()
  }

  class FakeExternalFilesProvider : ContentProvider() {
    data class Entry(
      val file: File,
      val displayName: String,
      val mimeType: String,
      val throwSecurity: Boolean = false,
    )

    companion object {
      const val AUTHORITY = "com.external.filemanager.provider"
      val entries = mutableMapOf<Uri, Entry>()

      fun reset() {
        entries.clear()
      }
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? {
      val entry = entries[uri] ?: return null
      if (entry.throwSecurity) throw SecurityException("Read grant expired for $uri")
      return entry.mimeType
    }

    override fun query(
      uri: Uri,
      projection: Array<out String>?,
      selection: String?,
      selectionArgs: Array<out String>?,
      sortOrder: String?,
    ): Cursor? {
      val entry = entries[uri] ?: return null
      if (entry.throwSecurity) throw SecurityException("Permission denied querying $uri")
      val cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
      cursor.addRow(arrayOf<Any>(entry.displayName, entry.file.length()))
      return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
      val entry = entries[uri] ?: throw FileNotFoundException("Missing $uri")
      if (entry.throwSecurity) throw SecurityException("Permission denied opening $uri")
      if (!entry.file.exists()) throw FileNotFoundException("Deleted file ${entry.file}")
      return ParcelFileDescriptor.open(entry.file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
      uri: Uri,
      values: ContentValues?,
      selection: String?,
      selectionArgs: Array<out String>?,
    ): Int = 0
  }
}

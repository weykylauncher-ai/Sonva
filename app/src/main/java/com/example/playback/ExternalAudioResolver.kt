package com.example.playback

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.annotation.VisibleForTesting
import com.example.data.model.AudioTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale

enum class ExternalAudioErrorReason {
  INVALID_URI,
  UNSUPPORTED_FORMAT,
  PERMISSION_DENIED,
  FILE_UNREADABLE,
}

sealed interface ExternalAudioResolution {
  data class Success(
    val track: AudioTrack,
    val matchedLibraryTrack: Boolean,
  ) : ExternalAudioResolution

  data class Error(
    val reason: ExternalAudioErrorReason,
    val detail: String? = null,
  ) : ExternalAudioResolution
}

internal data class ExternalAudioProbeMetadata(
  val title: String? = null,
  val artist: String? = null,
  val album: String? = null,
  val durationMs: Long = 0L,
  val hasAudio: Boolean? = null,
  val hasVideo: Boolean? = null,
  val embeddedArt: ByteArray? = null,
)

internal object ExternalAudioResolver {

  val SUPPORTED_CONTAINER_MIME_TYPES: Set<String> = setOf(
    "application/ogg",
    "application/x-ogg",
    "application/flac",
    "application/x-flac",
    "application/mp3",
    "application/x-mp3",
    "application/x-aac",
  )

  val SUPPORTED_AUDIO_EXTENSIONS: Set<String> = setOf(
    "mp3",
    "m4a",
    "aac",
    "flac",
    "ogg",
    "oga",
    "opus",
    "wav",
    "wave",
    "amr",
    "3gp",
    "3gpp",
    "mka",
    "weba",
    "wma",
    "mid",
    "midi",
    "aiff",
    "aif",
    "alac",
    "mp2",
    "mpga",
  )

  @VisibleForTesting
  internal var metadataProbeForTesting: ((Context, Uri, String?) -> ExternalAudioProbeMetadata?)? = null

  fun isExternalAudioIntent(intent: Intent?): Boolean {
    if (intent?.action != Intent.ACTION_VIEW) return false
    return extractUri(intent) != null
  }

  fun extractUri(intent: Intent?): Uri? {
    if (intent == null) return null
    intent.data?.let { return it }
    val clip = intent.clipData ?: return null
    for (i in 0 until clip.itemCount) {
      val uri = clip.getItemAt(i)?.uri
      if (uri != null) return uri
    }
    return null
  }

  fun preserveReadPermissionIfPersistable(context: Context, intent: Intent?) {
    val uri = extractUri(intent) ?: return
    if (uri.scheme?.lowercase(Locale.ROOT) != ContentResolver.SCHEME_CONTENT) return
    val flags = intent?.flags ?: 0
    if ((flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) == 0) return
    runCatching {
      context.contentResolver.takePersistableUriPermission(
        uri,
        Intent.FLAG_GRANT_READ_URI_PERMISSION,
      )
    }
  }

  fun isSupportedAudioMimeType(rawMime: String?): Boolean {
    val mime = normalizeMimeType(rawMime) ?: return false
    if (mime == "audio/*" || mime.startsWith("audio/")) return true
    return mime in SUPPORTED_CONTAINER_MIME_TYPES
  }

  fun isGenericMimeType(rawMime: String?): Boolean {
    val mime = normalizeMimeType(rawMime) ?: return true
    return mime == "*/*" || mime == "application/octet-stream"
  }

  private fun normalizeMimeType(rawMime: String?): String? {
    val trimmed = rawMime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
    return trimmed?.takeIf { it.isNotEmpty() }
  }

  private fun extractFileExtension(vararg candidates: String?): String? {
    for (candidate in candidates) {
      val clean = candidate?.substringBefore('?')?.substringBefore('#')?.trim().orEmpty()
      if (clean.isEmpty()) continue
      val leaf = clean.substringAfterLast('/')
      val dotIdx = leaf.lastIndexOf('.')
      if (dotIdx in 1 until leaf.length - 1) {
        val ext = leaf.substring(dotIdx + 1).trim().lowercase(Locale.ROOT)
        if (ext.isNotEmpty() && ext.length <= 8) {
          return ext
        }
      }
    }
    return null
  }

  suspend fun resolve(
    context: Context,
    intent: Intent,
    libraryTracks: List<AudioTrack> = emptyList(),
  ): ExternalAudioResolution = withContext(Dispatchers.IO) {
    if (intent.action != Intent.ACTION_VIEW) {
      return@withContext ExternalAudioResolution.Error(ExternalAudioErrorReason.INVALID_URI)
    }
    val uri = extractUri(intent)
      ?: return@withContext ExternalAudioResolution.Error(ExternalAudioErrorReason.INVALID_URI)

    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if (scheme != ContentResolver.SCHEME_CONTENT && scheme != ContentResolver.SCHEME_FILE) {
      return@withContext ExternalAudioResolution.Error(
        ExternalAudioErrorReason.UNSUPPORTED_FORMAT,
        detail = "Unsupported URI scheme: $scheme",
      )
    }

    val appCtx = context.applicationContext
    val resolver = appCtx.contentResolver

    val resolverMime = try {
      normalizeMimeType(resolver.getType(uri))
    } catch (se: SecurityException) {
      return@withContext ExternalAudioResolution.Error(
        ExternalAudioErrorReason.PERMISSION_DENIED,
        detail = se.message,
      )
    } catch (_: Throwable) {
      null
    }
    val intentMime = normalizeMimeType(intent.type)
    val effectiveMime = when {
      resolverMime != null && !isGenericMimeType(resolverMime) -> resolverMime
      intentMime != null && !isGenericMimeType(intentMime) -> intentMime
      else -> resolverMime ?: intentMime
    }

    if (effectiveMime != null &&
      !isGenericMimeType(effectiveMime) &&
      !isSupportedAudioMimeType(effectiveMime)
    ) {
      return@withContext ExternalAudioResolution.Error(
        ExternalAudioErrorReason.UNSUPPORTED_FORMAT,
        detail = "Unsupported MIME type: $effectiveMime",
      )
    }

    var displayName = ""
    var sizeBytes = 0L
    var queryTitle = ""
    var queryArtist = ""
    var queryAlbum = ""
    var queryAlbumId = ""
    var queryDurationMs = 0L
    var queryPath: String? = null

    if (scheme == ContentResolver.SCHEME_CONTENT) {
      try {
        resolver.query(uri, null, null, null, null)?.use { cursor ->
          if (cursor.moveToFirst()) {
            val dispIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (dispIdx >= 0) displayName = cursor.getString(dispIdx).orEmpty()
            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
              sizeBytes = cursor.getLong(sizeIdx).coerceAtLeast(0L)
            }
            val titleIdx = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE)
            if (titleIdx >= 0) queryTitle = cursor.getString(titleIdx).orEmpty()
            val artistIdx = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST)
            if (artistIdx >= 0) queryArtist = cursor.getString(artistIdx).orEmpty()
            val albumIdx = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM)
            if (albumIdx >= 0) queryAlbum = cursor.getString(albumIdx).orEmpty()
            val albumIdIdx = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM_ID)
            if (albumIdIdx >= 0 && !cursor.isNull(albumIdIdx)) {
              val rawAlbumId = cursor.getLong(albumIdIdx)
              if (rawAlbumId > 0L) queryAlbumId = rawAlbumId.toString()
            }
            val durIdx = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION)
            if (durIdx >= 0 && !cursor.isNull(durIdx)) {
              queryDurationMs = cursor.getLong(durIdx).coerceAtLeast(0L)
            }
            val dataIdx = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
            if (dataIdx >= 0) queryPath = cursor.getString(dataIdx)?.takeIf { it.isNotBlank() }
          }
        }
      } catch (se: SecurityException) {
        return@withContext ExternalAudioResolution.Error(
          ExternalAudioErrorReason.PERMISSION_DENIED,
          detail = se.message,
        )
      } catch (_: Throwable) {
        // Provider may not implement query(); fall back to Openable/stream checks below.
      }
    } else {
      val path = uri.path?.takeIf { it.isNotBlank() }
        ?: return@withContext ExternalAudioResolution.Error(ExternalAudioErrorReason.INVALID_URI)
      val file = File(path)
      displayName = file.name
      queryPath = path
      sizeBytes = runCatching { if (file.exists()) file.length() else 0L }.getOrDefault(0L)
    }

    val ext = extractFileExtension(displayName, uri.lastPathSegment, uri.path)
    val mimeSupported = isSupportedAudioMimeType(effectiveMime)
    val extSupported = ext != null && ext in SUPPORTED_AUDIO_EXTENSIONS

    if (!mimeSupported && ext != null && !extSupported) {
      return@withContext ExternalAudioResolution.Error(
        ExternalAudioErrorReason.UNSUPPORTED_FORMAT,
        detail = "Unsupported extension .$ext",
      )
    }

    val readCheckError = verifyReadable(resolver, uri, scheme)
    if (readCheckError != null) {
      return@withContext readCheckError
    }

    val probed = probeMetadata(appCtx, uri, queryPath)
    if (!mimeSupported && !extSupported) {
      val confirmedAudio = probed?.hasAudio == true ||
        ((probed?.durationMs ?: 0L) > 0L && probed?.hasVideo != true)
      if (!confirmedAudio) {
        return@withContext ExternalAudioResolution.Error(
          ExternalAudioErrorReason.UNSUPPORTED_FORMAT,
          detail = "No audio stream detected",
        )
      }
    }
    if (probed?.hasVideo == true && probed.hasAudio == false && !mimeSupported) {
      return@withContext ExternalAudioResolution.Error(
        ExternalAudioErrorReason.UNSUPPORTED_FORMAT,
        detail = "File has no audio stream",
      )
    }

    val matchedLibraryTrack = findMatchingLibraryTrack(uri, queryPath, libraryTracks)
    if (matchedLibraryTrack != null) {
      val resolvedArt = matchedLibraryTrack.albumArtUri.ifBlank {
        saveEmbeddedArtToCache(appCtx, matchedLibraryTrack.id, probed?.embeddedArt).orEmpty()
      }
      val merged = matchedLibraryTrack.copy(
        albumArtUri = resolvedArt,
        durationMs = if (matchedLibraryTrack.durationMs > 0L) {
          matchedLibraryTrack.durationMs
        } else {
          (probed?.durationMs ?: queryDurationMs).coerceAtLeast(0L)
        },
      )
      return@withContext ExternalAudioResolution.Success(merged, matchedLibraryTrack = true)
    }

    val trackId = buildExternalTrackId(uri)
    val resolvedDisplayName = displayName.ifBlank {
      uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }.orEmpty()
    }
    val fallbackTitle = resolvedDisplayName
      .substringBeforeLast('.')
      .trim()
      .ifEmpty { resolvedDisplayName.trim() }
      .ifEmpty { "Audio Track" }

    val title = probed?.title?.trim()?.takeIf { it.isNotEmpty() }
      ?: queryTitle.trim().takeIf { it.isNotEmpty() }
      ?: fallbackTitle
    val artist = probed?.artist?.trim()?.takeIf { it.isNotEmpty() }
      ?: queryArtist.trim()
    val album = probed?.album?.trim()?.takeIf { it.isNotEmpty() }
      ?: queryAlbum.trim()
    val durationMs = (probed?.durationMs ?: 0L).takeIf { it > 0L } ?: queryDurationMs
    val savedArtUri = saveEmbeddedArtToCache(appCtx, trackId, probed?.embeddedArt)
      ?: if (queryAlbumId.isNotBlank()) "content://media/external/audio/albumart/$queryAlbumId" else ""

    val track = AudioTrack(
      id = trackId,
      uri = uri.toString(),
      title = title,
      artist = artist,
      album = album,
      albumId = queryAlbumId,
      albumArtUri = savedArtUri,
      durationMs = durationMs.coerceAtLeast(0L),
      displayName = resolvedDisplayName,
      path = queryPath?.takeIf { File(it).exists() },
      dateAddedSec = System.currentTimeMillis() / 1000L,
      sizeBytes = sizeBytes.coerceAtLeast(0L),
    )
    ExternalAudioResolution.Success(track, matchedLibraryTrack = false)
  }

  private fun verifyReadable(
    resolver: ContentResolver,
    uri: Uri,
    scheme: String,
  ): ExternalAudioResolution.Error? {
    if (scheme == ContentResolver.SCHEME_FILE) {
      val path = uri.path?.takeIf { it.isNotBlank() }
        ?: return ExternalAudioResolution.Error(ExternalAudioErrorReason.INVALID_URI)
      val file = File(path)
      if (!file.exists() || !file.isFile) {
        return ExternalAudioResolution.Error(ExternalAudioErrorReason.FILE_UNREADABLE)
      }
      return try {
        FileInputStream(file).use { stream ->
          if (file.length() == 0L || stream.read() == -1) {
            ExternalAudioResolution.Error(ExternalAudioErrorReason.FILE_UNREADABLE)
          } else {
            null
          }
        }
      } catch (se: SecurityException) {
        ExternalAudioResolution.Error(ExternalAudioErrorReason.PERMISSION_DENIED, se.message)
      } catch (t: Throwable) {
        ExternalAudioResolution.Error(ExternalAudioErrorReason.FILE_UNREADABLE, t.message)
      }
    }

    try {
      val afd = try {
        resolver.openAssetFileDescriptor(uri, "r")
      } catch (fnf: FileNotFoundException) {
        // Some virtual/stream ContentProviders only implement openInputStream().
        return verifyReadableViaInputStream(resolver, uri, fallbackError = fnf)
      }
      if (afd != null) {
        afd.use { descriptor ->
          if (descriptor.length == 0L) {
            return ExternalAudioResolution.Error(ExternalAudioErrorReason.FILE_UNREADABLE)
          }
          // For known-size or unknown-length (-1) descriptors, confirm bytes can actually be opened.
          descriptor.createInputStream().use { stream ->
            if (stream.read() == -1) {
              return ExternalAudioResolution.Error(ExternalAudioErrorReason.FILE_UNREADABLE)
            }
          }
          return null
        }
      }
      return verifyReadableViaInputStream(resolver, uri, fallbackError = null)
    } catch (se: SecurityException) {
      return ExternalAudioResolution.Error(ExternalAudioErrorReason.PERMISSION_DENIED, se.message)
    } catch (t: Throwable) {
      return ExternalAudioResolution.Error(ExternalAudioErrorReason.FILE_UNREADABLE, t.message)
    }
  }

  private fun verifyReadableViaInputStream(
    resolver: ContentResolver,
    uri: Uri,
    fallbackError: Throwable?,
  ): ExternalAudioResolution.Error? {
    return try {
      val stream = resolver.openInputStream(uri)
        ?: return ExternalAudioResolution.Error(
          ExternalAudioErrorReason.FILE_UNREADABLE,
          fallbackError?.message,
        )
      stream.use { input ->
        if (input.read() == -1) {
          ExternalAudioResolution.Error(ExternalAudioErrorReason.FILE_UNREADABLE)
        } else {
          null
        }
      }
    } catch (se: SecurityException) {
      ExternalAudioResolution.Error(ExternalAudioErrorReason.PERMISSION_DENIED, se.message)
    } catch (t: Throwable) {
      ExternalAudioResolution.Error(ExternalAudioErrorReason.FILE_UNREADABLE, t.message)
    }
  }

  private fun probeMetadata(
    context: Context,
    uri: Uri,
    localPath: String?,
  ): ExternalAudioProbeMetadata? {
    metadataProbeForTesting?.let { probe ->
      return probe(context, uri, localPath)
    }
    val mmr = MediaMetadataRetriever()
    return try {
      val readableLocal = localPath?.takeIf { File(it).exists() && File(it).canRead() }
      if (readableLocal != null) {
        mmr.setDataSource(readableLocal)
      } else {
        mmr.setDataSource(context, uri)
      }
      val title = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
      val artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
        ?: mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
      val album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
      val durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
        ?.toLongOrNull()
        ?.coerceAtLeast(0L)
        ?: 0L
      val hasAudio = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
        ?.equals("yes", ignoreCase = true)
      val hasVideo = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
        ?.equals("yes", ignoreCase = true)
      val embeddedArt = runCatching { mmr.embeddedPicture }.getOrNull()
      ExternalAudioProbeMetadata(
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
        hasAudio = hasAudio,
        hasVideo = hasVideo,
        embeddedArt = embeddedArt,
      )
    } catch (_: Throwable) {
      null
    } finally {
      runCatching { mmr.release() }
    }
  }

  private fun saveEmbeddedArtToCache(
    context: Context,
    trackId: String,
    bytes: ByteArray?,
  ): String? {
    if (bytes == null || bytes.isEmpty() || trackId.isBlank()) return null
    val artDir = File(context.cacheDir, "album_art").apply { mkdirs() }
    val target = File(artDir, "audio_art_$trackId.jpg")
    val tmp = File(artDir, "audio_art_$trackId.jpg.tmp")
    return try {
      FileOutputStream(tmp).use { it.write(bytes) }
      if (tmp.exists() && tmp.length() > 0L) {
        if (target.exists()) target.delete()
        if (tmp.renameTo(target) || tmp.copyTo(target, overwrite = true).let { true }) {
          Uri.fromFile(target).toString()
        } else {
          null
        }
      } else {
        null
      }
    } catch (_: Throwable) {
      null
    } finally {
      if (tmp.exists()) tmp.delete()
    }
  }

  private fun findMatchingLibraryTrack(
    uri: Uri,
    queryPath: String?,
    libraryTracks: List<AudioTrack>,
  ): AudioTrack? {
    if (libraryTracks.isEmpty()) return null
    val uriStr = uri.toString()
    libraryTracks.firstOrNull { it.uri == uriStr }?.let { return it }

    if (uri.authority == MediaStore.AUTHORITY) {
      val mediaId = runCatching { ContentUris.parseId(uri) }.getOrNull()
      if (mediaId != null && mediaId > 0L) {
        val idStr = mediaId.toString()
        libraryTracks.firstOrNull { it.id == idStr }?.let { return it }
      }
    }

    val normalizedPath = queryPath?.takeIf { it.isNotBlank() }
    if (normalizedPath != null) {
      libraryTracks.firstOrNull { it.path == normalizedPath }?.let { return it }
    }
    return null
  }

  internal fun buildExternalTrackId(uri: Uri): String {
    val digest = MessageDigest.getInstance("SHA-256")
      .digest(uri.toString().toByteArray(Charsets.UTF_8))
    val hex = digest.joinToString("") { "%02x".format(it) }.take(20)
    return "ext_$hex"
  }
}

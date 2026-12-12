package com.example.data.aura

import com.example.data.model.AudioTrack
import com.example.data.model.VisualizerStyle
import com.example.playback.device.OutputDevice
import com.example.playback.events.PauseOrigin
import com.example.playback.events.TransitionReason
import com.example.playback.pegel.ReverbRoom
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

data class ArtistBehavioralProfile(
  val artist: String,
  val completes: Int,
  val postCompletes: Int,
  val recentCompletes: Int,
  val olderCompletes: Int,
  val skips: Int,
  val replays: Int,
  val listenedMs: Long,
  val distinctTracks: Int,
  val distinctSessions: Int,
  val distinctDays: Int,
  val distinctRecentSessions: Int,
  val distinctPostSessions: Int,
  val distinctPostDays: Int,
  val distinctPostRecentSessions: Int,
  val recentWeighted: Float,
  val olderWeighted: Float,
  val engagementDepthScore: Float,
  val stage: AuraTasteStage,
)

data class DeviceSoundPreference(
  val deviceKey: String,
  val reverbRoom: ReverbRoom,
  val avgBassStrength: Float,
  val avgLoudnessStrength: Float,
  val avgVirtualizerStrength: Float,
  val preferredPresetId: String?,
  val sampleCount: Int,
  val distinctSessions: Int,
  val confidencePercent: Int,
)

data class UnifiedBehavioralState(
  val effectiveNowMs: Long,
  val explorationEndMs: Long?,
  val inExploration: Boolean,
  val activeContext: AuraContextualProfile,
  val artistProfiles: Map<String, ArtistBehavioralProfile>,
  val crossDomainLinks: List<AuraCrossDomainLink>,
  val deviceSoundPreferences: Map<String, DeviceSoundPreference>,
  val contextualDestinations: Map<AuraQuickDestination, Int>,
)

/**
 * Unified Behavioral Model connecting Audio, Video (visible-only), Resonance,
 * Canvas, Verse, Echo, Device context, and Navigation into a single coherent representation.
 */
object UnifiedBehavioralModel {

  const val CROSS_DOMAIN_WINDOW_MS = 20L * 60L * 1000L
  const val SESSION_MOMENTUM_WINDOW_MS = 45L * 60L * 1000L

  private fun isUnknownArtist(name: String): Boolean {
    return name.isBlank() ||
      name.equals("Unknown", ignoreCase = true) ||
      name.equals("Unknown Artist", ignoreCase = true) ||
      name.equals("<unknown>", ignoreCase = true)
  }

  fun build(
    events: List<AuraEventEntity>,
    sessions: List<AuraSessionEntity> = emptyList(),
    favoriteIds: Set<String> = emptySet(),
    allTracks: List<AudioTrack> = emptyList(),
    habitStates: List<AuraHabitStateEntity> = emptyList(),
    activeDevice: OutputDevice? = null,
    activeTrack: AudioTrack? = null,
    activeRoute: String? = null,
    hiddenVideoIds: Set<String> = emptySet(),
    nowMs: Long = System.currentTimeMillis(),
    firstUseTimestampMs: Long? = null,
  ): UnifiedBehavioralState {
    val latestTs = events.maxOfOrNull { it.timestampMs } ?: nowMs
    val effectiveNow = maxOf(nowMs, latestTs)
    val explorationEnd = AuraTimeAnalyzer.explorationEndMs(firstUseTimestampMs)
    val inExploration = AuraTimeAnalyzer.isInExplorationPhase(firstUseTimestampMs, effectiveNow)

    val activeContext = buildContextualProfile(
      events = events,
      activeDevice = activeDevice,
      activeTrack = activeTrack,
      activeRoute = activeRoute,
      effectiveNow = effectiveNow,
    )

    val tracksById = allTracks.associateBy { it.id }
    val trackToArtist = hashMapOf<String, String>()
    allTracks.forEach { t ->
      if (!isUnknownArtist(t.artist)) {
        trackToArtist[t.id] = t.artist.trim()
      }
    }

    val favoriteArtists = linkedMapOf<String, Int>()
    favoriteIds.forEach { id ->
      val artist = trackToArtist[id]
      if (!artist.isNullOrBlank()) {
        favoriteArtists[artist] = (favoriteArtists[artist] ?: 0) + 1
      }
    }

    val verseArtists = linkedMapOf<String, Int>()
    val playlistSignalsByArtist = linkedMapOf<String, Int>()

    events.asSequence()
      .filter { it.eventType == AuraEventTypes.TRACK_SESSION && it.mediaId.isNotBlank() && !isUnknownArtist(it.artist) }
      .forEach { ev ->
        trackToArtist.putIfAbsent(ev.mediaId, ev.artist.trim())
      }

    events.forEach { ev ->
      if (ev.eventType == AuraEventTypes.FAVORITE_TOGGLE && ev.reasonOrDetail == "FAV_ON") {
        val artist = trackToArtist[ev.mediaId]
        if (!artist.isNullOrBlank()) {
          favoriteArtists[artist] = (favoriteArtists[artist] ?: 0) + 1
        }
      } else if (ev.eventType == AuraEventTypes.VERSE_ACTION && ev.mediaId.isNotBlank()) {
        val artist = trackToArtist[ev.mediaId]
        if (!artist.isNullOrBlank()) {
          verseArtists[artist] = (verseArtists[artist] ?: 0) + 1
        }
      } else if (ev.eventType == AuraEventTypes.PLAYLIST_ACTION && ev.mediaId.isNotBlank()) {
        val matchedArtist = trackToArtist.values.firstOrNull { it.equals(ev.mediaId, ignoreCase = true) }
        if (!matchedArtist.isNullOrBlank()) {
          playlistSignalsByArtist[matchedArtist] = (playlistSignalsByArtist[matchedArtist] ?: 0) + 1
        }
      }
    }

    val artistProfiles = buildArtistProfiles(
      events = events,
      tracksById = tracksById,
      favoriteArtists = favoriteArtists,
      verseArtists = verseArtists,
      playlistSignalsByArtist = playlistSignalsByArtist,
      habitStates = habitStates,
      effectiveNow = effectiveNow,
      explorationEnd = explorationEnd,
      inExploration = inExploration,
    )

    val crossDomainLinks = if (inExploration) {
      emptyList()
    } else {
      mineCrossDomainLinks(
        events = events,
        tracksById = tracksById,
        hiddenVideoIds = hiddenVideoIds,
        effectiveNow = effectiveNow,
        explorationEnd = explorationEnd,
      )
    }

    val deviceSoundPreferences = if (inExploration) {
      emptyMap()
    } else {
      buildDeviceSoundPreferences(events, effectiveNow, explorationEnd)
    }

    val contextualDestinations = if (inExploration) {
      emptyMap()
    } else {
      computeContextualDestinations(
        events = events,
        activeContext = activeContext,
        explorationEnd = explorationEnd,
      )
    }

    return UnifiedBehavioralState(
      effectiveNowMs = effectiveNow,
      explorationEndMs = explorationEnd,
      inExploration = inExploration,
      activeContext = activeContext,
      artistProfiles = artistProfiles,
      crossDomainLinks = crossDomainLinks,
      deviceSoundPreferences = deviceSoundPreferences,
      contextualDestinations = contextualDestinations,
    )
  }

  private fun buildContextualProfile(
    events: List<AuraEventEntity>,
    activeDevice: OutputDevice?,
    activeTrack: AudioTrack?,
    activeRoute: String?,
    effectiveNow: Long,
  ): AuraContextualProfile {
    val (_, _, isWeekend) = AuraTimeAnalyzer.timeFieldsFor(effectiveNow)
    val bucket = AuraTimeAnalyzer.currentBucket(effectiveNow)

    val recentCutoff = effectiveNow - SESSION_MOMENTUM_WINDOW_MS
    val recentTrackEvents = events.asSequence()
      .filter {
        it.eventType == AuraEventTypes.TRACK_SESSION &&
          it.pauseOrigin != PauseOrigin.FORCED_EXTERNAL.name &&
          it.timestampMs >= recentCutoff
      }
      .sortedBy { it.timestampMs }
      .toList()

    var skipStreak = 0
    var completeStreak = 0
    for (ev in recentTrackEvents.asReversed()) {
      val isSkip = ev.reasonOrDetail == TransitionReason.MANUAL_SKIP.name &&
        ev.completionRatio < AuraPreferenceEngine.MAX_SKIP_RATIO
      val isComplete = ev.reasonOrDetail == TransitionReason.COMPLETED.name ||
        ev.completionRatio >= AuraPreferenceEngine.MIN_COMPLETION_RATIO
      if (isSkip && completeStreak == 0) {
        skipStreak++
      } else if (isComplete && skipStreak == 0) {
        completeStreak++
      } else {
        break
      }
    }

    val momentum = when {
      skipStreak >= 2 -> AuraSessionMomentum.SKIP_FATIGUE
      completeStreak >= 2 -> AuraSessionMomentum.HIGH_ENGAGEMENT
      recentTrackEvents.isNotEmpty() || activeTrack != null -> AuraSessionMomentum.STEADY
      else -> AuraSessionMomentum.IDLE
    }

    val resolvedArtist = activeTrack?.artist?.takeIf { !isUnknownArtist(it) }?.trim()
      ?: recentTrackEvents.lastOrNull()?.artist?.takeIf { !isUnknownArtist(it) }?.trim()

    return AuraContextualProfile(
      timeBucket = bucket,
      isWeekend = isWeekend,
      activeDeviceKey = activeDevice?.key,
      activeDeviceLabel = activeDevice?.label,
      activeTrackId = activeTrack?.id,
      activeArtist = resolvedArtist,
      activeRoute = activeRoute,
      recentSessionMomentum = momentum,
      recentSkipStreak = skipStreak,
      recentCompleteStreak = completeStreak,
    )
  }

  private fun buildArtistProfiles(
    events: List<AuraEventEntity>,
    tracksById: Map<String, AudioTrack>,
    favoriteArtists: Map<String, Int>,
    verseArtists: Map<String, Int>,
    playlistSignalsByArtist: Map<String, Int>,
    habitStates: List<AuraHabitStateEntity>,
    effectiveNow: Long,
    explorationEnd: Long?,
    inExploration: Boolean,
  ): Map<String, ArtistBehavioralProfile> {
    data class MutableArtist(
      var completes: Int = 0,
      var postCompletes: Int = 0,
      var recentCompletes: Int = 0,
      var olderCompletes: Int = 0,
      var skips: Int = 0,
      var replays: Int = 0,
      var listenedMs: Long = 0L,
      var recentInitialWeighted: Float = 0f,
      var recentPostWeighted: Float = 0f,
      var olderInitialWeighted: Float = 0f,
      var olderPostWeighted: Float = 0f,
      val distinctTrackIds: HashSet<String> = HashSet(),
      val completeTimestamps: MutableList<Long> = mutableListOf(),
      val recentCompleteTimestamps: MutableList<Long> = mutableListOf(),
      val postCompleteTimestamps: MutableList<Long> = mutableListOf(),
      val recentPostCompleteTimestamps: MutableList<Long> = mutableListOf(),
    )

    val recentCutoffMs = effectiveNow - AuraTimeAnalyzer.SEVEN_DAYS_MS
    val map = linkedMapOf<String, MutableArtist>()

    events.asSequence()
      .filter {
        it.eventType == AuraEventTypes.TRACK_SESSION &&
          it.pauseOrigin != PauseOrigin.FORCED_EXTERNAL.name
      }
      .forEach { ev ->
        val rawArtist = tracksById[ev.mediaId]?.artist ?: ev.artist
        val artist = rawArtist.trim()
        if (isUnknownArtist(artist)) return@forEach

        val acc = map.getOrPut(artist) { MutableArtist() }
        acc.listenedMs += ev.listenedMs.coerceAtLeast(0L)
        val isComplete = ev.reasonOrDetail == TransitionReason.COMPLETED.name ||
          ev.completionRatio >= AuraPreferenceEngine.MIN_COMPLETION_RATIO
        val isSkip = ev.reasonOrDetail == TransitionReason.MANUAL_SKIP.name &&
          ev.completionRatio < AuraPreferenceEngine.MAX_SKIP_RATIO
        val isReplay = ev.deviceKey == "REPLAY"
        val isInitial = AuraTimeAnalyzer.isInitialExplorationEvent(ev.timestampMs, explorationEnd)
        val isRecent = ev.timestampMs >= recentCutoffMs
        val w = AuraTimeAnalyzer.eventEvidenceWeight(ev.timestampMs, effectiveNow, explorationEnd)

        if (isComplete) {
          acc.completes++
          if (ev.mediaId.isNotBlank()) acc.distinctTrackIds.add(ev.mediaId)
          acc.completeTimestamps.add(ev.timestampMs)
          if (!isInitial) {
            acc.postCompletes++
            acc.postCompleteTimestamps.add(ev.timestampMs)
          }
          val weighted = w * (if (isReplay) 1.35f else 1.0f)
          if (isRecent) {
            acc.recentCompletes++
            acc.recentCompleteTimestamps.add(ev.timestampMs)
            if (isInitial) {
              acc.recentInitialWeighted += weighted
            } else {
              acc.recentPostWeighted += weighted
              acc.recentPostCompleteTimestamps.add(ev.timestampMs)
            }
          } else {
            acc.olderCompletes++
            if (isInitial) {
              acc.olderInitialWeighted += w
            } else {
              acc.olderPostWeighted += w
            }
          }
        } else if (isSkip) {
          acc.skips++
        }
        if (isReplay) acc.replays++
      }

    val anchorByArtist = habitStates
      .filter { it.domain == "artist" }
      .associateBy { it.habitKey.lowercase(Locale.US) }

    val result = linkedMapOf<String, ArtistBehavioralProfile>()
    map.forEach { (artist, acc) ->
      val recentW = min(acc.recentInitialWeighted, AuraTimeAnalyzer.MAX_EXPLORATION_CONTEXT_BONUS) + acc.recentPostWeighted
      val olderW = min(acc.olderInitialWeighted, AuraTimeAnalyzer.MAX_EXPLORATION_CONTEXT_BONUS) + acc.olderPostWeighted
      val distinctSessions = AuraTimeAnalyzer.countDistinctSessions(acc.completeTimestamps)
      val distinctDays = AuraTimeAnalyzer.countDistinctDays(acc.completeTimestamps)
      val distinctRecentSessions = AuraTimeAnalyzer.countDistinctSessions(acc.recentCompleteTimestamps)
      val distinctPostSessions = AuraTimeAnalyzer.countDistinctSessions(acc.postCompleteTimestamps)
      val distinctPostDays = AuraTimeAnalyzer.countDistinctDays(acc.postCompleteTimestamps)
      val distinctPostRecentSessions = AuraTimeAnalyzer.countDistinctSessions(acc.recentPostCompleteTimestamps)

      val favCount = favoriteArtists[artist] ?: 0
      val verseCount = verseArtists[artist] ?: 0
      val playlistCount = playlistSignalsByArtist[artist] ?: 0
      val anchor = anchorByArtist[artist.lowercase(Locale.US)]
      val hasPostMultiSession = explorationEnd == null ||
        (acc.postCompletes >= 2 && (distinctPostSessions >= 2 || distinctPostDays >= 2))

      // Engagement depth differentiates genuine preference from shallow single-track loops
      val depthScore = (
        acc.distinctTrackIds.size * 0.9f +
          distinctSessions * 0.85f +
          distinctDays * 0.7f +
          favCount * 1.4f +
          verseCount * 0.6f +
          playlistCount * 0.8f +
          ((anchor?.longTermScore ?: 0f) * 0.25f) -
          acc.skips * 0.9f
        ).coerceAtLeast(0f)

      val hasQualitativeDepth = acc.distinctTrackIds.size >= 2 ||
        favCount > 0 ||
        verseCount > 0 ||
        playlistCount > 0

      val stage = when {
        inExploration || (explorationEnd != null && acc.postCompletes == 0) -> AuraTasteStage.EXPLORATION
        hasPostMultiSession &&
          acc.skips <= acc.completes &&
          (
            acc.olderCompletes >= 2 ||
              olderW >= 2f ||
              (acc.completes >= 4 && acc.olderCompletes >= 1 && distinctSessions >= 3 && distinctDays >= 2)
            ) -> AuraTasteStage.STABLE_PREFERENCE
        hasPostMultiSession &&
          distinctSessions >= 3 &&
          distinctDays >= 2 &&
          (acc.olderCompletes >= 1 || distinctDays >= 3) &&
          depthScore >= 3.5f &&
          acc.skips <= acc.completes ->
          AuraTasteStage.RECURRING_HABIT
        acc.recentCompletes >= 2 &&
          distinctRecentSessions >= AuraTimeAnalyzer.MIN_EMERGING_DISTINCT_SESSIONS &&
          recentW >= 1.8f &&
          recentW > (olderW * 1.4f + 0.5f) &&
          acc.skips <= acc.completes &&
          (explorationEnd == null || (acc.postCompletes >= 2 && distinctPostRecentSessions >= AuraTimeAnalyzer.MIN_EMERGING_DISTINCT_SESSIONS)) ->
          AuraTasteStage.EMERGING_REPEATED
        acc.completes > 0 && acc.skips < acc.completes && (hasQualitativeDepth || distinctSessions >= 2) ->
          AuraTasteStage.RECENT_INTEREST
        else -> AuraTasteStage.TEMPORARY_ACTIVITY
      }

      result[artist] = ArtistBehavioralProfile(
        artist = artist,
        completes = acc.completes,
        postCompletes = acc.postCompletes,
        recentCompletes = acc.recentCompletes,
        olderCompletes = acc.olderCompletes,
        skips = acc.skips,
        replays = acc.replays,
        listenedMs = acc.listenedMs,
        distinctTracks = acc.distinctTrackIds.size,
        distinctSessions = distinctSessions,
        distinctDays = distinctDays,
        distinctRecentSessions = distinctRecentSessions,
        distinctPostSessions = distinctPostSessions,
        distinctPostDays = distinctPostDays,
        distinctPostRecentSessions = distinctPostRecentSessions,
        recentWeighted = recentW,
        olderWeighted = olderW,
        engagementDepthScore = depthScore,
        stage = stage,
      )
    }
    return result
  }

  private fun mineCrossDomainLinks(
    events: List<AuraEventEntity>,
    tracksById: Map<String, AudioTrack>,
    hiddenVideoIds: Set<String>,
    effectiveNow: Long,
    explorationEnd: Long?,
  ): List<AuraCrossDomainLink> {
    if (events.isEmpty()) return emptyList()
    val sorted = events.sortedBy { it.timestampMs }

    data class LinkAccum(
      val sourceDomain: String,
      val sourceKey: String,
      val targetDomain: String,
      val targetKey: String,
      val targetLabel: String,
      var count: Int = 0,
      var postCount: Int = 0,
      var weightSum: Float = 0f,
      val timestamps: MutableList<Long> = mutableListOf(),
    )

    val links = linkedMapOf<String, LinkAccum>()
    fun recordLink(
      sourceDomain: String,
      sourceKey: String,
      targetDomain: String,
      targetKey: String,
      targetLabel: String,
      timestampMs: Long,
    ) {
      val key = "${sourceDomain}_${sourceKey.lowercase(Locale.US)}__${targetDomain}_${targetKey.lowercase(Locale.US)}"
      val acc = links.getOrPut(key) {
        LinkAccum(sourceDomain, sourceKey, targetDomain, targetKey, targetLabel)
      }
      acc.count++
      if (!AuraTimeAnalyzer.isInitialExplorationEvent(timestampMs, explorationEnd)) {
        acc.postCount++
      }
      acc.weightSum += AuraTimeAnalyzer.eventEvidenceWeight(timestampMs, effectiveNow, explorationEnd)
      acc.timestamps.add(timestampMs)
    }

    val trackEvents = sorted.filter {
      it.eventType == AuraEventTypes.TRACK_SESSION &&
        it.pauseOrigin != PauseOrigin.FORCED_EXTERNAL.name &&
        (it.reasonOrDetail == TransitionReason.COMPLETED.name || it.completionRatio >= 0.5f)
    }
    val profileEvents = sorted.filter { it.eventType == AuraEventTypes.PROFILE_APPLIED && it.profileId != null }
    val soundEvents = sorted.filter { it.eventType == AuraEventTypes.SOUND_ADJUSTED }
    val canvasEvents = sorted.filter { it.eventType == AuraEventTypes.CANVAS_UPDATED }
    val verseEvents = sorted.filter { it.eventType == AuraEventTypes.VERSE_ACTION }
    val videoEvents = sorted.filter {
      it.eventType == AuraEventTypes.VIDEO_SESSION &&
        it.mediaId.isNotBlank() &&
        it.mediaId !in hiddenVideoIds
    }

    // 1. Artist <-> Sound Profile co-occurrence
    profileEvents.forEach { pEv ->
      val pId = pEv.profileId ?: return@forEach
      val pLabel = pEv.reasonOrDetail.ifBlank { "Profile $pId" }
      if (pEv.deviceKey.isNotBlank()) {
        recordLink("DEVICE", pEv.deviceKey, "RESONANCE_PROFILE", pId.toString(), pLabel, pEv.timestampMs)
      }
      val nearestTrack = trackEvents.lastOrNull {
        kotlin.math.abs(it.timestampMs - pEv.timestampMs) <= CROSS_DOMAIN_WINDOW_MS
      }
      val artist = nearestTrack?.let { tracksById[it.mediaId]?.artist ?: it.artist }?.trim()
      if (!artist.isNullOrBlank() && !isUnknownArtist(artist)) {
        recordLink("ARTIST", artist, "RESONANCE_PROFILE", pId.toString(), pLabel, pEv.timestampMs)
      }
    }

    // 2. Device <-> DSP Reverb/Bass co-occurrence
    soundEvents.forEach { sEv ->
      if (sEv.deviceKey.isBlank()) return@forEach
      val parts = sEv.reasonOrDetail.split('|')
      if (parts.size >= 7) {
        val reverb = runCatching { ReverbRoom.valueOf(parts[6]) }.getOrDefault(ReverbRoom.NONE)
        if (reverb != ReverbRoom.NONE) {
          recordLink("DEVICE", sEv.deviceKey, "RESONANCE_REVERB", reverb.name, reverb.name, sEv.timestampMs)
        }
      }
    }

    // 3. Artist <-> Verse lyrics reading co-occurrence
    verseEvents.forEach { vEv ->
      if (vEv.mediaId.isBlank()) return@forEach
      val artist = tracksById[vEv.mediaId]?.artist
        ?: trackEvents.lastOrNull { it.mediaId == vEv.mediaId }?.artist
      if (!artist.isNullOrBlank() && !isUnknownArtist(artist)) {
        recordLink("ARTIST", artist.trim(), "VERSE", "lyrics_open", "Verse Lyrics", vEv.timestampMs)
      }
    }

    // 4. Artist <-> Canvas visualizer style co-occurrence
    canvasEvents.forEach { cEv ->
      val parts = cEv.reasonOrDetail.split('|')
      if (parts.isNotEmpty()) {
        val style = VisualizerStyle.fromWireName(parts[0])
        val nearestTrack = trackEvents.lastOrNull {
          kotlin.math.abs(it.timestampMs - cEv.timestampMs) <= CROSS_DOMAIN_WINDOW_MS
        }
        val artist = nearestTrack?.let { tracksById[it.mediaId]?.artist ?: it.artist }?.trim()
        if (!artist.isNullOrBlank() && !isUnknownArtist(artist)) {
          recordLink("ARTIST", artist, "CANVAS", style.wireName, style.wireName, cEv.timestampMs)
        }
      }
    }

    // 5. Audio Artist <-> Visible Video continuity (same session or shared artist token)
    videoEvents.forEach { vEv ->
      val matchingTrack = trackEvents.lastOrNull { tEv ->
        kotlin.math.abs(tEv.timestampMs - vEv.timestampMs) <= CROSS_DOMAIN_WINDOW_MS
      }
      val artist = matchingTrack?.let { tracksById[it.mediaId]?.artist ?: it.artist }?.trim()
      if (!artist.isNullOrBlank() && !isUnknownArtist(artist)) {
        recordLink(
          "ARTIST",
          artist,
          "VIDEO",
          vEv.mediaId,
          vEv.title.ifBlank { vEv.mediaId },
          vEv.timestampMs,
        )
      }
    }

    return links.entries
      .mapNotNull { (key, acc) ->
        val sessions = AuraTimeAnalyzer.countDistinctSessions(acc.timestamps)
        val hasEnough = if (explorationEnd == null) {
          acc.count >= 2
        } else {
          acc.postCount >= 2 && sessions >= 2
        }
        if (!hasEnough) return@mapNotNull null
        val strength = min(acc.weightSum / 4f, 1.0f)
        val conf = (56 + min(acc.count * 7 + sessions * 6, 38)).coerceIn(56, 94)
        AuraCrossDomainLink(
          key = key,
          sourceDomain = acc.sourceDomain,
          sourceKey = acc.sourceKey,
          targetDomain = acc.targetDomain,
          targetKey = acc.targetKey,
          targetLabel = acc.targetLabel,
          coOccurrenceCount = acc.count,
          distinctSessions = sessions,
          strength = strength,
          confidencePercent = conf,
        )
      }
      .sortedWith(
        compareByDescending<AuraCrossDomainLink> { it.distinctSessions }
          .thenByDescending { it.strength }
          .thenByDescending { it.coOccurrenceCount }
      )
      .take(10)
  }

  private fun buildDeviceSoundPreferences(
    events: List<AuraEventEntity>,
    effectiveNow: Long,
    explorationEnd: Long?,
  ): Map<String, DeviceSoundPreference> {
    val byDevice = events.asSequence()
      .filter { it.eventType == AuraEventTypes.SOUND_ADJUSTED && it.deviceKey.isNotBlank() }
      .groupBy { it.deviceKey }

    val result = linkedMapOf<String, DeviceSoundPreference>()
    byDevice.forEach { (deviceKey, evs) ->
      if (explorationEnd != null && evs.none { !AuraTimeAnalyzer.isInitialExplorationEvent(it.timestampMs, explorationEnd) }) {
        return@forEach
      }
      var bassSum = 0f
      var loudSum = 0f
      var virtSum = 0f
      var wSum = 0f
      val reverbWeights = linkedMapOf<ReverbRoom, Float>()
      val presetWeights = linkedMapOf<String, Float>()
      val timestamps = mutableListOf<Long>()
      var count = 0

      evs.forEach { ev ->
        val parts = ev.reasonOrDetail.split('|')
        if (parts.size >= 7) {
          val preset = parts[0].takeIf { it.isNotBlank() && it != "none" }
          val bass = parts[1].toFloatOrNull() ?: 0f
          val loud = parts[2].toFloatOrNull() ?: 0f
          val virt = parts[3].toFloatOrNull() ?: 0f
          val reverb = runCatching { ReverbRoom.valueOf(parts[6]) }.getOrDefault(ReverbRoom.NONE)
          val w = AuraTimeAnalyzer.eventEvidenceWeight(ev.timestampMs, effectiveNow, explorationEnd)
          bassSum += bass * w
          loudSum += loud * w
          virtSum += virt * w
          wSum += w
          reverbWeights[reverb] = (reverbWeights[reverb] ?: 0f) + w
          if (preset != null) presetWeights[preset] = (presetWeights[preset] ?: 0f) + w
          timestamps.add(ev.timestampMs)
          count++
        }
      }
      if (count > 0 && wSum > 0f) {
        val sessions = AuraTimeAnalyzer.countDistinctSessions(timestamps)
        result[deviceKey] = DeviceSoundPreference(
          deviceKey = deviceKey,
          reverbRoom = reverbWeights.maxByOrNull { it.value }?.key ?: ReverbRoom.NONE,
          avgBassStrength = bassSum / wSum,
          avgLoudnessStrength = loudSum / wSum,
          avgVirtualizerStrength = virtSum / wSum,
          preferredPresetId = presetWeights.maxByOrNull { it.value }?.key,
          sampleCount = count,
          distinctSessions = sessions,
          confidencePercent = (54 + min(count * 8 + sessions * 5, 40)).coerceIn(54, 94),
        )
      }
    }
    return result
  }

  private fun computeContextualDestinations(
    events: List<AuraEventEntity>,
    activeContext: AuraContextualProfile,
    explorationEnd: Long?,
  ): Map<AuraQuickDestination, Int> {
    val scores = linkedMapOf<AuraQuickDestination, Int>()
    events.asSequence()
      .filter { it.eventType == AuraEventTypes.SCREEN_VISIT }
      .forEach { ev ->
        val dest = when (ev.reasonOrDetail) {
          "home_videos", "video" -> AuraQuickDestination.VIDEOS
          "home_songs", "player" -> AuraQuickDestination.SONGS
          "home_artists", "artist_detail" -> AuraQuickDestination.ARTISTS
          "home_playlists", "playlist_detail" -> AuraQuickDestination.PLAYLISTS
          "equalizer" -> AuraQuickDestination.RESONANCE
          else -> null
        } ?: return@forEach

        val isInitial = AuraTimeAnalyzer.isInitialExplorationEvent(ev.timestampMs, explorationEnd)
        val sameBucket = AuraTimeAnalyzer.bucketForHour(ev.hourOfDay) == activeContext.timeBucket
        val sameDayType = ev.isWeekend == activeContext.isWeekend
        val baseWeight = if (isInitial) 1 else 2
        val contextBonus = (if (sameBucket) 2 else 0) + (if (sameDayType) 1 else 0)
        scores[dest] = (scores[dest] ?: 0) + baseWeight + contextBonus
      }
    return scores
  }
}

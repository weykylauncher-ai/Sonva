package com.example.data.aura

import com.example.data.model.AudioTrack
import com.example.data.model.CanvasSettings
import com.example.data.model.VideoItem
import com.example.data.model.VisualizerStyle
import com.example.data.pegel.PegelProfile
import com.example.data.pegel.PegelSavedDevice
import com.example.playback.pegel.SoundState
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

/**
 * Evidence-based Predictive & Controlled Discovery Engine operating strictly over
 * [UnifiedBehavioralState] and local library metadata.
 */
object AuraPredictiveEngine {

  private const val RECENT_PLAY_EXCLUDE_WINDOW_MS = 20L * 60L * 1000L

  fun predict(
    modelState: UnifiedBehavioralState,
    events: List<AuraEventEntity>,
    favoriteIds: Set<String>,
    allTracks: List<AudioTrack>,
    profiles: List<PegelProfile> = emptyList(),
    savedDevices: List<PegelSavedDevice> = emptyList(),
    visibleVideos: List<VideoItem> = emptyList(),
    hiddenVideoIds: Set<String> = emptySet(),
    currentSoundState: SoundState = SoundState(),
    activeProfileId: Long? = null,
    currentVisualizerStyle: VisualizerStyle = VisualizerStyle.LED_MATRIX,
    currentCanvasSettings: CanvasSettings = CanvasSettings(),
    currentVerseFontScale: Int? = null,
    echoAdaptivity: AuraEchoAdaptivity = AuraEchoAdaptivity(),
    trackAffinities: Map<String, TrackAffinityResult> = emptyMap(),
  ): List<AuraPrediction> {
    if (modelState.inExploration) return emptyList()

    val ctx = modelState.activeContext
    val predictions = mutableListOf<AuraPrediction>()
    val profilesById = profiles.associateBy { it.id }
    val explicitBoundProfileId = ctx.activeDeviceKey?.let { key ->
      savedDevices.firstOrNull { it.key == key }?.profileId
    }
    val visibleVideoMap = visibleVideos
      .filter { it.id !in hiddenVideoIds && it.isAccessible }
      .associateBy { it.id }

    // 1. NEXT_SOUND_NEED: device-bound or artist-linked DSP / Resonance need when active output lacks a matching profile
    if (explicitBoundProfileId == null) {
      val soundProfileLink = modelState.crossDomainLinks.firstOrNull { link ->
        link.targetDomain == "RESONANCE_PROFILE" &&
          link.targetKey.toLongOrNull() != activeProfileId &&
          link.targetKey.toLongOrNull() in profilesById &&
          (
            (link.sourceDomain == "DEVICE" && !ctx.activeDeviceKey.isNullOrBlank() && link.sourceKey == ctx.activeDeviceKey) ||
              (link.sourceDomain == "ARTIST" && !ctx.activeArtist.isNullOrBlank() && link.sourceKey.equals(ctx.activeArtist, ignoreCase = true))
            ) &&
          (modelState.explorationEndMs == null || link.distinctSessions >= 2)
      }

      if (soundProfileLink != null) {
        val pid = soundProfileLink.targetKey.toLong()
        val pName = profilesById[pid]?.name ?: soundProfileLink.targetLabel
        predictions += AuraPrediction(
          key = "pred_sound_profile_${pid}_${soundProfileLink.sourceDomain}",
          kind = AuraPredictionKind.NEXT_SOUND_NEED,
          targetId = pid.toString(),
          label = pName,
          reasonSummary = "Paired ${soundProfileLink.coOccurrenceCount}x across ${soundProfileLink.distinctSessions} sessions",
          contextualBasis = "${soundProfileLink.sourceDomain}:${soundProfileLink.sourceKey}",
          evidenceSessions = soundProfileLink.distinctSessions,
          confidencePercent = soundProfileLink.confidencePercent,
        )
      } else if (!ctx.activeDeviceKey.isNullOrBlank() && activeProfileId == null) {
        val devicePref = modelState.deviceSoundPreferences[ctx.activeDeviceKey]
        if (devicePref != null &&
          devicePref.sampleCount >= 2 &&
          (modelState.explorationEndMs == null || devicePref.distinctSessions >= 2)
        ) {
          val differs = currentSoundState.reverb != devicePref.reverbRoom ||
            abs(currentSoundState.bassStrength - devicePref.avgBassStrength) >= 0.20f
          if (differs) {
            predictions += AuraPrediction(
              key = "pred_device_dsp_${ctx.activeDeviceKey}",
              kind = AuraPredictionKind.NEXT_SOUND_NEED,
              targetId = ctx.activeDeviceKey,
              label = ctx.activeDeviceLabel ?: ctx.activeDeviceKey,
              reasonSummary = "Device-specific EQ pattern (${devicePref.sampleCount} adjustments)",
              contextualBasis = "DEVICE:${ctx.activeDeviceKey}",
              evidenceSessions = devicePref.distinctSessions,
              confidencePercent = devicePref.confidencePercent,
            )
          }
        }
      }
    }

    // 2. FLOW_RECOVERY_NEED: when consecutive manual skips reveal session friction, anchor back to trusted favorites/stable tracks
    if (ctx.recentSessionMomentum == AuraSessionMomentum.SKIP_FATIGUE) {
      val anchorArtists = modelState.artistProfiles.values.count {
        it.stage == AuraTasteStage.STABLE_PREFERENCE ||
          it.stage == AuraTasteStage.RECURRING_HABIT ||
          it.stage == AuraTasteStage.RECENT_INTEREST
      }
      val anchorCount = anchorArtists + favoriteIds.size
      if (anchorCount >= 2 && allTracks.isNotEmpty()) {
        val conf = (64 + min(ctx.recentSkipStreak * 8 + anchorCount * 2, 28)).coerceIn(60, 92)
        predictions += AuraPrediction(
          key = "pred_flow_recovery_${ctx.timeBucket.name}",
          kind = AuraPredictionKind.FLOW_RECOVERY_NEED,
          targetId = "recovery_anchor_mix",
          label = "Anchor recovery mix",
          reasonSummary = "${ctx.recentSkipStreak} consecutive skips detected; recover with trusted anchors",
          contextualBasis = "MOMENTUM:SKIP_FATIGUE",
          evidenceSessions = ctx.recentSkipStreak,
          confidencePercent = conf,
        )
      }
    }

    // 3. CROSS_APP_CONTINUITY: multi-session connections between active artist & Verse / Canvas / Visible Video
    val focusArtist = ctx.activeArtist ?: modelState.artistProfiles.values
      .filter { it.stage in setOf(AuraTasteStage.STABLE_PREFERENCE, AuraTasteStage.RECURRING_HABIT, AuraTasteStage.EMERGING_REPEATED) }
      .maxByOrNull { it.engagementDepthScore }
      ?.artist

    modelState.crossDomainLinks.asSequence()
      .filter { link ->
        link.sourceDomain == "ARTIST" &&
          link.targetDomain in setOf("VERSE", "CANVAS", "VIDEO") &&
          (focusArtist == null || link.sourceKey.equals(focusArtist, ignoreCase = true)) &&
          (modelState.explorationEndMs == null || link.distinctSessions >= 2)
      }
      .filter { link ->
        if (link.targetDomain == "VIDEO") {
          link.targetKey !in hiddenVideoIds &&
            (visibleVideoMap.isEmpty() || link.targetKey in visibleVideoMap)
        } else {
          true
        }
      }
      .take(2)
      .forEach { link ->
        val alreadyAligned = when (link.targetDomain) {
          "CANVAS" -> currentVisualizerStyle.wireName == link.targetKey &&
            currentCanvasSettings.smoothing != com.example.data.model.CanvasSmoothingPreset.BALANCED
          "VERSE" -> currentVerseFontScale != null && echoAdaptivity.deliverQuietly && link.coOccurrenceCount < 2
          else -> false
        }
        if (!alreadyAligned) {
          predictions += AuraPrediction(
            key = "pred_cross_${link.key}",
            kind = AuraPredictionKind.CROSS_APP_CONTINUITY,
            targetId = link.targetKey,
            label = link.targetLabel,
            reasonSummary = "${link.sourceKey} paired with ${link.targetDomain.lowercase(Locale.US)} (${link.coOccurrenceCount}x)",
            contextualBasis = "${link.sourceDomain}:${link.sourceKey}->${link.targetDomain}",
            evidenceSessions = link.distinctSessions,
            confidencePercent = link.confidencePercent,
          )
        }
      }

    // 4. RISING_TASTE_TRAJECTORY: multi-session emerging artist accelerating over baseline
    modelState.artistProfiles.values
      .filter { profile ->
        profile.stage == AuraTasteStage.EMERGING_REPEATED &&
          allTracks.any { it.artist.equals(profile.artist, ignoreCase = true) }
      }
      .sortedByDescending { it.recentWeighted }
      .take(1)
      .forEach { profile ->
        val conf = (60 + min(profile.recentCompletes * 7 + profile.distinctRecentSessions * 5, 32)).coerceIn(60, 92)
        predictions += AuraPrediction(
          key = "pred_rising_${profile.artist.lowercase(Locale.US)}",
          kind = AuraPredictionKind.RISING_TASTE_TRAJECTORY,
          targetId = profile.artist,
          label = profile.artist,
          reasonSummary = "${profile.recentCompletes} recent completes across ${profile.distinctRecentSessions} sessions",
          contextualBasis = "STAGE:EMERGING_REPEATED",
          evidenceSessions = profile.distinctRecentSessions,
          confidencePercent = conf,
        )
      }

    // 5. DISCOVERY_OPPORTUNITY: safe, bridged exploration when momentum is healthy and library offers unexplored fits
    if (ctx.recentSessionMomentum != AuraSessionMomentum.SKIP_FATIGUE) {
      val discoveryCandidates = selectDiscoveryCandidates(
        modelState = modelState,
        events = events,
        favoriteIds = favoriteIds,
        allTracks = allTracks,
        trackAffinities = trackAffinities,
      )
      if (discoveryCandidates.isNotEmpty()) {
        val lead = discoveryCandidates.first()
        val conf = (58 + min(discoveryCandidates.size * 5, 24)).coerceIn(58, 86)
        predictions += AuraPrediction(
          key = "pred_discovery_${lead.artist.lowercase(Locale.US)}",
          kind = AuraPredictionKind.DISCOVERY_OPPORTUNITY,
          targetId = lead.trackId,
          label = lead.artist,
          reasonSummary = lead.bridgeReason,
          contextualBasis = "DISCOVERY:${ctx.recentSessionMomentum.name}",
          evidenceSessions = modelState.artistProfiles[lead.artist]?.distinctSessions ?: 2,
          confidencePercent = conf,
        )
      }
    }

    return predictions
      .sortedWith(
        compareByDescending<AuraPrediction> { it.confidencePercent }
          .thenByDescending { it.evidenceSessions }
      )
      .take(5)
  }

  /**
   * Selects unfamiliar or under-explored library tracks bridged to confirmed user taste
   * or positive session context. Suppressed during exploration and skip fatigue.
   */
  fun selectDiscoveryCandidates(
    modelState: UnifiedBehavioralState,
    events: List<AuraEventEntity>,
    favoriteIds: Set<String>,
    allTracks: List<AudioTrack>,
    trackAffinities: Map<String, TrackAffinityResult>,
  ): List<AuraDiscoveryCandidate> {
    if (modelState.inExploration || allTracks.isEmpty()) return emptyList()
    if (modelState.activeContext.recentSessionMomentum == AuraSessionMomentum.SKIP_FATIGUE) {
      return emptyList()
    }

    val confirmedProfiles = modelState.artistProfiles.values.filter {
      it.stage in setOf(
        AuraTasteStage.STABLE_PREFERENCE,
        AuraTasteStage.RECURRING_HABIT,
        AuraTasteStage.EMERGING_REPEATED,
        AuraTasteStage.RECENT_INTEREST,
      )
    }
    val confirmedSignalsCount = confirmedProfiles.size + favoriteIds.size
    if (confirmedSignalsCount < 2) return emptyList()

    val recentPlayCutoff = modelState.effectiveNowMs - RECENT_PLAY_EXCLUDE_WINDOW_MS
    val recentlyPlayedIds = events.asSequence()
      .filter { it.eventType == AuraEventTypes.TRACK_SESSION && it.timestampMs >= recentPlayCutoff }
      .map { it.mediaId }
      .toSet()

    val stageByArtistLower = modelState.artistProfiles.entries.associate { (k, v) ->
      k.lowercase(Locale.US) to v.stage
    }
    val confirmedArtistsLower = confirmedProfiles.map { it.artist.lowercase(Locale.US) }.toMutableSet()
    val tracksById = allTracks.associateBy { it.id }
    val confirmedAlbumsLower = hashSetOf<String>()
    favoriteIds.forEach { id ->
      tracksById[id]?.let { t ->
        if (t.artist.isNotBlank()) confirmedArtistsLower.add(t.artist.lowercase(Locale.US))
        val alb = t.album.trim().lowercase(Locale.US)
        if (alb.length >= 3 && alb !in IGNORED_ALBUM_TOKENS) confirmedAlbumsLower.add(alb)
      }
    }
    events.asSequence()
      .filter {
        it.eventType == AuraEventTypes.TRACK_SESSION &&
          (it.completionRatio >= AuraPreferenceEngine.MIN_COMPLETION_RATIO ||
            it.reasonOrDetail == com.example.playback.events.TransitionReason.COMPLETED.name)
      }
      .forEach { ev ->
        tracksById[ev.mediaId]?.album?.trim()?.lowercase(Locale.US)?.let { alb ->
          if (alb.length >= 3 && alb !in IGNORED_ALBUM_TOKENS) confirmedAlbumsLower.add(alb)
        }
      }

    val candidates = mutableListOf<AuraDiscoveryCandidate>()
    allTracks.forEach { track ->
      val aff = trackAffinities[track.id]
      val completes = aff?.completedCount ?: 0
      val skips = aff?.deliberateSkipCount ?: 0
      if (completes > 1 || skips > 0 || aff?.suppressed == true) return@forEach
      if (track.id in favoriteIds || track.id in recentlyPlayedIds) return@forEach

      val artistLower = track.artist.trim().lowercase(Locale.US)
      val albumLower = track.album.trim().lowercase(Locale.US)
      val artistStage = stageByArtistLower[artistLower]

      var relevance = 0f
      var novelty = if (completes == 0) 0.92f else 0.62f
      var bridgeReason: String? = null

      when {
        artistStage == AuraTasteStage.EMERGING_REPEATED || artistStage == AuraTasteStage.RECENT_INTEREST -> {
          relevance = 0.88f
          bridgeReason = "Unexplored track by rising artist ${track.artist}"
        }
        artistLower in confirmedArtistsLower -> {
          relevance = 0.84f
          novelty = if (completes == 0) 0.82f else 0.55f
          bridgeReason = "Deep cut from trusted artist ${track.artist}"
        }
        albumLower.isNotBlank() && albumLower in confirmedAlbumsLower -> {
          relevance = 0.74f
          novelty = 0.94f
          bridgeReason = "Shares album context (${track.album}) with your taste"
        }
        modelState.activeContext.recentSessionMomentum == AuraSessionMomentum.HIGH_ENGAGEMENT &&
          confirmedSignalsCount >= 3 &&
          completes == 0 -> {
          relevance = 0.48f
          novelty = 0.96f
          bridgeReason = "Fresh library discovery matched to high-engagement flow"
        }
      }

      if (bridgeReason != null) {
        candidates += AuraDiscoveryCandidate(
          trackId = track.id,
          artist = track.artist.ifBlank { "SONVA" },
          title = track.title,
          bridgeReason = bridgeReason,
          noveltyScore = novelty,
          relevanceScore = relevance,
        )
      }
    }

    return candidates
      .sortedWith(
        compareByDescending<AuraDiscoveryCandidate> { it.relevanceScore * 0.58f + it.noveltyScore * 0.42f }
          .thenByDescending { it.relevanceScore }
          .thenByDescending { it.noveltyScore }
      )
      .take(10)
  }

  private val IGNORED_ALBUM_TOKENS = setOf("unknown", "<unknown>", "music", "audio", "downloads", "sonva")
}

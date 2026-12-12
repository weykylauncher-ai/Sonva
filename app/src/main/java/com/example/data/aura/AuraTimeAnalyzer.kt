package com.example.data.aura

import com.example.data.model.AudioTrack
import com.example.data.model.CanvasFrequencyTilt
import com.example.data.model.CanvasRefreshRateMode
import com.example.data.model.CanvasSmoothingPreset
import com.example.data.model.VisualizerStyle
import com.example.playback.device.OutputDevice
import com.example.playback.events.PauseOrigin
import com.example.playback.events.TransitionReason
import com.example.playback.pegel.ReverbRoom
import java.util.Calendar
import java.util.Locale
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure time-of-day, day-type, behavioral-shift, and multi-domain usage synthesizer
 * operating strictly over local Room telemetry rows.
 */
object AuraTimeAnalyzer {

  const val SEVEN_DAYS_MS = 7L * 24L * 60L * 60L * 1000L
  const val EXPLORATION_WINDOW_MS = 24L * 60L * 60L * 1000L
  const val EXPLORATION_EVIDENCE_WEIGHT = 0.25f
  const val MAX_EXPLORATION_CONTEXT_BONUS = 0.75f
  const val DELIBERATE_CHANGE_COOLDOWN_MS = 48L * 60L * 60L * 1000L
  const val SESSION_GAP_MS = 15L * 60L * 1000L
  const val MIN_EMERGING_DISTINCT_SESSIONS = 2
  const val HALF_LIFE_DAYS = 14.0
  const val HALF_LIFE_MS = HALF_LIFE_DAYS * 24.0 * 60.0 * 60.0 * 1000.0
  private const val DOMAIN_STYLE_HALF_LIFE_MS = 3.0 * 24.0 * 60.0 * 60.0 * 1000.0

  fun bucketForHour(hourOfDay: Int): AuraTimeBucket {
    val h = ((hourOfDay % 24) + 24) % 24
    return when (h) {
      in 5..11 -> AuraTimeBucket.MORNING
      in 12..16 -> AuraTimeBucket.AFTERNOON
      in 17..22 -> AuraTimeBucket.EVENING
      else -> AuraTimeBucket.NIGHT
    }
  }

  fun currentBucket(nowMs: Long = System.currentTimeMillis()): AuraTimeBucket {
    val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
    return bucketForHour(cal.get(Calendar.HOUR_OF_DAY))
  }

  fun timeFieldsFor(timestampMs: Long): Triple<Int, Int, Boolean> {
    val cal = Calendar.getInstance().apply { timeInMillis = timestampMs }
    val hour = cal.get(Calendar.HOUR_OF_DAY)
    val day = cal.get(Calendar.DAY_OF_WEEK)
    val stdWeekend = day == Calendar.SATURDAY || day == Calendar.SUNDAY
    return Triple(hour, day, stdWeekend)
  }

  fun isInExplorationPhase(firstUseTimestampMs: Long?, nowMs: Long): Boolean {
    return firstUseTimestampMs != null &&
      firstUseTimestampMs > 0L &&
      nowMs < firstUseTimestampMs + EXPLORATION_WINDOW_MS
  }

  fun explorationEndMs(firstUseTimestampMs: Long?): Long? {
    return firstUseTimestampMs?.takeIf { it > 0L }?.let { it + EXPLORATION_WINDOW_MS }
  }

  fun isInitialExplorationEvent(eventTimestampMs: Long, explorationEndMs: Long?): Boolean {
    return explorationEndMs != null && eventTimestampMs < explorationEndMs
  }

  fun countDistinctSessions(
    timestamps: List<Long>,
    sessionGapMs: Long = SESSION_GAP_MS,
  ): Int {
    if (timestamps.isEmpty()) return 0
    val sorted = timestamps.sorted()
    var sessions = 1
    var prev = sorted[0]
    for (i in 1 until sorted.size) {
      val ts = sorted[i]
      if (ts - prev > sessionGapMs) {
        sessions++
      }
      prev = ts
    }
    return sessions
  }

  fun countDistinctDays(timestamps: List<Long>): Int {
    if (timestamps.isEmpty()) return 0
    val cal = Calendar.getInstance()
    val days = HashSet<Long>()
    timestamps.forEach { ts ->
      cal.timeInMillis = ts
      days.add(cal.get(Calendar.YEAR) * 1000L + cal.get(Calendar.DAY_OF_YEAR))
    }
    return days.size
  }

  /**
   * Exponential recency decay in [0.25f, 1.0f]: fresh events weigh full 1.0, older events decay gracefully
   * rather than disappearing abruptly.
   */
  fun recencyWeight(eventTimestampMs: Long, nowMs: Long): Float {
    val ageMs = (nowMs - eventTimestampMs).coerceAtLeast(0L)
    if (ageMs <= 24L * 60L * 60L * 1000L) return 1.0f
    val decayed = exp(-ageMs.toDouble() / HALF_LIFE_MS).toFloat()
    return decayed.coerceIn(0.25f, 1.0f)
  }

  fun eventEvidenceWeight(
    eventTimestampMs: Long,
    effectiveNow: Long,
    explorationEndMs: Long?,
  ): Float {
    val base = recencyWeight(eventTimestampMs, effectiveNow)
    return if (isInitialExplorationEvent(eventTimestampMs, explorationEndMs)) {
      base * EXPLORATION_EVIDENCE_WEIGHT
    } else {
      base
    }
  }

  private fun domainStyleRecencyWeight(
    eventTimestampMs: Long,
    effectiveNow: Long,
    explorationEndMs: Long?,
  ): Float {
    val ageMs = (effectiveNow - eventTimestampMs).coerceAtLeast(0L)
    val base = exp(-ageMs.toDouble() / DOMAIN_STYLE_HALF_LIFE_MS).toFloat().coerceIn(0.15f, 1.0f)
    return if (isInitialExplorationEvent(eventTimestampMs, explorationEndMs)) {
      base * EXPLORATION_EVIDENCE_WEIGHT
    } else {
      base
    }
  }

  private fun isUnknownArtist(name: String): Boolean {
    return name.isBlank() ||
      name.equals("Unknown", ignoreCase = true) ||
      name.equals("<unknown>", ignoreCase = true)
  }

  fun analyzeStats(
    events: List<AuraEventEntity>,
    sessions: List<AuraSessionEntity>,
    favoriteIds: Set<String> = emptySet(),
    allTracks: List<AudioTrack> = emptyList(),
    habitStates: List<AuraHabitStateEntity> = emptyList(),
    nowMs: Long = System.currentTimeMillis(),
    firstUseTimestampMs: Long? = null,
    activeDevice: OutputDevice? = null,
    activeTrack: AudioTrack? = null,
    activeRoute: String? = null,
    hiddenVideoIds: Set<String> = emptySet(),
    feedback: List<AuraFeedbackEntity> = emptyList(),
  ): AuraStatsSnapshot {
    val explorationEnd = explorationEndMs(firstUseTimestampMs)
    if (events.isEmpty() && sessions.isEmpty() && habitStates.isEmpty()) {
      return AuraStatsSnapshot(
        isExplorationPhase = isInExplorationPhase(firstUseTimestampMs, nowMs),
        explorationEndsAtMs = explorationEnd,
      )
    }

    val modelState = UnifiedBehavioralModel.build(
      events = events,
      sessions = sessions,
      favoriteIds = favoriteIds,
      allTracks = allTracks,
      habitStates = habitStates,
      activeDevice = activeDevice,
      activeTrack = activeTrack,
      activeRoute = activeRoute,
      hiddenVideoIds = hiddenVideoIds,
      nowMs = nowMs,
      firstUseTimestampMs = firstUseTimestampMs,
    )

    val trackEvents = events.filter { it.eventType == AuraEventTypes.TRACK_SESSION }
    val videoEvents = events.filter {
      it.eventType == AuraEventTypes.VIDEO_SESSION && it.mediaId !in hiddenVideoIds
    }
    val screenEvents = events.filter { it.eventType == AuraEventTypes.SCREEN_VISIT }
    val soundEvents = events.filter { it.eventType == AuraEventTypes.SOUND_ADJUSTED || it.eventType == AuraEventTypes.PROFILE_APPLIED }
    val deviceEvents = events.filter { it.eventType == AuraEventTypes.DEVICE_CHANGED }
    val canvasEvents = events.filter { it.eventType == AuraEventTypes.CANVAS_UPDATED }
    val verseEvents = events.filter { it.eventType == AuraEventTypes.VERSE_ACTION }
    val echoEvents = events.filter { it.eventType == AuraEventTypes.ECHO_INTERACTION }

    val bucketMs = mutableMapOf(
      AuraTimeBucket.MORNING to 0L,
      AuraTimeBucket.AFTERNOON to 0L,
      AuraTimeBucket.EVENING to 0L,
      AuraTimeBucket.NIGHT to 0L,
    )

    var totalAudioMs = 0L
    var weekdayMs = 0L
    var weekendMs = 0L
    var completedTracks = 0
    var skippedTracks = 0
    var replayTracks = 0

    data class TrackAccum(
      var title: String = "",
      var artist: String = "",
      var completes: Int = 0,
      var skips: Int = 0,
      var replays: Int = 0,
      var listenedMs: Long = 0L,
    )

    val trackMap = linkedMapOf<String, TrackAccum>()
    val tracksById = allTracks.associateBy { it.id }

    val effectiveNow = modelState.effectiveNowMs
    val inExploration = modelState.inExploration
    val recentCutoffMs = effectiveNow - SEVEN_DAYS_MS

    val recentBucketMs = mutableMapOf<AuraTimeBucket, Long>()
    val olderBucketMs = mutableMapOf<AuraTimeBucket, Long>()
    var recentAudioMs = 0L
    var olderAudioMs = 0L
    var recentVideoMs = 0L
    var olderVideoMs = 0L

    trackEvents.forEach { ev ->
      if (ev.pauseOrigin == PauseOrigin.FORCED_EXTERNAL.name) return@forEach
      val listened = ev.listenedMs.coerceAtLeast(0L)
      totalAudioMs += listened
      val bucket = bucketForHour(ev.hourOfDay)
      bucketMs[bucket] = (bucketMs[bucket] ?: 0L) + listened
      if (ev.isWeekend) weekendMs += listened else weekdayMs += listened

      val isRecent = ev.timestampMs >= recentCutoffMs
      val isInitial = isInitialExplorationEvent(ev.timestampMs, explorationEnd)
      if (isRecent) {
        recentAudioMs += listened
        if (!isInitial) {
          recentBucketMs[bucket] = (recentBucketMs[bucket] ?: 0L) + listened
        }
      } else {
        olderAudioMs += listened
        if (!isInitial) {
          olderBucketMs[bucket] = (olderBucketMs[bucket] ?: 0L) + listened
        }
      }

      val isComplete = ev.reasonOrDetail == TransitionReason.COMPLETED.name || ev.completionRatio >= 0.85f
      val isManualSkip = ev.reasonOrDetail == TransitionReason.MANUAL_SKIP.name && ev.completionRatio < 0.25f
      val isReplay = ev.deviceKey == "REPLAY"

      if (isComplete) completedTracks++
      if (isManualSkip) skippedTracks++
      if (isReplay) replayTracks++

      val artistKey = ev.artist.trim().ifBlank { "Unknown" }
      if (ev.mediaId.isNotBlank()) {
        val metaTrack = tracksById[ev.mediaId]
        val tAcc = trackMap.getOrPut(ev.mediaId) {
          TrackAccum(
            title = metaTrack?.title ?: ev.title,
            artist = metaTrack?.artist ?: artistKey,
          )
        }
        tAcc.listenedMs += listened
        if (isComplete) tAcc.completes++
        if (isManualSkip) tAcc.skips++
        if (isReplay) tAcc.replays++
      }
    }

    var totalVideoMs = 0L
    data class VideoAccum(
      var title: String = "",
      var watches: Int = 0,
      var completes: Int = 0,
      var rewatches: Int = 0,
      var watchedMs: Long = 0L,
      var lastWatchedMs: Long = 0L,
      var bucketName: String = "",
    )
    val videoMap = linkedMapOf<String, VideoAccum>()
    videoEvents.forEach { ev ->
      val watched = ev.listenedMs.coerceAtLeast(0L)
      totalVideoMs += watched
      val isInitial = isInitialExplorationEvent(ev.timestampMs, explorationEnd)
      if (!isInitial) {
        if (ev.timestampMs >= recentCutoffMs) recentVideoMs += watched else olderVideoMs += watched
      }

      if (ev.mediaId.isNotBlank()) {
        val vAcc = videoMap.getOrPut(ev.mediaId) {
          VideoAccum(title = ev.title, bucketName = ev.deviceKey)
        }
        vAcc.watches++
        if (ev.reasonOrDetail == "COMPLETED" || ev.completionRatio >= 0.85f) vAcc.completes++
        if (ev.pauseOrigin == "REWATCH") vAcc.rewatches++
        vAcc.watchedMs += watched
        if (ev.timestampMs > vAcc.lastWatchedMs) vAcc.lastWatchedMs = ev.timestampMs
        if (vAcc.title.isBlank() && ev.title.isNotBlank()) vAcc.title = ev.title
      }
    }

    val topVideos = videoMap.entries
      .map { (id, acc) ->
        AuraVideoStat(
          videoId = id,
          title = acc.title.ifBlank { id },
          watchCount = acc.watches,
          completedCount = acc.completes,
          rewatchCount = acc.rewatches,
          totalMinutes = (acc.watchedMs / 60_000.0).roundToInt(),
          lastWatchedMs = acc.lastWatchedMs,
          bucketName = acc.bucketName,
        )
      }
      .sortedWith(
        compareByDescending<AuraVideoStat> { it.rewatchCount * 3 + it.completedCount * 2 + it.watchCount }
          .thenByDescending { it.totalMinutes }
          .thenByDescending { it.lastWatchedMs }
      )
      .take(5)

    val featureMap = linkedMapOf<String, Pair<Int, Long>>()
    screenEvents.forEach { ev ->
      val key = ev.reasonOrDetail.trim()
      if (key.isBlank() || key == "private" || key.contains("hidden", ignoreCase = true)) return@forEach
      val cur = featureMap[key]
      val nextCount = (cur?.first ?: 0) + 1
      val nextTs = maxOf(cur?.second ?: 0L, ev.timestampMs)
      featureMap[key] = nextCount to nextTs
    }
    val topFeatures = featureMap.entries
      .map { (route, pair) -> AuraFeatureStat(routeName = route, visitCount = pair.first, lastVisitedMs = pair.second) }
      .sortedWith(compareByDescending<AuraFeatureStat> { it.visitCount }.thenByDescending { it.lastVisitedMs })
      .take(6)

    val bucketMinutes = bucketMs.mapValues { (_, ms) -> (ms / 60_000.0).roundToInt() }
    val peakEntry = bucketMs.maxByOrNull { it.value }
    val peakBucket = peakEntry?.takeIf { it.value > 0L }?.key

    val topArtists = modelState.artistProfiles.values
      .filter { it.completes > 0 || it.listenedMs >= 30_000L }
      .map { profile ->
        AuraArtistStat(
          artist = profile.artist,
          completedPlays = profile.completes,
          totalMinutes = (profile.listenedMs / 60_000.0).roundToInt(),
          skipCount = profile.skips,
        )
      }
      .sortedWith(
        compareByDescending<AuraArtistStat> { it.completedPlays }
          .thenByDescending { it.totalMinutes }
          .thenBy { it.skipCount }
      )
      .take(5)

    val artistTasteStages = modelState.artistProfiles.mapValues { it.value.stage }
    val longTermArtists: List<String>
    val recurringHabitArtists: List<String>
    val emergingArtists: List<String>
    val shifts = mutableListOf<AuraBehavioralShift>()

    if (inExploration) {
      longTermArtists = emptyList()
      recurringHabitArtists = emptyList()
      emergingArtists = emptyList()
    } else {
      val postConfirmedArtists = if (explorationEnd == null) {
        null
      } else {
        modelState.artistProfiles.values
          .filter { profile ->
            profile.postCompletes >= 2 &&
              (profile.distinctPostSessions >= 2 || profile.distinctPostDays >= 2)
          }
          .map { it.artist.lowercase(Locale.US) }
          .toSet()
      }

      val habitArtistAnchors = habitStates
        .filter { state ->
          state.domain == "artist" &&
            state.longTermScore >= 3f &&
            (postConfirmedArtists == null || state.habitKey.lowercase(Locale.US) in postConfirmedArtists)
        }
        .sortedByDescending { it.longTermScore }
        .map { it.habitKey }

      longTermArtists = (
        habitArtistAnchors + modelState.artistProfiles.values
          .filter { profile ->
            profile.stage == AuraTasteStage.STABLE_PREFERENCE ||
              profile.stage == AuraTasteStage.RECURRING_HABIT ||
              (
                if (explorationEnd == null) {
                  profile.completes >= 3 || profile.olderWeighted >= 2f
                } else {
                  profile.postCompletes >= 2 &&
                    (profile.distinctPostSessions >= 2 || profile.distinctPostDays >= 2) &&
                    (profile.postCompletes >= 3 || profile.olderWeighted >= 2f)
                }
                )
          }
          .sortedByDescending { it.olderWeighted + it.completes + it.engagementDepthScore }
          .map { it.artist }
        ).distinct()
        .filterNot { isUnknownArtist(it) }
        .take(4)

      recurringHabitArtists = modelState.artistProfiles.values
        .filter {
          it.stage == AuraTasteStage.RECURRING_HABIT || it.stage == AuraTasteStage.STABLE_PREFERENCE
        }
        .sortedByDescending { it.engagementDepthScore + it.completes }
        .map { it.artist }
        .take(4)

      emergingArtists = modelState.artistProfiles.values
        .filter { it.stage == AuraTasteStage.EMERGING_REPEATED }
        .sortedByDescending { it.recentWeighted }
        .map { it.artist }
        .take(3)

      val recentPeak = recentBucketMs.maxByOrNull { it.value }?.takeIf { it.value >= 120_000L }?.key
      val olderPeak = olderBucketMs.maxByOrNull { it.value }?.takeIf { it.value >= 120_000L }?.key
      if (recentPeak != null && olderPeak != null && recentPeak != olderPeak) {
        shifts += AuraBehavioralShift(
          key = "shift_time_${olderPeak.name}_to_${recentPeak.name}",
          type = AuraShiftType.TIME_WINDOW_SHIFT,
          fromLabel = olderPeak.name,
          toLabel = recentPeak.name,
          confidencePercent = 76,
        )
      }
      val topEmerging = emergingArtists.firstOrNull()
      val topLongTerm = longTermArtists.firstOrNull()
      if (topEmerging != null && topLongTerm != null && !topEmerging.equals(topLongTerm, ignoreCase = true)) {
        shifts += AuraBehavioralShift(
          key = "shift_artist_${topEmerging.lowercase(Locale.US)}",
          type = AuraShiftType.ARTIST_SHIFT,
          fromLabel = topLongTerm,
          toLabel = topEmerging,
          confidencePercent = 74,
        )
      }
      if (recentVideoMs > recentAudioMs && recentVideoMs >= 300_000L && olderAudioMs > olderVideoMs) {
        shifts += AuraBehavioralShift(
          key = "shift_media_video",
          type = AuraShiftType.MEDIA_BALANCE_SHIFT,
          fromLabel = "AUDIO",
          toLabel = "VIDEO",
          confidencePercent = 72,
        )
      }
    }

    val topTracks = trackMap.entries
      .mapNotNull { (id, acc) ->
        val favBoost = if (id in favoriteIds) 2.5f else 0f
        val score = if (inExploration) {
          favBoost
        } else {
          acc.completes * 2f + acc.replays * 1.5f + favBoost - acc.skips * 1.25f
        }
        if (acc.completes == 0 && id !in favoriteIds && acc.listenedMs < 30_000L) {
          null
        } else {
          AuraTrackStat(
            trackId = id,
            title = acc.title.ifBlank { id },
            artist = acc.artist.ifBlank { "Unknown" },
            completedPlays = acc.completes,
            totalMinutes = (acc.listenedMs / 60_000.0).roundToInt(),
            affinityScore = score,
            replayCount = acc.replays,
          )
        }
      }
      .sortedWith(
        compareByDescending<AuraTrackStat> { it.affinityScore }
          .thenByDescending { it.completedPlays }
          .thenByDescending { it.totalMinutes }
      )
      .take(8)

    val recentSessions = sessions
      .sortedByDescending { it.endedAtMs }
      .take(10)
      .map { s ->
        AuraSessionSummary(
          id = s.id,
          startedAtMs = s.startedAtMs,
          endedAtMs = s.endedAtMs,
          totalMinutes = (s.totalListenedMs / 60_000.0).roundToInt(),
          tracksPlayed = s.tracksPlayed,
          tracksCompleted = s.tracksCompleted,
          tracksSkipped = s.tracksSkipped,
          timeBucket = bucketForHour(s.hourOfDay),
          isWeekend = s.isWeekend,
        )
      }

    val soundInsight = if (inExploration) null else synthesizeSoundInsight(soundEvents, deviceEvents, effectiveNow, explorationEnd)
    val canvasInsight = if (inExploration) null else synthesizeCanvasInsight(canvasEvents, effectiveNow, explorationEnd)
    val verseInsight = if (inExploration) null else synthesizeVerseInsight(verseEvents, effectiveNow, explorationEnd)
    val echoAdaptivity = synthesizeEchoAdaptivity(echoEvents)

    val predictions = if (inExploration) {
      emptyList()
    } else {
      AuraPredictiveEngine.predict(
        modelState = modelState,
        events = events,
        favoriteIds = favoriteIds,
        allTracks = allTracks,
        hiddenVideoIds = hiddenVideoIds,
        echoAdaptivity = echoAdaptivity,
      )
    }

    val evidenceTotal = trackEvents.size + videoEvents.size + soundEvents.size + canvasEvents.size + verseEvents.size
    val overallConfidence = if (evidenceTotal == 0) {
      0
    } else if (inExploration) {
      (20 + min(evidenceTotal * 2, 20)).coerceIn(20, 40)
    } else {
      (42 + min(evidenceTotal * 3, 53)).coerceIn(42, 95)
    }

    return AuraStatsSnapshot(
      totalListeningMinutes = (totalAudioMs / 60_000.0).roundToInt(),
      totalVideoMinutes = (totalVideoMs / 60_000.0).roundToInt(),
      totalSessions = sessions.size,
      completedTracksCount = completedTracks,
      skippedTracksCount = skippedTracks,
      replayTracksCount = replayTracks,
      bucketMinutes = bucketMinutes,
      peakTimeBucket = peakBucket,
      weekdayMinutes = (weekdayMs / 60_000.0).roundToInt(),
      weekendMinutes = (weekendMs / 60_000.0).roundToInt(),
      topArtists = topArtists,
      topTracks = topTracks,
      topVideos = topVideos,
      topFeatures = topFeatures,
      recentSessions = recentSessions,
      longTermArtists = longTermArtists,
      emergingArtists = emergingArtists,
      behavioralShifts = shifts,
      soundInsight = soundInsight,
      canvasInsight = canvasInsight,
      verseInsight = verseInsight,
      echoAdaptivity = echoAdaptivity,
      overallConfidencePercent = overallConfidence,
      isExplorationPhase = inExploration,
      explorationEndsAtMs = explorationEnd,
      artistTasteStages = artistTasteStages,
      recurringHabitArtists = recurringHabitArtists,
      crossDomainLinks = modelState.crossDomainLinks,
      predictions = predictions,
      activeContext = modelState.activeContext,
      restraintReason = if (inExploration) AuraRestraintReason.EXPLORATION_PHASE else AuraRestraintReason.NONE,
    )
  }

  private fun synthesizeSoundInsight(
    soundEvents: List<AuraEventEntity>,
    deviceEvents: List<AuraEventEntity>,
    effectiveNow: Long,
    explorationEndMs: Long?,
  ): AuraSoundPreferenceInsight? {
    val adjusted = soundEvents.filter { it.eventType == AuraEventTypes.SOUND_ADJUSTED }
    if (adjusted.isEmpty() && deviceEvents.isEmpty()) return null

    if (explorationEndMs != null) {
      val postCount = adjusted.count { !isInitialExplorationEvent(it.timestampMs, explorationEndMs) } +
        deviceEvents.count { !isInitialExplorationEvent(it.timestampMs, explorationEndMs) }
      if (postCount == 0) return null
    }

    var bassSum = 0f
    var loudSum = 0f
    var virtSum = 0f
    var weightSum = 0f
    val reverbWeights = linkedMapOf<ReverbRoom, Float>()
    val presetWeights = linkedMapOf<String, Float>()
    var n = 0

    adjusted.forEach { ev ->
      // Packed detail format: "presetId|bass|loud|virt|balance|volPct|reverbRoom|source"
      val parts = ev.reasonOrDetail.split('|')
      if (parts.size >= 7) {
        val preset = parts[0].takeIf { it.isNotBlank() && it != "none" }
        val bass = parts[1].toFloatOrNull() ?: 0f
        val loud = parts[2].toFloatOrNull() ?: 0f
        val virt = parts[3].toFloatOrNull() ?: 0f
        val reverb = runCatching { ReverbRoom.valueOf(parts[6]) }.getOrDefault(ReverbRoom.NONE)
        val w = eventEvidenceWeight(ev.timestampMs, effectiveNow, explorationEndMs)
        bassSum += bass * w
        loudSum += loud * w
        virtSum += virt * w
        weightSum += w
        reverbWeights[reverb] = (reverbWeights[reverb] ?: 0f) + w
        if (preset != null) {
          presetWeights[preset] = (presetWeights[preset] ?: 0f) + w
        }
        n++
      }
    }

    val topDeviceLabel = deviceEvents
      .map { it.title }
      .filter { it.isNotBlank() }
      .groupingBy { it }
      .eachCount()
      .maxByOrNull { it.value }
      ?.key

    if (n == 0 && topDeviceLabel == null) return null

    val avgBass = if (weightSum > 0f) bassSum / weightSum else 0f
    val avgLoud = if (weightSum > 0f) loudSum / weightSum else 0f
    val avgVirt = if (weightSum > 0f) virtSum / weightSum else 0f
    val domReverb = reverbWeights.maxByOrNull { it.value }?.key ?: ReverbRoom.NONE
    val topPreset = presetWeights.maxByOrNull { it.value }?.key
    val confidence = (52 + min(n * 8 + deviceEvents.size * 4, 42)).coerceIn(52, 94)

    return AuraSoundPreferenceInsight(
      preferredDeviceLabel = topDeviceLabel,
      dominantReverb = domReverb,
      avgBassStrength = avgBass,
      avgLoudnessStrength = avgLoud,
      avgVirtualizerStrength = avgVirt,
      preferredPresetId = topPreset,
      sampleCount = n,
      confidencePercent = confidence,
    )
  }

  private fun synthesizeCanvasInsight(
    canvasEvents: List<AuraEventEntity>,
    effectiveNow: Long,
    explorationEndMs: Long?,
  ): AuraCanvasPreferenceInsight? {
    if (canvasEvents.isEmpty()) return null
    val sorted = canvasEvents.sortedBy { it.timestampMs }
    if (explorationEndMs != null && sorted.none { !isInitialExplorationEvent(it.timestampMs, explorationEndMs) }) {
      return null
    }

    val styleWeights = linkedMapOf<VisualizerStyle, Float>()
    val smoothWeights = linkedMapOf<CanvasSmoothingPreset, Float>()
    val tiltWeights = linkedMapOf<CanvasFrequencyTilt, Float>()
    val refreshWeights = linkedMapOf<CanvasRefreshRateMode, Float>()

    sorted.forEach { ev ->
      // Packed format: "style|smoothing|tilt|sensitivity|refresh|trigger"
      val parts = ev.reasonOrDetail.split('|')
      if (parts.size >= 5) {
        val style = VisualizerStyle.fromWireName(parts[0])
        val smooth = CanvasSmoothingPreset.fromWireName(parts[1])
        val tilt = CanvasFrequencyTilt.fromWireName(parts[2])
        val refresh = CanvasRefreshRateMode.fromWireName(parts[4])
        val w = domainStyleRecencyWeight(ev.timestampMs, effectiveNow, explorationEndMs)
        styleWeights[style] = (styleWeights[style] ?: 0f) + w
        smoothWeights[smooth] = (smoothWeights[smooth] ?: 0f) + w
        tiltWeights[tilt] = (tiltWeights[tilt] ?: 0f) + w
        refreshWeights[refresh] = (refreshWeights[refresh] ?: 0f) + w
      }
    }
    if (styleWeights.isEmpty()) return null

    // Respect deliberate recent user change if within cooldown and no subsequent override exists
    val latest = sorted.lastOrNull()
    val latestParts = latest?.reasonOrDetail?.split('|').orEmpty()
    val latestAgeMs = latest?.let { effectiveNow - it.timestampMs } ?: Long.MAX_VALUE
    val latestTrigger = latestParts.getOrNull(5).orEmpty()
    val recentDeliberate = latestParts.size >= 5 &&
      latestAgeMs in 0L until DELIBERATE_CHANGE_COOLDOWN_MS &&
      (latestTrigger == "style_picker" || latestTrigger == "preset_change" || latestTrigger == "style")

    val preferredStyle = if (recentDeliberate) {
      VisualizerStyle.fromWireName(latestParts[0])
    } else {
      styleWeights.maxByOrNull { it.value }?.key ?: VisualizerStyle.LED_MATRIX
    }
    val preferredSmoothing = if (recentDeliberate) {
      CanvasSmoothingPreset.fromWireName(latestParts[1])
    } else {
      smoothWeights.maxByOrNull { it.value }?.key ?: CanvasSmoothingPreset.BALANCED
    }
    val preferredTilt = if (recentDeliberate) {
      CanvasFrequencyTilt.fromWireName(latestParts[2])
    } else {
      tiltWeights.maxByOrNull { it.value }?.key ?: CanvasFrequencyTilt.NEUTRAL
    }
    val preferredRefresh = if (recentDeliberate) {
      CanvasRefreshRateMode.fromWireName(latestParts[4])
    } else {
      refreshWeights.maxByOrNull { it.value }?.key ?: CanvasRefreshRateMode.STANDARD_60HZ
    }

    return AuraCanvasPreferenceInsight(
      preferredStyle = preferredStyle,
      preferredRefreshMode = preferredRefresh,
      preferredSmoothing = preferredSmoothing,
      preferredTilt = preferredTilt,
      sampleCount = canvasEvents.size,
      confidencePercent = (55 + min(canvasEvents.size * 9, 39)).coerceIn(55, 94),
    )
  }

  private fun synthesizeVerseInsight(
    verseEvents: List<AuraEventEntity>,
    effectiveNow: Long,
    explorationEndMs: Long?,
  ): AuraVersePreferenceInsight? {
    if (verseEvents.isEmpty()) return null
    val sorted = verseEvents.sortedBy { it.timestampMs }
    if (explorationEndMs != null && sorted.none { !isInitialExplorationEvent(it.timestampMs, explorationEndMs) }) {
      return null
    }

    var openCount = 0
    var syncCount = 0
    var translateSearchCount = 0
    val fontWeights = linkedMapOf<Int, Float>()
    var latestFontScale: Int? = null
    var latestFontTs = 0L

    sorted.forEach { ev ->
      // Packed format: "action|fontScaleLevel|syncOffsetMs"
      val parts = ev.reasonOrDetail.split('|')
      val action = parts.getOrNull(0).orEmpty()
      val fontScale = parts.getOrNull(1)?.toIntOrNull()
      when (action) {
        "opened" -> openCount++
        "sync_offset" -> syncCount++
        "font_scale" -> {
          if (fontScale != null && fontScale in 0..2) {
            val w = domainStyleRecencyWeight(ev.timestampMs, effectiveNow, explorationEndMs)
            fontWeights[fontScale] = (fontWeights[fontScale] ?: 0f) + w
            latestFontScale = fontScale
            latestFontTs = ev.timestampMs
          }
        }
        "translate", "search_external" -> translateSearchCount++
      }
    }

    val recentDeliberateFont = latestFontScale != null &&
      (effectiveNow - latestFontTs) in 0L until DELIBERATE_CHANGE_COOLDOWN_MS

    val bestFont = if (recentDeliberateFont) {
      latestFontScale!!
    } else {
      fontWeights.maxByOrNull { it.value }?.key ?: 1
    }
    return AuraVersePreferenceInsight(
      preferredFontScaleLevel = bestFont,
      lyricsOpenCount = openCount,
      syncAdjustCount = syncCount,
      translateOrSearchCount = translateSearchCount,
      confidencePercent = (54 + min(verseEvents.size * 7, 40)).coerceIn(54, 94),
    )
  }

  fun synthesizeEchoAdaptivity(echoEvents: List<AuraEventEntity>): AuraEchoAdaptivity {
    if (echoEvents.isEmpty()) return AuraEchoAdaptivity()
    var shown = 0
    var opened = 0
    var dismissed = 0
    var consecutiveDismiss = 0

    // Events arrive sorted newest-first from Room DAO; walk chronological oldest->newest for streak
    echoEvents.sortedBy { it.timestampMs }.forEach { ev ->
      when (ev.reasonOrDetail) {
        "shown" -> shown++
        "opened" -> {
          opened++
          consecutiveDismiss = 0
        }
        "dismissed", "ignored" -> {
          dismissed++
          consecutiveDismiss++
        }
      }
    }
    val totalInteractions = opened + dismissed
    val responsiveness = if (totalInteractions == 0) {
      100
    } else {
      ((opened.toFloat() / totalInteractions.toFloat()) * 100f).roundToInt().coerceIn(0, 100)
    }
    val quiet = consecutiveDismiss >= 3 || (dismissed >= 4 && opened == 0)
    return AuraEchoAdaptivity(
      shownCount = shown,
      openedCount = opened,
      dismissedCount = dismissed,
      consecutiveDismissOrIgnore = consecutiveDismiss,
      responsivenessPercent = responsiveness,
      deliverQuietly = quiet,
    )
  }
}

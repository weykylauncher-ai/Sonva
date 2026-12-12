package com.example.data.aura

import com.example.data.model.AudioTrack
import com.example.data.model.CanvasFrequencyTilt
import com.example.data.model.CanvasRefreshRateMode
import com.example.data.model.CanvasSettings
import com.example.data.model.CanvasSmoothingPreset
import com.example.data.model.VideoItem
import com.example.data.model.VisualizerStyle
import com.example.data.pegel.PegelProfile
import com.example.data.pegel.PegelSavedDevice
import com.example.playback.device.OutputDevice
import com.example.playback.events.PauseOrigin
import com.example.playback.events.TransitionReason
import com.example.playback.pegel.ReverbRoom
import com.example.playback.pegel.SoundState
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt

data class TrackAffinityResult(
  val trackId: String,
  val score: Float,
  val completedCount: Int,
  val bucketCompletedCount: Int,
  val deliberateSkipCount: Int,
  val suppressed: Boolean,
  val replayCount: Int = 0,
  val recencyWeightedScore: Float = 0f,
)

/**
 * Unified local adaptive decision engine shared across SONVA.
 *
 * Guarantees:
 * - Zero cloud/remote calls; operates deterministically on local Room telemetry + user state.
 * - Single behavioral model ([UnifiedBehavioralModel]) and predictive layer ([AuraPredictiveEngine]).
 * - Ignores forced/external interruptions (sleep timer, video handoff) and brief (<10s) pauses.
 * - Honors the 24-hour exploration phase, deliberate-change cooldowns, and Hidden Vault exclusion.
 * - Applies exponential recency decay to both behavioral evidence and user feedback.
 * - Practices explicit restraint ([AuraRestraintReason]) when fatigued, cooling down, or uncertain.
 */
object AuraPreferenceEngine {

  const val MIN_COMPLETION_RATIO = 0.85f
  const val MAX_SKIP_RATIO = 0.25f
  const val MIN_POSITIVE_EVIDENCE = 2
  const val MIN_SKIP_EVIDENCE = 2
  const val MIN_ARTIST_FOCUS_COMPLETIONS = 3
  const val MIN_PROFILE_MATCH_EVIDENCE = 2
  const val MIN_SOUND_ADAPT_EVIDENCE = 3
  const val MIN_CANVAS_ADAPT_EVIDENCE = 2
  const val MIN_VERSE_ADAPT_EVIDENCE = 2
  const val FEEDBACK_HALF_LIFE_MS = 14.0 * 24.0 * 60.0 * 60.0 * 1000.0
  const val RECENT_FATIGUE_WINDOW_MS = 6L * 60L * 60L * 1000L

  private data class FeedbackStats(
    val acceptedCount: Int = 0,
    val dismissedCount: Int = 0,
    val weightedAccepted: Float = 0f,
    val weightedDismissed: Float = 0f,
    val delta: Int = 0,
  ) {
    val weightedNetDismissals: Float get() = (weightedDismissed - weightedAccepted).coerceAtLeast(0f)
    val netDismissals: Int get() = weightedNetDismissals.roundToInt()
    val isSuppressedByFeedback: Boolean get() = weightedNetDismissals >= 2.8f
    val rankAdjustment: Int get() = (weightedAccepted * 6f - weightedDismissed * 10f).roundToInt()
  }

  private fun feedbackRecencyWeight(timestampMs: Long, effectiveNowMs: Long): Float {
    val ageMs = (effectiveNowMs - timestampMs).coerceAtLeast(0L)
    if (ageMs <= 24L * 60L * 60L * 1000L) return 1.0f
    return exp(-ageMs.toDouble() / FEEDBACK_HALF_LIFE_MS).toFloat().coerceIn(0.15f, 1.0f)
  }

  private fun computeGlobalFatigue(
    feedback: List<AuraFeedbackEntity>,
    effectiveNowMs: Long,
  ): Pair<Boolean, Float> {
    if (feedback.isEmpty()) return false to 0f
    val recentSorted = feedback.sortedByDescending { it.timestampMs }

    var consecutiveNegative = 0
    for (row in recentSorted) {
      val age = (effectiveNowMs - row.timestampMs).coerceAtLeast(0L)
      if (age > AuraTimeAnalyzer.SEVEN_DAYS_MS) break
      when (row.outcome) {
        AuraFeedbackOutcome.DISMISSED.name,
        AuraFeedbackOutcome.IGNORED.name -> consecutiveNegative++
        AuraFeedbackOutcome.ACCEPTED.name -> break
      }
    }

    val windowStart = effectiveNowMs - RECENT_FATIGUE_WINDOW_MS
    val recentDismissesInWindow = recentSorted.count {
      it.timestampMs >= windowStart && it.outcome == AuraFeedbackOutcome.DISMISSED.name
    }
    val recentAcceptsInWindow = recentSorted.count {
      it.timestampMs >= windowStart && it.outcome == AuraFeedbackOutcome.ACCEPTED.name
    }

    val fatigueScore = (
      (consecutiveNegative / 3f).coerceAtMost(1f) * 0.6f +
        ((recentDismissesInWindow - recentAcceptsInWindow).coerceAtLeast(0) / 3f).coerceAtMost(1f) * 0.4f
      ).coerceIn(0f, 1f)

    val fatigued = consecutiveNegative >= 3 ||
      (recentDismissesInWindow >= 3 && recentAcceptsInWindow == 0)

    return fatigued to fatigueScore
  }

  fun scoreTracks(
    events: List<AuraEventEntity>,
    favoriteIds: Set<String>,
    currentBucket: AuraTimeBucket,
    nowMs: Long = System.currentTimeMillis(),
    firstUseTimestampMs: Long? = null,
  ): Map<String, TrackAffinityResult> {
    data class MutableAccum(
      var completes: Int = 0,
      var postCompletes: Int = 0,
      var initialCompletes: Int = 0,
      var bucketCompletes: Int = 0,
      var deliberateSkips: Int = 0,
      var postSkips: Int = 0,
      var initialSkips: Int = 0,
      var replays: Int = 0,
      var initialWeightedCompletes: Float = 0f,
      var postWeightedCompletes: Float = 0f,
      val completeTimestamps: MutableList<Long> = mutableListOf(),
    )

    val latestTs = events.maxOfOrNull { it.timestampMs } ?: nowMs
    val effectiveNow = maxOf(nowMs, latestTs)
    val explorationEnd = AuraTimeAnalyzer.explorationEndMs(firstUseTimestampMs)
    val inExploration = AuraTimeAnalyzer.isInExplorationPhase(firstUseTimestampMs, effectiveNow)

    val byTrack = linkedMapOf<String, MutableAccum>()
    events.asSequence()
      .filter { it.eventType == AuraEventTypes.TRACK_SESSION && it.mediaId.isNotBlank() }
      .forEach { ev ->
        if (ev.pauseOrigin == PauseOrigin.FORCED_EXTERNAL.name) return@forEach
        if (ev.reasonOrDetail == TransitionReason.PAUSED.name &&
          ev.listenedMs < AuraRepository.MIN_PAUSE_RECORD_MS
        ) {
          return@forEach
        }

        val acc = byTrack.getOrPut(ev.mediaId) { MutableAccum() }
        val isComplete = ev.reasonOrDetail == TransitionReason.COMPLETED.name ||
          ev.completionRatio >= MIN_COMPLETION_RATIO
        val isDeliberateSkip = ev.reasonOrDetail == TransitionReason.MANUAL_SKIP.name &&
          ev.completionRatio < MAX_SKIP_RATIO
        val isReplay = ev.deviceKey == "REPLAY"
        val isInitial = AuraTimeAnalyzer.isInitialExplorationEvent(ev.timestampMs, explorationEnd)
        val w = AuraTimeAnalyzer.eventEvidenceWeight(ev.timestampMs, effectiveNow, explorationEnd)

        if (isComplete) {
          acc.completes++
          acc.completeTimestamps.add(ev.timestampMs)
          val weighted = w * (if (isReplay) 1.35f else 1.0f)
          if (isInitial) {
            acc.initialCompletes++
            acc.initialWeightedCompletes += weighted
          } else {
            acc.postCompletes++
            acc.postWeightedCompletes += weighted
          }
          if (AuraTimeAnalyzer.bucketForHour(ev.hourOfDay) == currentBucket) {
            acc.bucketCompletes++
          }
        } else if (isDeliberateSkip) {
          acc.deliberateSkips++
          if (isInitial) {
            acc.initialSkips++
          } else {
            acc.postSkips++
          }
        }
        if (isReplay) {
          acc.replays++
        }
      }

    val allIds = (byTrack.keys + favoriteIds).toSet()
    val results = linkedMapOf<String, TrackAffinityResult>()
    allIds.forEach { id ->
      val acc = byTrack[id] ?: MutableAccum()
      val isFav = id in favoriteIds
      val favBaseline = if (isFav) 3.0f else 0f

      if (inExploration) {
        results[id] = TrackAffinityResult(
          trackId = id,
          score = favBaseline,
          completedCount = acc.completes,
          bucketCompletedCount = acc.bucketCompletes,
          deliberateSkipCount = acc.deliberateSkips,
          suppressed = false,
          replayCount = acc.replays,
          recencyWeightedScore = favBaseline,
        )
        return@forEach
      }

      val distinctCompleteSessions = AuraTimeAnalyzer.countDistinctSessions(acc.completeTimestamps)
      val distinctCompleteDays = AuraTimeAnalyzer.countDistinctDays(acc.completeTimestamps)
      val effectiveCompleteUnits = if (explorationEnd == null) {
        acc.completes.toFloat()
      } else {
        min(
          acc.initialCompletes * AuraTimeAnalyzer.EXPLORATION_EVIDENCE_WEIGHT,
          AuraTimeAnalyzer.MAX_EXPLORATION_CONTEXT_BONUS,
        ) + acc.postCompletes
      }
      val confirmedPositive = if (explorationEnd == null) {
        acc.completes >= MIN_POSITIVE_EVIDENCE
      } else {
        acc.postCompletes >= 1 &&
          effectiveCompleteUnits >= MIN_POSITIVE_EVIDENCE.toFloat() &&
          (distinctCompleteSessions >= 2 || distinctCompleteDays >= 2)
      }

      val positiveScore = if (confirmedPositive) {
        (effectiveCompleteUnits * 2.0f) + (acc.bucketCompletes * 1.25f) + (acc.replays * 1.0f)
      } else {
        0f
      }

      val effectiveSkipUnits = if (explorationEnd == null) {
        acc.deliberateSkips.toFloat()
      } else {
        min(
          acc.initialSkips * AuraTimeAnalyzer.EXPLORATION_EVIDENCE_WEIGHT,
          AuraTimeAnalyzer.MAX_EXPLORATION_CONTEXT_BONUS,
        ) + acc.postSkips
      }
      val confirmedSkip = if (explorationEnd == null) {
        acc.deliberateSkips >= MIN_SKIP_EVIDENCE
      } else {
        acc.postSkips >= 1 && effectiveSkipUnits >= MIN_SKIP_EVIDENCE.toFloat()
      }

      val suppress = !isFav && confirmedSkip && acc.completes == 0

      val negativePenalty = when {
        isFav -> 0f
        confirmedSkip -> effectiveSkipUnits * 1.75f
        else -> 0f
      }

      val rawScore = positiveScore + favBaseline - negativePenalty
      val finalScore = if (isFav) rawScore.coerceAtLeast(1.5f) else rawScore
      val weightedCompletesTotal = min(
        acc.initialWeightedCompletes,
        AuraTimeAnalyzer.MAX_EXPLORATION_CONTEXT_BONUS,
      ) + acc.postWeightedCompletes

      results[id] = TrackAffinityResult(
        trackId = id,
        score = finalScore,
        completedCount = acc.completes,
        bucketCompletedCount = acc.bucketCompletes,
        deliberateSkipCount = acc.deliberateSkips,
        suppressed = suppress,
        replayCount = acc.replays,
        recencyWeightedScore = (weightedCompletesTotal * 2.0f + favBaseline - negativePenalty),
      )
    }
    return results
  }

  private fun feedbackStats(
    kindName: String,
    feedback: List<AuraFeedbackEntity>,
    effectiveNowMs: Long,
  ): FeedbackStats {
    if (feedback.isEmpty()) return FeedbackStats()
    val matching = feedback.filter { it.suggestionKind == kindName }
    if (matching.isEmpty()) return FeedbackStats()

    var accepted = 0
    var dismissed = 0
    var weightedAccepted = 0f
    var weightedDismissed = 0f

    matching.forEach { row ->
      val w = feedbackRecencyWeight(row.timestampMs, effectiveNowMs)
      when (row.outcome) {
        AuraFeedbackOutcome.ACCEPTED.name -> {
          accepted++
          weightedAccepted += w
        }
        AuraFeedbackOutcome.DISMISSED.name -> {
          dismissed++
          weightedDismissed += w
        }
      }
    }

    val delta = (weightedAccepted * 4f - weightedDismissed * 6f).roundToInt().coerceIn(-15, 10)
    return FeedbackStats(
      acceptedCount = accepted,
      dismissedCount = dismissed,
      weightedAccepted = weightedAccepted,
      weightedDismissed = weightedDismissed,
      delta = delta,
    )
  }

  fun evaluateDecision(
    events: List<AuraEventEntity>,
    favoriteIds: Set<String>,
    allTracks: List<AudioTrack>,
    profiles: List<PegelProfile> = emptyList(),
    savedDevices: List<PegelSavedDevice> = emptyList(),
    activeDevice: OutputDevice? = null,
    activeProfileId: Long? = null,
    currentBucket: AuraTimeBucket = AuraTimeAnalyzer.currentBucket(),
    dismissedKeys: Set<String> = emptySet(),
    learningEnabled: Boolean = true,
    feedback: List<AuraFeedbackEntity> = emptyList(),
    nowMs: Long = System.currentTimeMillis(),
    firstUseTimestampMs: Long? = null,
    activeTrack: AudioTrack? = null,
    activeRoute: String? = null,
    visibleVideos: List<VideoItem> = emptyList(),
    hiddenVideoIds: Set<String> = emptySet(),
    currentSoundState: SoundState = SoundState(),
    currentVisualizerStyle: VisualizerStyle = VisualizerStyle.LED_MATRIX,
    currentCanvasSettings: CanvasSettings = CanvasSettings(),
    currentVerseFontScale: Int? = null,
  ): AuraDecisionSummary {
    if (!learningEnabled) {
      return AuraDecisionSummary(restraintReason = AuraRestraintReason.LEARNING_DISABLED)
    }
    if (allTracks.isEmpty() || events.isEmpty()) {
      return AuraDecisionSummary(restraintReason = AuraRestraintReason.INSUFFICIENT_CONFIDENCE)
    }

    val latestTs = events.maxOfOrNull { it.timestampMs } ?: nowMs
    val effectiveNow = maxOf(nowMs, latestTs)
    if (AuraTimeAnalyzer.isInExplorationPhase(firstUseTimestampMs, effectiveNow)) {
      return AuraDecisionSummary(restraintReason = AuraRestraintReason.EXPLORATION_PHASE)
    }

    val explorationEnd = AuraTimeAnalyzer.explorationEndMs(firstUseTimestampMs)
    val trackById = allTracks.associateBy { it.id }

    val modelState = UnifiedBehavioralModel.build(
      events = events,
      favoriteIds = favoriteIds,
      allTracks = allTracks,
      activeDevice = activeDevice,
      activeTrack = activeTrack,
      activeRoute = activeRoute,
      hiddenVideoIds = hiddenVideoIds,
      nowMs = effectiveNow,
      firstUseTimestampMs = firstUseTimestampMs,
    )

    val affinities = scoreTracks(
      events = events,
      favoriteIds = favoriteIds,
      currentBucket = currentBucket,
      nowMs = effectiveNow,
      firstUseTimestampMs = firstUseTimestampMs,
    )

    val predictions = AuraPredictiveEngine.predict(
      modelState = modelState,
      events = events,
      favoriteIds = favoriteIds,
      allTracks = allTracks,
      profiles = profiles,
      savedDevices = savedDevices,
      visibleVideos = visibleVideos,
      hiddenVideoIds = hiddenVideoIds,
      currentSoundState = currentSoundState,
      activeProfileId = activeProfileId,
      currentVisualizerStyle = currentVisualizerStyle,
      currentCanvasSettings = currentCanvasSettings,
      currentVerseFontScale = currentVerseFontScale,
      trackAffinities = affinities,
    )

    val (isFatigued, fatigueScore) = computeGlobalFatigue(feedback, effectiveNow)
    if (isFatigued) {
      return AuraDecisionSummary(
        suggestions = emptyList(),
        restraintReason = AuraRestraintReason.FEEDBACK_FATIGUE,
        suppressedCount = predictions.size,
        fatigueScore = fatigueScore,
        activeContext = modelState.activeContext,
        predictions = predictions,
      )
    }

    data class RankedSuggestion(
      val suggestion: AuraSuggestion,
      val priorityScore: Int,
    )

    val candidates = mutableListOf<RankedSuggestion>()
    var suppressedCount = 0
    val isSkipFatigue = modelState.activeContext.recentSessionMomentum == AuraSessionMomentum.SKIP_FATIGUE

    // 1. Contextual Time-of-Day / Flow-Recovery Mix suggestion
    val timeMixKey = "time_mix_${currentBucket.name}"
    val timeMixFeedback = feedbackStats(AuraSuggestionKind.CONTEXTUAL_TIME_MIX.name, feedback, effectiveNow)
    if (timeMixKey in dismissedKeys || timeMixFeedback.isSuppressedByFeedback) {
      suppressedCount++
    } else {
      val rankedTracks = affinities.values
        .asSequence()
        .filter { !it.suppressed && it.trackId in trackById }
        .filter {
          (it.score > 0f && it.completedCount >= MIN_POSITIVE_EVIDENCE) ||
            (it.trackId in favoriteIds && (it.bucketCompletedCount >= 1 || isSkipFatigue))
        }
        .sortedWith(
          compareByDescending<TrackAffinityResult> { if (isSkipFatigue && it.trackId in favoriteIds) 1 else 0 }
            .thenByDescending { it.bucketCompletedCount }
            .thenByDescending { it.recencyWeightedScore }
            .thenByDescending { it.score }
            .thenByDescending { it.completedCount }
        )
        .toList()

      val totalEvidence = rankedTracks.sumOf { it.completedCount }.coerceAtLeast(rankedTracks.size)
      val requiredEvidence = MIN_POSITIVE_EVIDENCE + timeMixFeedback.netDismissals
      if (rankedTracks.isNotEmpty() && totalEvidence >= requiredEvidence) {
        val bucketFocusedCount = rankedTracks.count { it.bucketCompletedCount > 0 }
        val mixIds = rankedTracks.take(15).map { it.trackId }
        val evidence = if (bucketFocusedCount > 0) {
          rankedTracks.sumOf { it.bucketCompletedCount }.coerceAtLeast(totalEvidence)
        } else {
          totalEvidence
        }
        val confidence = (58 + min(totalEvidence * 5, 36) + timeMixFeedback.delta).coerceIn(45, 96)
        val recoveryBonus = if (isSkipFatigue) 8 else 0
        val contextReason = if (isSkipFatigue) {
          "Flow recovery: trusted anchors after ${modelState.activeContext.recentSkipStreak} skips"
        } else null
        candidates += RankedSuggestion(
          suggestion = AuraSuggestion(
            key = timeMixKey,
            kind = AuraSuggestionKind.CONTEXTUAL_TIME_MIX,
            timeBucket = currentBucket,
            targetTrackIds = mixIds,
            evidenceCount = evidence,
            confidencePercent = confidence,
            contextReason = contextReason,
          ),
          priorityScore = confidence + recoveryBonus + timeMixFeedback.rankAdjustment,
        )
      }
    }

    // 2. Contextual Sound Profile Match (prioritizes active device link over static bucket)
    val explicitBoundProfileId = activeDevice?.key?.let { key ->
      savedDevices.firstOrNull { it.key == key }?.profileId
    }
    val profileFeedback = feedbackStats(AuraSuggestionKind.SOUND_PROFILE_MATCH.name, feedback, effectiveNow)
    if (explicitBoundProfileId == null && profiles.isNotEmpty()) {
      if (profileFeedback.isSuppressedByFeedback) {
        suppressedCount++
      } else {
        val profilesById = profiles.associateBy { it.id }
        val contextProfileEvents = events.filter { ev ->
          ev.eventType == AuraEventTypes.PROFILE_APPLIED &&
            ev.profileId != null &&
            ev.profileId != activeProfileId &&
            ev.profileId in profilesById &&
            (AuraTimeAnalyzer.bucketForHour(ev.hourOfDay) == currentBucket ||
              (activeDevice != null && ev.deviceKey == activeDevice.key))
        }
        val byProfile = contextProfileEvents.groupBy { it.profileId!! }
        val topProfileMatch = byProfile.entries
          .mapNotNull { (pid, evs) ->
            val initialCount = evs.count { AuraTimeAnalyzer.isInitialExplorationEvent(it.timestampMs, explorationEnd) }
            val postCount = evs.size - initialCount
            val distinctSessions = AuraTimeAnalyzer.countDistinctSessions(evs.map { it.timestampMs })
            val distinctDays = AuraTimeAnalyzer.countDistinctDays(evs.map { it.timestampMs })
            val deviceMatches = activeDevice != null && evs.count { it.deviceKey == activeDevice.key } > 0
            val effectiveCount = if (explorationEnd == null) {
              evs.size.toFloat()
            } else {
              min(
                initialCount * AuraTimeAnalyzer.EXPLORATION_EVIDENCE_WEIGHT,
                AuraTimeAnalyzer.MAX_EXPLORATION_CONTEXT_BONUS,
              ) + postCount
            }
            val passesExploration = explorationEnd == null ||
              (postCount >= 2 && (distinctSessions >= 2 || distinctDays >= 2))
            val required = (MIN_PROFILE_MATCH_EVIDENCE + profileFeedback.netDismissals).toFloat()
            if (passesExploration && effectiveCount >= required) {
              val score = effectiveCount + (if (deviceMatches) 1.5f else 0f)
              Triple(pid, evs.size, score)
            } else null
          }
          .maxByOrNull { it.third }

        if (topProfileMatch != null) {
          val targetProfile = profilesById[topProfileMatch.first]
          if (targetProfile != null) {
            val profileKey = "sound_profile_${targetProfile.id}_${currentBucket.name}"
            if (profileKey in dismissedKeys) {
              suppressedCount++
            } else {
              val hasDeviceLink = activeDevice != null && modelState.crossDomainLinks.any {
                it.sourceDomain == "DEVICE" &&
                  it.sourceKey == activeDevice.key &&
                  it.targetDomain == "RESONANCE_PROFILE" &&
                  it.targetKey == targetProfile.id.toString()
              }
              val confidence = (62 + min(topProfileMatch.second * 8, 33) + profileFeedback.delta).coerceIn(45, 96)
              val contextBonus = if (hasDeviceLink) 8 else 0
              candidates += RankedSuggestion(
                suggestion = AuraSuggestion(
                  key = profileKey,
                  kind = AuraSuggestionKind.SOUND_PROFILE_MATCH,
                  timeBucket = currentBucket,
                  targetProfileId = targetProfile.id,
                  targetProfileName = targetProfile.name,
                  targetDeviceLabel = activeDevice?.label,
                  evidenceCount = topProfileMatch.second,
                  confidencePercent = confidence,
                  contextReason = if (hasDeviceLink) "Paired with ${activeDevice.label}" else null,
                ),
                priorityScore = confidence + contextBonus + profileFeedback.rankAdjustment,
              )
            }
          }
        }
      }
    }

    // 3. Artist Focus (sourced directly from UnifiedBehavioralModel)
    val artistFocusFeedback = feedbackStats(AuraSuggestionKind.ARTIST_FOCUS.name, feedback, effectiveNow)
    val bestArtistProfile = modelState.artistProfiles.values
      .filter { profile ->
        val effectiveCompletes = if (explorationEnd == null) {
          profile.completes.toFloat()
        } else {
          min(
            (profile.completes - profile.postCompletes) * AuraTimeAnalyzer.EXPLORATION_EVIDENCE_WEIGHT,
            AuraTimeAnalyzer.MAX_EXPLORATION_CONTEXT_BONUS,
          ) + profile.postCompletes
        }
        val passesExploration = explorationEnd == null || (
          profile.postCompletes >= 2 &&
            (profile.distinctPostSessions >= 2 || profile.distinctPostDays >= 2)
          )
        passesExploration &&
          effectiveCompletes >= (MIN_ARTIST_FOCUS_COMPLETIONS + artistFocusFeedback.netDismissals) &&
          profile.completes > profile.skips * 2
      }
      .maxByOrNull { it.completes }

    if (bestArtistProfile != null) {
      if (artistFocusFeedback.isSuppressedByFeedback) {
        suppressedCount++
      } else {
        val artistName = bestArtistProfile.artist
        val artistKey = "artist_focus_${artistName.lowercase(Locale.US)}"
        if (artistKey in dismissedKeys) {
          suppressedCount++
        } else {
          val artistTrackIds = allTracks
            .filter { it.artist.equals(artistName, ignoreCase = true) }
            .map { it.id }
          if (artistTrackIds.isNotEmpty()) {
            val confidence = (60 + min(bestArtistProfile.completes * 6, 35) + artistFocusFeedback.delta).coerceIn(45, 96)
            val contextBoost = if (modelState.activeContext.activeArtist?.equals(artistName, ignoreCase = true) == true) 4 else 0
            candidates += RankedSuggestion(
              suggestion = AuraSuggestion(
                key = artistKey,
                kind = AuraSuggestionKind.ARTIST_FOCUS,
                targetTrackIds = artistTrackIds,
                targetArtist = artistName,
                evidenceCount = bestArtistProfile.completes,
                confidencePercent = confidence,
              ),
              priorityScore = confidence + contextBoost + artistFocusFeedback.rankAdjustment,
            )
          }
        }
      }
    }

    // 4. Emerging Taste Shift Mix (multi-session post-exploration via UnifiedBehavioralModel)
    val emergingFeedback = feedbackStats(AuraSuggestionKind.EMERGING_TASTE_MIX.name, feedback, effectiveNow)
    if (emergingFeedback.isSuppressedByFeedback) {
      suppressedCount++
    } else {
      val emergingProfile = modelState.artistProfiles.values
        .filter { profile ->
          val passesSessionRule = profile.distinctRecentSessions >= AuraTimeAnalyzer.MIN_EMERGING_DISTINCT_SESSIONS &&
            (explorationEnd == null ||
              (profile.postCompletes >= MIN_POSITIVE_EVIDENCE &&
                profile.distinctPostRecentSessions >= AuraTimeAnalyzer.MIN_EMERGING_DISTINCT_SESSIONS))
          val effectiveRecent = if (explorationEnd == null) {
            profile.recentCompletes.toFloat()
          } else {
            min(
              (profile.recentCompletes - profile.postCompletes.coerceAtMost(profile.recentCompletes)) * AuraTimeAnalyzer.EXPLORATION_EVIDENCE_WEIGHT,
              AuraTimeAnalyzer.MAX_EXPLORATION_CONTEXT_BONUS,
            ) + profile.postCompletes.coerceAtMost(profile.recentCompletes)
          }
          val effectiveOlder = if (explorationEnd == null) {
            profile.olderCompletes.toFloat()
          } else {
            min(
              profile.olderCompletes * AuraTimeAnalyzer.EXPLORATION_EVIDENCE_WEIGHT,
              AuraTimeAnalyzer.MAX_EXPLORATION_CONTEXT_BONUS,
            )
          }
          profile.stage == AuraTasteStage.EMERGING_REPEATED &&
            passesSessionRule &&
            effectiveRecent >= (MIN_POSITIVE_EVIDENCE + emergingFeedback.netDismissals) &&
            effectiveRecent > effectiveOlder * 2f &&
            profile.recentCompletes > profile.skips * 2 &&
            !profile.artist.equals(bestArtistProfile?.artist, ignoreCase = true)
        }
        .maxByOrNull { it.recentCompletes }

      if (emergingProfile != null) {
        val artistName = emergingProfile.artist
        val emergingKey = "emerging_taste_${artistName.lowercase(Locale.US)}"
        if (emergingKey in dismissedKeys) {
          suppressedCount++
        } else {
          val trackIds = allTracks
            .filter { it.artist.equals(artistName, ignoreCase = true) }
            .map { it.id }
          if (trackIds.isNotEmpty()) {
            val confidence = (58 + min(emergingProfile.recentCompletes * 8, 32) + emergingFeedback.delta).coerceIn(45, 92)
            candidates += RankedSuggestion(
              suggestion = AuraSuggestion(
                key = emergingKey,
                kind = AuraSuggestionKind.EMERGING_TASTE_MIX,
                targetTrackIds = trackIds,
                targetArtist = artistName,
                evidenceCount = emergingProfile.recentCompletes,
                confidencePercent = confidence,
                isEmergingSignal = true,
              ),
              priorityScore = confidence + emergingFeedback.rankAdjustment,
            )
          }
        }
      }
    }

    // 5. Controlled Discovery: safe unfamiliar/under-explored bridged tracks (suppressed during skip fatigue)
    val discoveryFeedback = feedbackStats(AuraSuggestionKind.CONTROLLED_DISCOVERY.name, feedback, effectiveNow)
    if (!isSkipFatigue) {
      if (discoveryFeedback.isSuppressedByFeedback) {
        suppressedCount++
      } else {
        val discoveryCandidates = AuraPredictiveEngine.selectDiscoveryCandidates(
          modelState = modelState,
          events = events,
          favoriteIds = favoriteIds,
          allTracks = allTracks,
          trackAffinities = affinities,
        )
        if (discoveryCandidates.isNotEmpty()) {
          val lead = discoveryCandidates.first()
          val discoveryKey = "controlled_discovery_${lead.artist.lowercase(Locale.US)}"
          if (discoveryKey in dismissedKeys) {
            suppressedCount++
          } else {
            val evidenceCount = (modelState.artistProfiles[lead.artist]?.distinctSessions ?: 2).coerceAtLeast(2)
            val confidence = (56 + min(discoveryCandidates.size * 5, 22) + discoveryFeedback.delta).coerceIn(45, 84)
            val momentumBonus = if (modelState.activeContext.recentSessionMomentum == AuraSessionMomentum.HIGH_ENGAGEMENT) 4 else 0
            candidates += RankedSuggestion(
              suggestion = AuraSuggestion(
                key = discoveryKey,
                kind = AuraSuggestionKind.CONTROLLED_DISCOVERY,
                targetTrackIds = discoveryCandidates.take(8).map { it.trackId },
                targetArtist = lead.artist,
                evidenceCount = evidenceCount,
                confidencePercent = confidence,
                isDiscovery = true,
                contextReason = lead.bridgeReason,
              ),
              priorityScore = confidence + momentumBonus + discoveryFeedback.rankAdjustment,
            )
          }
        }
      }
    }

    val chosen = candidates
      .sortedWith(
        compareByDescending<RankedSuggestion> { it.priorityScore }
          .thenByDescending { it.suggestion.confidencePercent }
          .thenByDescending { it.suggestion.evidenceCount }
      )
      .take(3)
      .map { it.suggestion }

    val restraint = when {
      chosen.isNotEmpty() -> AuraRestraintReason.NONE
      suppressedCount > 0 -> AuraRestraintReason.RECENT_DISMISSAL_COOLDOWN
      else -> AuraRestraintReason.INSUFFICIENT_CONFIDENCE
    }

    return AuraDecisionSummary(
      suggestions = chosen,
      restraintReason = restraint,
      suppressedCount = suppressedCount,
      fatigueScore = fatigueScore,
      activeContext = modelState.activeContext,
      predictions = predictions,
    )
  }

  fun generateSuggestions(
    events: List<AuraEventEntity>,
    favoriteIds: Set<String>,
    allTracks: List<AudioTrack>,
    profiles: List<PegelProfile> = emptyList(),
    savedDevices: List<PegelSavedDevice> = emptyList(),
    activeDevice: OutputDevice? = null,
    activeProfileId: Long? = null,
    currentBucket: AuraTimeBucket = AuraTimeAnalyzer.currentBucket(),
    dismissedKeys: Set<String> = emptySet(),
    learningEnabled: Boolean = true,
    feedback: List<AuraFeedbackEntity> = emptyList(),
    nowMs: Long = System.currentTimeMillis(),
    firstUseTimestampMs: Long? = null,
    activeTrack: AudioTrack? = null,
    activeRoute: String? = null,
    visibleVideos: List<VideoItem> = emptyList(),
    hiddenVideoIds: Set<String> = emptySet(),
    currentSoundState: SoundState = SoundState(),
    currentVisualizerStyle: VisualizerStyle = VisualizerStyle.LED_MATRIX,
    currentCanvasSettings: CanvasSettings = CanvasSettings(),
    currentVerseFontScale: Int? = null,
  ): List<AuraSuggestion> = evaluateDecision(
    events = events,
    favoriteIds = favoriteIds,
    allTracks = allTracks,
    profiles = profiles,
    savedDevices = savedDevices,
    activeDevice = activeDevice,
    activeProfileId = activeProfileId,
    currentBucket = currentBucket,
    dismissedKeys = dismissedKeys,
    learningEnabled = learningEnabled,
    feedback = feedback,
    nowMs = nowMs,
    firstUseTimestampMs = firstUseTimestampMs,
    activeTrack = activeTrack,
    activeRoute = activeRoute,
    visibleVideos = visibleVideos,
    hiddenVideoIds = hiddenVideoIds,
    currentSoundState = currentSoundState,
    currentVisualizerStyle = currentVisualizerStyle,
    currentCanvasSettings = currentCanvasSettings,
    currentVerseFontScale = currentVerseFontScale,
  ).suggestions

  /**
   * Produces domain-specific adaptive guidance consumed by Home, Video Core, Resonance,
   * Canvas, Verse, and Echo. All recommendations are non-mutating and require user consent.
   */
  fun synthesizeUnifiedInsights(
    events: List<AuraEventEntity>,
    stats: AuraStatsSnapshot,
    suggestions: List<AuraSuggestion>,
    visibleVideos: List<VideoItem>,
    hiddenVideoIds: Set<String>,
    activeDevice: OutputDevice?,
    savedDevices: List<PegelSavedDevice>,
    currentSoundState: SoundState,
    activeProfileId: Long?,
    currentVisualizerStyle: VisualizerStyle,
    currentCanvasSettings: CanvasSettings,
    currentVerseFontScale: Int?,
    dismissedKeys: Set<String>,
    learningEnabled: Boolean,
    currentBucket: AuraTimeBucket = AuraTimeAnalyzer.currentBucket(),
    feedback: List<AuraFeedbackEntity> = emptyList(),
    nowMs: Long = System.currentTimeMillis(),
    firstUseTimestampMs: Long? = null,
    activeTrack: AudioTrack? = null,
    activeRoute: String? = null,
    allTracks: List<AudioTrack> = emptyList(),
  ): AuraUnifiedInsights {
    if (!learningEnabled) {
      return AuraUnifiedInsights(restraintReason = AuraRestraintReason.LEARNING_DISABLED)
    }

    val latestTs = events.maxOfOrNull { it.timestampMs } ?: nowMs
    val effectiveNow = maxOf(nowMs, latestTs)
    if (AuraTimeAnalyzer.isInExplorationPhase(firstUseTimestampMs, effectiveNow)) {
      return AuraUnifiedInsights(
        echoAdaptivity = stats.echoAdaptivity,
        restraintReason = AuraRestraintReason.EXPLORATION_PHASE,
      )
    }
    val explorationEnd = AuraTimeAnalyzer.explorationEndMs(firstUseTimestampMs)
    val modelState = UnifiedBehavioralModel.build(
      events = events,
      allTracks = allTracks,
      activeDevice = activeDevice,
      activeTrack = activeTrack,
      activeRoute = activeRoute,
      hiddenVideoIds = hiddenVideoIds,
      nowMs = effectiveNow,
      firstUseTimestampMs = firstUseTimestampMs,
    )

    val (isFatigued, _) = computeGlobalFatigue(feedback, effectiveNow)

    // 1. Home Insight (frequent destination ranked with contextual weighting + shift + top suggestion)
    val destCounts = linkedMapOf<AuraQuickDestination, MutableList<Long>>()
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
        }
        if (dest != null) {
          destCounts.getOrPut(dest) { mutableListOf() }.add(ev.timestampMs)
        }
      }
    val rankedDests = destCounts.entries
      .filter { (_, timestamps) ->
        if (explorationEnd == null) {
          timestamps.size >= 2
        } else {
          val post = timestamps.filter { !AuraTimeAnalyzer.isInitialExplorationEvent(it, explorationEnd) }
          post.size >= 2 || (post.size >= 1 && AuraTimeAnalyzer.countDistinctSessions(timestamps) >= 2)
        }
      }
      .sortedByDescending { modelState.contextualDestinations[it.key] ?: it.value.size }
      .map { it.key }
    val primaryDest = rankedDests.firstOrNull()
    val secondaryDest = rankedDests.getOrNull(1)
    val highlightedShift = stats.behavioralShifts.firstOrNull()
    val topSuggestion = if (isFatigued) null else suggestions.firstOrNull()
    val homeHasSignal = primaryDest != null || topSuggestion != null || highlightedShift != null

    val homeInsight = AuraHomeInsight(
      hasMeaningfulSignal = homeHasSignal,
      currentBucket = currentBucket,
      preferredDestination = primaryDest,
      secondaryDestination = secondaryDest,
      highlightedShift = highlightedShift,
      topSuggestion = topSuggestion,
    )

    if (isFatigued) {
      return AuraUnifiedInsights(
        homeInsight = homeInsight,
        echoAdaptivity = stats.echoAdaptivity,
        predictions = stats.predictions,
        crossDomainLinks = modelState.crossDomainLinks,
        restraintReason = AuraRestraintReason.FEEDBACK_FATIGUE,
        activeContext = modelState.activeContext,
      )
    }

    // 2. Video Core Recommendations (strictly excludes hidden vault IDs)
    val visibleById = visibleVideos
      .filter { it.id !in hiddenVideoIds && it.isAccessible }
      .associateBy { it.id }

    val videoFeedback = feedbackStats("VIDEO_PICK", feedback, effectiveNow)
    val postVideoWatchCounts = if (explorationEnd == null) {
      null
    } else {
      events.asSequence()
        .filter {
          it.eventType == AuraEventTypes.VIDEO_SESSION &&
            !AuraTimeAnalyzer.isInitialExplorationEvent(it.timestampMs, explorationEnd) &&
            it.mediaId.isNotBlank()
        }
        .groupingBy { it.mediaId }
        .eachCount()
    }

    val videoRecs = if (videoFeedback.isSuppressedByFeedback) {
      emptyList()
    } else {
      stats.topVideos
        .asSequence()
        .filter { stat ->
          val postOk = postVideoWatchCounts == null || (postVideoWatchCounts[stat.videoId] ?: 0) >= 1
          stat.videoId !in hiddenVideoIds &&
            stat.videoId in visibleById &&
            postOk &&
            (stat.watchCount >= 2 || stat.rewatchCount >= 1)
        }
        .mapNotNull { stat ->
          val key = "video_rec_${stat.videoId}"
          if (key in dismissedKeys) return@mapNotNull null
          val evidence = stat.watchCount + stat.rewatchCount
          if (evidence < 2 + videoFeedback.netDismissals) return@mapNotNull null
          AuraVideoRecommendation(
            key = key,
            videoId = stat.videoId,
            title = visibleById[stat.videoId]?.displayTitle ?: stat.title,
            evidenceCount = evidence,
            confidencePercent = (58 + min(evidence * 9, 36) + videoFeedback.delta).coerceIn(45, 94),
            isRewatchPattern = stat.rewatchCount > 0 || stat.completedCount >= 2,
          )
        }
        .take(2)
        .toList()
    }

    // 3. Resonance Sound Recommendation (device-specific DSP prioritized over global average)
    val explicitBound = activeDevice?.key?.let { key -> savedDevices.firstOrNull { it.key == key }?.profileId } != null
    val profileSuggestion = suggestions.firstOrNull { it.kind == AuraSuggestionKind.SOUND_PROFILE_MATCH }
    val soundFeedback = feedbackStats("RESONANCE_SOUND", feedback, effectiveNow)
    val activeDevicePref = activeDevice?.key?.let { modelState.deviceSoundPreferences[it] }
    val eligibleDevicePref = activeDevicePref?.takeIf { pref ->
      pref.sampleCount >= (2 + soundFeedback.netDismissals) &&
        (explorationEnd == null || pref.distinctSessions >= 2)
    }

    val soundRec = when {
      explicitBound || soundFeedback.isSuppressedByFeedback -> null
      profileSuggestion != null && profileSuggestion.key !in dismissedKeys -> {
        AuraSoundRecommendation(
          key = profileSuggestion.key,
          profileId = profileSuggestion.targetProfileId,
          profileName = profileSuggestion.targetProfileName,
          deviceLabel = activeDevice?.label ?: profileSuggestion.targetDeviceLabel,
          evidenceCount = profileSuggestion.evidenceCount,
          confidencePercent = profileSuggestion.confidencePercent,
        )
      }
      eligibleDevicePref != null && activeProfileId == null -> {
        val differs = (eligibleDevicePref.reverbRoom != ReverbRoom.NONE && currentSoundState.reverb != eligibleDevicePref.reverbRoom) ||
          (abs(currentSoundState.bassStrength - eligibleDevicePref.avgBassStrength) >= 0.20f)
        val soundKey = "sound_device_${activeDevice.key}_${eligibleDevicePref.reverbRoom.name}_${(eligibleDevicePref.avgBassStrength * 10).roundToInt()}"
        if (differs && soundKey !in dismissedKeys) {
          AuraSoundRecommendation(
            key = soundKey,
            profileId = null,
            profileName = null,
            deviceLabel = activeDevice.label,
            reverbRoom = eligibleDevicePref.reverbRoom,
            bassStrength = eligibleDevicePref.avgBassStrength,
            loudnessStrength = eligibleDevicePref.avgLoudnessStrength,
            virtualizerStrength = eligibleDevicePref.avgVirtualizerStrength,
            evidenceCount = eligibleDevicePref.sampleCount,
            confidencePercent = (eligibleDevicePref.confidencePercent + soundFeedback.delta).coerceIn(45, 94),
          )
        } else null
      }
      stats.soundInsight != null &&
        stats.soundInsight.sampleCount >= (MIN_SOUND_ADAPT_EVIDENCE + soundFeedback.netDismissals) &&
        activeProfileId == null -> {
        val si = stats.soundInsight
        val differsSignificantly =
          (si.dominantReverb != ReverbRoom.NONE && currentSoundState.reverb != si.dominantReverb) ||
            (si.avgBassStrength >= 0.35f && currentSoundState.bassStrength < 0.15f)
        val soundKey = "sound_adapt_${si.dominantReverb.name}_${(si.avgBassStrength * 10).roundToInt()}"
        if (differsSignificantly && soundKey !in dismissedKeys) {
          AuraSoundRecommendation(
            key = soundKey,
            profileId = null,
            profileName = null,
            deviceLabel = activeDevice?.label ?: si.preferredDeviceLabel,
            reverbRoom = si.dominantReverb,
            bassStrength = si.avgBassStrength,
            loudnessStrength = si.avgLoudnessStrength,
            virtualizerStrength = si.avgVirtualizerStrength,
            evidenceCount = si.sampleCount,
            confidencePercent = (si.confidencePercent + soundFeedback.delta).coerceIn(45, 94),
          )
        } else null
      }
      else -> null
    }

    // 4. Canvas Visual Recommendation (protects deliberate recent user choices from historical reversal)
    val canvasFeedback = feedbackStats("CANVAS_STYLE", feedback, effectiveNow)
    val canvasRec = if (canvasFeedback.isSuppressedByFeedback) {
      null
    } else {
      synthesizeProtectedCanvasRecommendation(
        events = events,
        stats = stats,
        currentVisualizerStyle = currentVisualizerStyle,
        currentCanvasSettings = currentCanvasSettings,
        dismissedKeys = dismissedKeys,
        canvasFeedback = canvasFeedback,
        effectiveNow = effectiveNow,
        explorationEnd = explorationEnd,
      )
    }

    // 5. Verse Typography / Reading Habit Recommendation (protects deliberate recent font scale changes)
    val verseFeedback = feedbackStats("VERSE_STYLE", feedback, effectiveNow)
    val verseRec = if (verseFeedback.isSuppressedByFeedback) {
      null
    } else {
      synthesizeProtectedVerseRecommendation(
        events = events,
        stats = stats,
        currentVerseFontScale = currentVerseFontScale,
        dismissedKeys = dismissedKeys,
        verseFeedback = verseFeedback,
        effectiveNow = effectiveNow,
        explorationEnd = explorationEnd,
      )
    }

    return AuraUnifiedInsights(
      homeInsight = homeInsight,
      videoRecommendations = videoRecs,
      soundRecommendation = soundRec,
      canvasRecommendation = canvasRec,
      verseRecommendation = verseRec,
      echoAdaptivity = stats.echoAdaptivity,
      predictions = stats.predictions,
      crossDomainLinks = modelState.crossDomainLinks,
      restraintReason = AuraRestraintReason.NONE,
      activeContext = modelState.activeContext,
    )
  }

  private fun synthesizeProtectedCanvasRecommendation(
    events: List<AuraEventEntity>,
    stats: AuraStatsSnapshot,
    currentVisualizerStyle: VisualizerStyle,
    currentCanvasSettings: CanvasSettings,
    dismissedKeys: Set<String>,
    canvasFeedback: FeedbackStats,
    effectiveNow: Long,
    explorationEnd: Long?,
  ): AuraCanvasRecommendation? {
    val canvasInsight = stats.canvasInsight ?: return null
    data class ParsedCanvas(
      val timestampMs: Long,
      val style: VisualizerStyle,
      val smoothing: CanvasSmoothingPreset,
      val tilt: CanvasFrequencyTilt,
      val refresh: CanvasRefreshRateMode,
    )

    val parsed = events.asSequence()
      .filter { it.eventType == AuraEventTypes.CANVAS_UPDATED }
      .sortedBy { it.timestampMs }
      .mapNotNull { ev ->
        val parts = ev.reasonOrDetail.split('|')
        if (parts.size < 5) null else ParsedCanvas(
          timestampMs = ev.timestampMs,
          style = VisualizerStyle.fromWireName(parts[0]),
          smoothing = CanvasSmoothingPreset.fromWireName(parts[1]),
          tilt = CanvasFrequencyTilt.fromWireName(parts[2]),
          refresh = CanvasRefreshRateMode.fromWireName(parts[4]),
        )
      }
      .toList()

    if (parsed.isEmpty()) return null

    // Find the user's most recent Canvas event matching their active state.
    val lastMatchingCurrentTs = parsed.lastOrNull { ev ->
      ev.style == currentVisualizerStyle &&
        ev.smoothing == currentCanvasSettings.smoothing &&
        ev.tilt == currentCanvasSettings.frequencyTilt &&
        ev.refresh == currentCanvasSettings.refreshRateMode
    }?.timestampMs ?: parsed.lastOrNull { ev ->
      ev.style == currentVisualizerStyle
    }?.timestampMs

    val requiredEvidence = MIN_CANVAS_ADAPT_EVIDENCE + canvasFeedback.netDismissals

    if (lastMatchingCurrentTs != null) {
      val sinceChangeMs = (effectiveNow - lastMatchingCurrentTs).coerceAtLeast(0L)
      val postChange = parsed.filter { it.timestampMs > lastMatchingCurrentTs }
      val postSupporting = postChange.filter { ev ->
        ev.style != currentVisualizerStyle ||
          ev.smoothing != currentCanvasSettings.smoothing ||
          ev.tilt != currentCanvasSettings.frequencyTilt ||
          ev.refresh != currentCanvasSettings.refreshRateMode
      }
      if (sinceChangeMs < AuraTimeAnalyzer.DELIBERATE_CHANGE_COOLDOWN_MS &&
        postSupporting.size < requiredEvidence + 1
      ) {
        return null
      }
      if (postSupporting.size < requiredEvidence) {
        return null
      }
      val topPostStyle = postSupporting.groupingBy { it.style }.eachCount().maxByOrNull { it.value }!!.key
      val topPostSmooth = postSupporting.groupingBy { it.smoothing }.eachCount().maxByOrNull { it.value }!!.key
      val topPostTilt = postSupporting.groupingBy { it.tilt }.eachCount().maxByOrNull { it.value }!!.key
      val topPostRefresh = postSupporting.groupingBy { it.refresh }.eachCount().maxByOrNull { it.value }!!.key
      val canvasKey = "canvas_adapt_${topPostStyle.wireName}_${topPostRefresh.wireName}"
      if (canvasKey in dismissedKeys) return null
      return AuraCanvasRecommendation(
        key = canvasKey,
        targetStyle = topPostStyle,
        targetSettings = currentCanvasSettings.copy(
          smoothing = topPostSmooth,
          frequencyTilt = topPostTilt,
          refreshRateMode = topPostRefresh,
        ).normalized(),
        evidenceCount = postSupporting.size,
        confidencePercent = (55 + min(postSupporting.size * 9, 39) + canvasFeedback.delta).coerceIn(45, 94),
      )
    }

    val eligibleCount = if (explorationEnd == null) {
      canvasInsight.sampleCount
    } else {
      parsed.count { !AuraTimeAnalyzer.isInitialExplorationEvent(it.timestampMs, explorationEnd) }
    }
    if (eligibleCount < requiredEvidence) return null

    val differs = currentVisualizerStyle != canvasInsight.preferredStyle ||
      currentCanvasSettings.refreshRateMode != canvasInsight.preferredRefreshMode ||
      currentCanvasSettings.smoothing != canvasInsight.preferredSmoothing ||
      currentCanvasSettings.frequencyTilt != canvasInsight.preferredTilt
    val canvasKey = "canvas_adapt_${canvasInsight.preferredStyle.wireName}_${canvasInsight.preferredRefreshMode.wireName}"
    return if (differs && canvasKey !in dismissedKeys) {
      AuraCanvasRecommendation(
        key = canvasKey,
        targetStyle = canvasInsight.preferredStyle,
        targetSettings = currentCanvasSettings.copy(
          smoothing = canvasInsight.preferredSmoothing,
          frequencyTilt = canvasInsight.preferredTilt,
          refreshRateMode = canvasInsight.preferredRefreshMode,
        ).normalized(),
        evidenceCount = canvasInsight.sampleCount,
        confidencePercent = (canvasInsight.confidencePercent + canvasFeedback.delta).coerceIn(45, 94),
      )
    } else null
  }

  private fun synthesizeProtectedVerseRecommendation(
    events: List<AuraEventEntity>,
    stats: AuraStatsSnapshot,
    currentVerseFontScale: Int?,
    dismissedKeys: Set<String>,
    verseFeedback: FeedbackStats,
    effectiveNow: Long,
    explorationEnd: Long?,
  ): AuraVerseRecommendation? {
    if (currentVerseFontScale == null || stats.verseInsight == null) return null

    data class ParsedFont(val timestampMs: Long, val fontScale: Int)
    val fontEvents = events.asSequence()
      .filter { it.eventType == AuraEventTypes.VERSE_ACTION && it.reasonOrDetail.startsWith("font_scale|") }
      .sortedBy { it.timestampMs }
      .mapNotNull { ev ->
        val scale = ev.reasonOrDetail.split('|').getOrNull(1)?.toIntOrNull()
        if (scale != null && scale in 0..2) ParsedFont(ev.timestampMs, scale) else null
      }
      .toList()

    if (fontEvents.isEmpty()) return null

    val requiredEvidence = MIN_VERSE_ADAPT_EVIDENCE + verseFeedback.netDismissals
    val lastMatchingCurrentTs = fontEvents.lastOrNull { it.fontScale == currentVerseFontScale }?.timestampMs

    if (lastMatchingCurrentTs != null) {
      val sinceChangeMs = (effectiveNow - lastMatchingCurrentTs).coerceAtLeast(0L)
      val postDiffering = fontEvents.filter {
        it.timestampMs > lastMatchingCurrentTs && it.fontScale != currentVerseFontScale
      }
      if (sinceChangeMs < AuraTimeAnalyzer.DELIBERATE_CHANGE_COOLDOWN_MS &&
        postDiffering.size < requiredEvidence + 1
      ) {
        return null
      }
      if (postDiffering.size < requiredEvidence) {
        return null
      }
      val targetScale = postDiffering.groupingBy { it.fontScale }.eachCount().maxByOrNull { it.value }!!.key
      val verseKey = "verse_font_$targetScale"
      if (verseKey in dismissedKeys) return null
      return AuraVerseRecommendation(
        key = verseKey,
        targetFontScaleLevel = targetScale,
        evidenceCount = postDiffering.size,
        confidencePercent = (54 + min(postDiffering.size * 7, 40) + verseFeedback.delta).coerceIn(45, 94),
      )
    }

    val eligibleCount = if (explorationEnd == null) {
      fontEvents.size
    } else {
      fontEvents.count { !AuraTimeAnalyzer.isInitialExplorationEvent(it.timestampMs, explorationEnd) }
    }
    val vi = stats.verseInsight
    val verseKey = "verse_font_${vi.preferredFontScaleLevel}"
    return if (eligibleCount >= requiredEvidence &&
      currentVerseFontScale != vi.preferredFontScaleLevel &&
      verseKey !in dismissedKeys
    ) {
      AuraVerseRecommendation(
        key = verseKey,
        targetFontScaleLevel = vi.preferredFontScaleLevel,
        evidenceCount = fontEvents.size,
        confidencePercent = (vi.confidencePercent + verseFeedback.delta).coerceIn(45, 94),
      )
    } else null
  }
}


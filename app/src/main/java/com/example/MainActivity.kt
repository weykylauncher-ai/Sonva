package com.example

import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import com.example.playback.EchoAdaptivePrefs
import com.example.playback.ExternalAudioResolver
import com.example.playback.MediaEngineHolder
import com.example.playback.NewAudioNotificationHelper
import com.example.playback.events.SonvaDomainEvent
import com.example.playback.events.SonvaEventBus
import com.example.ui.SonvaApp
import com.example.ui.viewmodel.SonvaLibraryViewModel
import com.example.ui.viewmodel.SonvaPlayerViewModel

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val isExternalAudioLaunch = savedInstanceState == null &&
      ExternalAudioResolver.isExternalAudioIntent(intent)
    if (savedInstanceState == null) {
      requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
      handleEchoNotificationIntent(intent)
    }
    enableEdgeToEdge()
    MediaEngineHolder.prepareForAppLaunch(this, skipSessionRestore = isExternalAudioLaunch)
    if (isExternalAudioLaunch) {
      handleExternalAudioIntent(intent)
    }
    setContent {
      SonvaApp()
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    handleEchoNotificationIntent(intent)
    handleExternalAudioIntent(intent)
  }

  private fun handleExternalAudioIntent(intent: Intent?) {
    val safeIntent = intent ?: return
    if (!ExternalAudioResolver.isExternalAudioIntent(safeIntent)) return
    ExternalAudioResolver.preserveReadPermissionIfPersistable(this, safeIntent)
    val provider = ViewModelProvider(this)
    val libraryTracks = provider[SonvaLibraryViewModel::class.java].audioTracks.value
    provider[SonvaPlayerViewModel::class.java].openExternalAudioIntent(safeIntent, libraryTracks)
  }

  private fun handleEchoNotificationIntent(intent: Intent?) {
    if (intent?.getBooleanExtra(NewAudioNotificationHelper.EXTRA_FROM_ECHO_NOTIFICATION, false) == true) {
      intent.removeExtra(NewAudioNotificationHelper.EXTRA_FROM_ECHO_NOTIFICATION)
      if (EchoAdaptivePrefs.isLearningEnabled(this)) {
        EchoAdaptivePrefs.onNotificationOpened(this)
        SonvaEventBus.emit(SonvaDomainEvent.EchoNotificationInteraction(outcome = "opened"))
      }
    }
  }
}

package com.ridemode.app.media

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.view.KeyEvent
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.DiagEvent
import com.ridemode.app.diagnostics.DiagSink
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.diagnostics.Subsystem
import kotlinx.coroutines.delay

sealed interface MediaOpResult {
    data object Ok : MediaOpResult
    data class PlayerLaunched(val appLabel: String, val playbackStarted: Boolean) : MediaOpResult
    data object NoMedia : MediaOpResult
    data object NoListenerPermission : MediaOpResult
}

data class InstalledApp(
    val packageName: String,
    val label: String,
)

interface MediaControl {
    suspend fun playOrResume(preferredPlayerPackage: String?, hasListenerAccess: Boolean): MediaOpResult
    fun pause(hasListenerAccess: Boolean): MediaOpResult
    fun next(hasListenerAccess: Boolean): MediaOpResult
    fun previous(hasListenerAccess: Boolean): MediaOpResult
    fun volumeUp()
    fun volumeDown()
    fun mute()
    fun unmute()
}

class AndroidMediaControl(
    private val context: Context,
    private val listenerComponent: ComponentName,
    private val diag: DiagSink,
    private val now: () -> Long = System::currentTimeMillis,
) : MediaControl {

    private val sessionManager = context.getSystemService(MediaSessionManager::class.java)
    private val audioManager = context.getSystemService(AudioManager::class.java)

    override suspend fun playOrResume(
        preferredPlayerPackage: String?,
        hasListenerAccess: Boolean,
    ): MediaOpResult {
        // Step 1: Active or recent MediaSession
        if (hasListenerAccess) {
            val controller = pickController()
            if (controller != null) {
                controller.transportControls.play()
                diag.record(DiagEvent(now(), Subsystem.MEDIA, DiagCode.MEDIA_PLAY_RESUMED))
                return MediaOpResult.Ok
            }
        }

        // Step 2: KEYCODE_MEDIA_PLAY and verify a session appears
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
        diag.record(DiagEvent(now(), Subsystem.MEDIA, DiagCode.MEDIA_KEY_DISPATCHED))
        if (hasListenerAccess) {
            delay(450L)
            if (pickController() != null) {
                diag.record(DiagEvent(now(), Subsystem.MEDIA, DiagCode.MEDIA_PLAY_RESUMED))
                return MediaOpResult.Ok
            }
        }

        // Step 3: Launch offline player resolved via PackageManager (no hardcoded package)
        val candidate = resolveOfflinePlayer(preferredPlayerPackage)
        if (candidate != null) {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(candidate.packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launchIntent)
                diag.record(DiagEvent(now(), Subsystem.MEDIA, DiagCode.MEDIA_PLAYER_LAUNCHED))
                val started = if (hasListenerAccess) {
                    delay(800L)
                    pickController()?.playbackState?.state == PlaybackState.STATE_PLAYING
                } else {
                    false
                }
                return MediaOpResult.PlayerLaunched(candidate.label, playbackStarted = started)
            }
        }

        diag.record(DiagEvent(now(), Subsystem.MEDIA, DiagCode.MEDIA_NO_SESSION, Outcome.REJECTED))
        return if (!hasListenerAccess) MediaOpResult.NoListenerPermission else MediaOpResult.NoMedia
    }

    override fun pause(hasListenerAccess: Boolean): MediaOpResult {
        if (!hasListenerAccess) return MediaOpResult.NoListenerPermission
        val controller = pickController() ?: run {
            diag.record(DiagEvent(now(), Subsystem.MEDIA, DiagCode.MEDIA_NO_SESSION, Outcome.REJECTED))
            return MediaOpResult.NoMedia
        }
        controller.transportControls.pause()
        diag.record(DiagEvent(now(), Subsystem.MEDIA, DiagCode.MEDIA_PAUSED))
        return MediaOpResult.Ok
    }

    override fun next(hasListenerAccess: Boolean): MediaOpResult {
        if (!hasListenerAccess) return MediaOpResult.NoListenerPermission
        val controller = pickController() ?: run {
            diag.record(DiagEvent(now(), Subsystem.MEDIA, DiagCode.MEDIA_NO_SESSION, Outcome.REJECTED))
            return MediaOpResult.NoMedia
        }
        controller.transportControls.skipToNext()
        diag.record(DiagEvent(now(), Subsystem.MEDIA, DiagCode.MEDIA_NEXT))
        return MediaOpResult.Ok
    }

    override fun previous(hasListenerAccess: Boolean): MediaOpResult {
        if (!hasListenerAccess) return MediaOpResult.NoListenerPermission
        val controller = pickController() ?: run {
            diag.record(DiagEvent(now(), Subsystem.MEDIA, DiagCode.MEDIA_NO_SESSION, Outcome.REJECTED))
            return MediaOpResult.NoMedia
        }
        controller.transportControls.skipToPrevious()
        diag.record(DiagEvent(now(), Subsystem.MEDIA, DiagCode.MEDIA_PREVIOUS))
        return MediaOpResult.Ok
    }

    override fun volumeUp() {
        audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
        diag.record(DiagEvent(now(), Subsystem.MEDIA, DiagCode.MEDIA_VOLUME_CHANGED))
    }

    override fun volumeDown() {
        audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
        diag.record(DiagEvent(now(), Subsystem.MEDIA, DiagCode.MEDIA_VOLUME_CHANGED))
    }

    override fun mute() {
        audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
        diag.record(DiagEvent(now(), Subsystem.MEDIA, DiagCode.MEDIA_VOLUME_CHANGED))
    }

    override fun unmute() {
        audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
        diag.record(DiagEvent(now(), Subsystem.MEDIA, DiagCode.MEDIA_VOLUME_CHANGED))
    }

    private fun pickController(): MediaController? {
        val sessions = try {
            sessionManager.getActiveSessions(listenerComponent)
        } catch (_: SecurityException) {
            return null
        }
        if (sessions.isEmpty()) return null
        return sessions.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: sessions.firstOrNull()
    }

    private fun dispatchMediaKey(keyCode: Int) {
        val eventTime = SystemClock.uptimeMillis()
        audioManager.dispatchMediaKeyEvent(KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, keyCode, 0))
        audioManager.dispatchMediaKeyEvent(KeyEvent(eventTime, eventTime, KeyEvent.ACTION_UP, keyCode, 0))
    }

    private fun resolveOfflinePlayer(preferredPackage: String?): InstalledApp? {
        val apps = queryLauncherApps(context)
        if (!preferredPackage.isNullOrBlank()) {
            apps.firstOrNull { it.packageName == preferredPackage }?.let { return it }
        }
        // Default: JetAudio discovered via PackageManager label/package match (no hardcoded guess).
        return apps.firstOrNull {
            it.label.contains("jetaudio", ignoreCase = true) ||
                it.packageName.contains("jetaudio", ignoreCase = true)
        }
    }

    companion object {
        fun queryLauncherApps(context: Context): List<InstalledApp> {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(intent, 0)
            return resolved
                .mapNotNull { info ->
                    val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                    if (pkg == context.packageName) return@mapNotNull null
                    val label = info.loadLabel(pm)?.toString()?.trim()?.ifEmpty { pkg } ?: pkg
                    InstalledApp(pkg, label)
                }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase() }
        }
    }
}

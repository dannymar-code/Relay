package io.github.dannymarcode.relay

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.framework.CastButtonFactory
import io.github.dannymarcode.relay.ui.RelayActions
import io.github.dannymarcode.relay.ui.RelayScreen
import io.github.dannymarcode.relay.ui.RelayTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private var videos by mutableStateOf<List<Video>?>(null)
    private var canReadVideos by mutableStateOf(false)
    private var castButton: MediaRouteButton? = null
    private var onSubtitlesPicked: ((Subtitles.External) -> Unit)? = null

    private val askPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshLibrary()
    }
    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(::openVideo)
    }
    private val pickSubtitles = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { onSubtitlesPicked?.invoke(Subtitles.External(it, Library.describe(this, it).fileName)) }
        onSubtitlesPicked = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val player = player

        val actions = RelayActions(
            allowVideos = { askPermission.launch(permissions()) },
            // MKV files are labelled in many ways, so don't filter by type.
            browse = { pickVideo.launch(arrayOf("*/*")) },
            select = player::select,
            dismissSelection = player::dismissSelection,
            changeSelection = player::changeSelection,
            play = player::playSelection,
            pickSubtitles = { picked ->
                onSubtitlesPicked = picked
                pickSubtitles.launch(arrayOf("*/*"))
            },
            changeTracks = player::changeTracks,
            togglePause = player::togglePause,
            seekTo = player::seekTo,
            setVolume = player::setVolume,
            convertInstead = player::convertInstead,
            retry = player::retry,
            stop = player::stop,
        )

        setContent {
            val state by player.state.collectAsStateWithLifecycle()
            RelayTheme {
                RelayScreen(state, videos, canReadVideos, actions) {
                    AndroidView(factory = { context ->
                        MediaRouteButton(context).also {
                            runCatching { CastButtonFactory.setUpMediaRouteButton(applicationContext, it) }
                            it.setAlwaysVisible(true)
                            castButton = it
                        }
                    })
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { player.chooseDevice.collect { castButton?.performClick() } }
        }
        if (savedInstanceState == null) {
            if (!hasVideoPermission()) askPermission.launch(permissions())
            handle(intent)
        }
    }

    override fun onStart() {
        super.onStart()
        refreshLibrary()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent) {
        when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        }?.let(::openVideo)
    }

    private fun openVideo(uri: Uri) = player.select(Library.describe(this, uri))

    private fun refreshLibrary() {
        canReadVideos = hasVideoPermission()
        if (!canReadVideos) return
        lifecycleScope.launch {
            videos = withContext(Dispatchers.IO) { runCatching { Library.videos(this@MainActivity) }.getOrDefault(emptyList()) }
        }
    }

    private fun permissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            Manifest.permission.POST_NOTIFICATIONS,
        )
        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.POST_NOTIFICATIONS)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun hasVideoPermission() = permissions().filter { it != Manifest.permission.POST_NOTIFICATIONS }.any {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }
}

/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.twelve.fragments

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import androidx.navigation.fragment.findNavController
import coil3.asDrawable
import coil3.toBitmap
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import me.bogerchan.niervisualizer.NierVisualizerManager
import org.lineageos.twelve.R
import org.lineageos.twelve.ext.getViewProperty
import org.lineageos.twelve.ext.loadThumbnail
import org.lineageos.twelve.ext.navigateSafe
import org.lineageos.twelve.ext.updatePadding
import org.lineageos.twelve.ext.updateValueAndRange
import org.lineageos.twelve.models.PlaybackState
import org.lineageos.twelve.models.RepeatMode
import org.lineageos.twelve.models.Result
import org.lineageos.twelve.ui.visualizer.VisualizerNVDataSource
import org.lineageos.twelve.utils.PermissionsChecker
import org.lineageos.twelve.utils.PermissionsUtils
import org.lineageos.twelve.utils.TimestampFormatter
import org.lineageos.twelve.viewmodels.NowPlayingViewModel
import kotlin.math.roundToLong

/**
 * Now playing screen: blurred cover in the background, big cover, controls below.
 */
class NowPlayingFragment : Fragment(R.layout.fragment_now_playing) {
    // View models
    private val viewModel by viewModels<NowPlayingViewModel>()

    // Views
    private val albumArtImageView by getViewProperty<ImageView>(R.id.albumArtImageView)
    private val albumTitleTextView by getViewProperty<TextView>(R.id.albumTitleTextView)
    private val artistNameTextView by getViewProperty<TextView>(R.id.artistNameTextView)
    private val audioTitleTextView by getViewProperty<TextView>(R.id.audioTitleTextView)
    private val backgroundImageView by getViewProperty<ImageView>(R.id.backgroundImageView)
    private val collapseMaterialButton by getViewProperty<MaterialButton>(R.id.collapseMaterialButton)
    private val currentTimestampTextView by getViewProperty<TextView>(R.id.currentTimestampTextView)
    private val durationTimestampTextView by getViewProperty<TextView>(R.id.durationTimestampTextView)
    private val insetsFrameLayout by getViewProperty<FrameLayout>(R.id.insetsFrameLayout)
    private val linearProgressIndicator by getViewProperty<LinearProgressIndicator>(R.id.linearProgressIndicator)
    private val nextTrackMaterialButton by getViewProperty<MaterialButton>(R.id.nextTrackMaterialButton)
    private val playPauseMaterialButton by getViewProperty<MaterialButton>(R.id.playPauseMaterialButton)
    private val previousTrackMaterialButton by getViewProperty<MaterialButton>(R.id.previousTrackMaterialButton)
    private val progressSlider by getViewProperty<Slider>(R.id.progressSlider)
    private val queueMaterialButton by getViewProperty<MaterialButton>(R.id.queueMaterialButton)
    private val repeatMaterialButton by getViewProperty<MaterialButton>(R.id.repeatMaterialButton)
    private val shuffleMaterialButton by getViewProperty<MaterialButton>(R.id.shuffleMaterialButton)
    private val statsMaterialButton by getViewProperty<MaterialButton>(R.id.statsMaterialButton)
    private val visualizerMaterialButton by getViewProperty<MaterialButton>(R.id.visualizerMaterialButton)
    private val visualizerSurfaceView by getViewProperty<SurfaceView>(R.id.visualizerSurfaceView)

    // Progress slider state
    private var isProgressSliderDragging = false

    // Status bar icons, restored when leaving
    private var wasAppearanceLightStatusBars: Boolean? = null

    // Visualizer
    private val visualizerManager = NierVisualizerManager()
    private val visualizerNVDataSource by lazy { VisualizerNVDataSource() }
    private var isVisualizerStarted = false

    // Permissions
    private val visualizerPermissionsChecker = PermissionsChecker(
        this,
        PermissionsUtils.visualizerPermissions,
        true,
        R.string.visualizer_permissions_toast,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        visualizerManager.init(visualizerNVDataSource)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Insets: the background goes edge to edge, the content stays clear of the bars
        ViewCompat.setOnApplyWindowInsetsListener(insetsFrameLayout) { v, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )

            v.updatePadding(
                insets,
                start = true,
                top = true,
                end = true,
                bottom = true,
            )

            windowInsets
        }

        // Background blur
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            backgroundImageView.setRenderEffect(
                RenderEffect.createBlurEffect(BLUR_RADIUS, BLUR_RADIUS, Shader.TileMode.CLAMP)
            )
        } else {
            backgroundImageView.alpha = 0.5f
        }

        // Visualizer
        visualizerSurfaceView.setZOrderOnTop(true)
        visualizerSurfaceView.holder.setFormat(PixelFormat.TRANSPARENT)

        // Marquee
        audioTitleTextView.isSelected = true
        artistNameTextView.isSelected = true
        albumTitleTextView.isSelected = true

        // Top bar
        collapseMaterialButton.setOnClickListener {
            findNavController().navigateUp()
        }

        statsMaterialButton.setOnClickListener {
            findNavController().navigateSafe(
                R.id.action_nowPlayingFragment_to_fragment_now_playing_stats_dialog
            )
        }

        queueMaterialButton.setOnClickListener {
            findNavController().navigateSafe(R.id.action_nowPlayingFragment_to_fragment_queue)
        }

        // Progress
        progressSlider.setLabelFormatter {
            TimestampFormatter.formatTimestampMillis(it)
        }
        progressSlider.addOnSliderTouchListener(
            object : Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(slider: Slider) {
                    isProgressSliderDragging = true
                }

                override fun onStopTrackingTouch(slider: Slider) {
                    isProgressSliderDragging = false
                    viewModel.seekToPosition(slider.value.roundToLong())
                }
            }
        )

        // Controls
        shuffleMaterialButton.setOnClickListener {
            viewModel.toggleShuffleMode()
        }

        previousTrackMaterialButton.setOnClickListener {
            viewModel.seekToPrevious()
        }

        playPauseMaterialButton.setOnClickListener {
            viewModel.togglePlayPause()
        }

        nextTrackMaterialButton.setOnClickListener {
            viewModel.seekToNext()
        }

        repeatMaterialButton.setOnClickListener {
            viewModel.toggleRepeatMode()
        }

        visualizerMaterialButton.setOnClickListener {
            viewModel.nextVisualizerType()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.isPlaying.collectLatest { isPlaying ->
                        playPauseMaterialButton.setIconResource(
                            when (isPlaying) {
                                true -> R.drawable.ic_pause
                                false -> R.drawable.ic_play_arrow
                            }
                        )
                    }
                }

                launch {
                    viewModel.playbackState.collectLatest {
                        linearProgressIndicator.visibility = when (it) {
                            PlaybackState.BUFFERING -> View.VISIBLE
                            else -> View.INVISIBLE
                        }
                    }
                }

                launch {
                    viewModel.mediaMetadata.collectLatest { mediaMetadata ->
                        val audioTitle = mediaMetadata.displayTitle
                            ?: mediaMetadata.title
                            ?: getString(R.string.unknown)
                        if (audioTitleTextView.text != audioTitle) {
                            audioTitleTextView.text = audioTitle
                        }

                        val artistName = mediaMetadata.artist
                            ?: getString(R.string.artist_unknown)
                        if (artistNameTextView.text != artistName) {
                            artistNameTextView.text = artistName
                        }

                        val albumTitle = mediaMetadata.albumTitle
                        albumTitleTextView.isVisible = !albumTitle.isNullOrBlank()
                        if (albumTitleTextView.text != albumTitle) {
                            albumTitleTextView.text = albumTitle
                        }
                    }
                }

                launch {
                    viewModel.mediaArtwork.collectLatest {
                        when (it) {
                            null -> {
                                // Do nothing
                            }

                            is Result.Success -> loadArtwork(it.data)

                            is Result.Failure -> {
                                Log.e(
                                    LOG_TAG,
                                    "Error while getting media artwork: ${it.error}",
                                    it.throwable
                                )

                                loadArtwork(null)
                            }
                        }
                    }
                }

                launch {
                    viewModel.displayFileType.collectLatest { displayFileType ->
                        statsMaterialButton.text = displayFileType ?: getString(
                            R.string.audio_file_type_unknown_short
                        )
                    }
                }

                launch {
                    viewModel.shuffleMode.collectLatest { shuffleModeEnabled ->
                        shuffleMaterialButton.alpha = toggleAlpha(shuffleModeEnabled)
                    }
                }

                launch {
                    viewModel.repeatMode.collectLatest {
                        repeatMaterialButton.setIconResource(
                            when (it) {
                                RepeatMode.NONE,
                                RepeatMode.ALL -> R.drawable.ic_repeat

                                RepeatMode.ONE -> R.drawable.ic_repeat_one
                            }
                        )
                        repeatMaterialButton.alpha = toggleAlpha(it != RepeatMode.NONE)
                    }
                }

                launch {
                    viewModel.durationCurrentPositionMs.collectLatest {
                        val durationMs = it.first ?: 0L
                        val currentPositionMs = it.second ?: 0L

                        progressSlider.updateValueAndRange(
                            value = currentPositionMs.toFloat(),
                            valueTo = durationMs.toFloat().takeIf { it > 0 } ?: 1f,
                            isDragging = isProgressSliderDragging,
                        )

                        currentTimestampTextView.text =
                            TimestampFormatter.formatTimestampMillis(currentPositionMs)
                        durationTimestampTextView.text = when (durationMs > 0) {
                            true -> TimestampFormatter.formatTimestampMillis(durationMs)
                            false -> "--:--"
                        }
                    }
                }

                launch {
                    viewModel.availableCommands.collectLatest {
                        shuffleMaterialButton.isEnabled = it.contains(
                            Player.COMMAND_SET_SHUFFLE_MODE
                        )
                        previousTrackMaterialButton.isEnabled = it.contains(
                            Player.COMMAND_SEEK_TO_PREVIOUS
                        )
                        playPauseMaterialButton.isEnabled = it.contains(
                            Player.COMMAND_PLAY_PAUSE
                        )
                        nextTrackMaterialButton.isEnabled = it.contains(
                            Player.COMMAND_SEEK_TO_NEXT
                        )
                        repeatMaterialButton.isEnabled = it.contains(
                            Player.COMMAND_SET_REPEAT_MODE
                        )
                    }
                }

                launch {
                    viewModel.audioSessionId.collectLatest {
                        visualizerNVDataSource.setAudioSessionId(it)
                    }
                }

                launch {
                    viewModel.isVisualizerEnabled.collectLatest { isVisualizerEnabled ->
                        visualizerSurfaceView.isVisible = isVisualizerEnabled
                        visualizerMaterialButton.alpha = toggleAlpha(isVisualizerEnabled)

                        if (!isVisualizerEnabled) {
                            return@collectLatest
                        }

                        visualizerPermissionsChecker.withPermissionsGranted {
                            launch {
                                visualizerNVDataSource.workFlow.collect()
                            }

                            launch {
                                viewModel.currentVisualizerType.collectLatest {
                                    it.factory.invoke()?.let { renderers ->
                                        visualizerManager.start(visualizerSurfaceView, renderers)
                                        isVisualizerStarted = true
                                    } ?: run {
                                        if (isVisualizerStarted) {
                                            visualizerManager.stop()
                                            isVisualizerStarted = false
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()

        // The background is always dark, use light status bar icons
        windowInsetsController()?.let {
            wasAppearanceLightStatusBars = it.isAppearanceLightStatusBars
            it.isAppearanceLightStatusBars = false
        }

        if (isVisualizerStarted) {
            visualizerManager.resume()
        }
    }

    override fun onPause() {
        wasAppearanceLightStatusBars?.let { light ->
            windowInsetsController()?.isAppearanceLightStatusBars = light
        }
        wasAppearanceLightStatusBars = null

        if (isVisualizerStarted) {
            visualizerManager.pause()
        }

        super.onPause()
    }

    override fun onDestroyView() {
        if (isVisualizerStarted) {
            visualizerManager.stop()
        }
        isVisualizerStarted = false

        super.onDestroyView()
    }

    override fun onDestroy() {
        visualizerManager.release()

        super.onDestroy()
    }

    private fun windowInsetsController() = activity?.window?.let { window ->
        WindowCompat.getInsetsController(window, window.decorView)
    }

    /**
     * Load the cover, use it as the blurred background and tint the controls with its color.
     */
    private fun loadArtwork(data: Any?) {
        albumArtImageView.loadThumbnail(data) {
            target(
                onSuccess = { image ->
                    val drawable = image.asDrawable(resources)
                    albumArtImageView.setImageDrawable(drawable)
                    backgroundImageView.setImageDrawable(
                        drawable.constantState?.newDrawable(resources)?.mutate() ?: drawable
                    )

                    applyAccentColor(averageColor(image.toBitmap()))
                },
                onError = {
                    albumArtImageView.setImageResource(R.drawable.ic_music_note)
                    backgroundImageView.setImageDrawable(null)
                    applyAccentColor(null)
                },
            )
        }
    }

    private fun applyAccentColor(color: Int?) {
        // A light version of the cover color for the play button and progress, white otherwise
        val accent = color?.let { ColorUtils.blendARGB(it, Color.WHITE, 0.55f) } ?: Color.WHITE
        val onAccent = color?.let { ColorUtils.blendARGB(it, Color.BLACK, 0.75f) } ?: Color.BLACK

        playPauseMaterialButton.backgroundTintList = ColorStateList.valueOf(accent)
        playPauseMaterialButton.iconTint = ColorStateList.valueOf(onAccent)

        progressSlider.trackActiveTintList = ColorStateList.valueOf(accent)
        progressSlider.thumbTintList = ColorStateList.valueOf(accent)
        linearProgressIndicator.setIndicatorColor(accent)
    }

    private fun averageColor(bitmap: Bitmap): Int? = runCatching {
        val software = when (bitmap.config) {
            Bitmap.Config.HARDWARE -> bitmap.copy(Bitmap.Config.ARGB_8888, false)
            else -> bitmap
        }
        Bitmap.createScaledBitmap(software, 1, 1, true).getPixel(0, 0)
    }.onFailure {
        Log.w(LOG_TAG, "Failed to get the cover color", it)
    }.getOrNull()

    private fun toggleAlpha(enabled: Boolean) = when (enabled) {
        true -> 1f
        false -> 0.45f
    }

    companion object {
        private val LOG_TAG = NowPlayingFragment::class.simpleName!!

        private const val BLUR_RADIUS = 90f
    }
}

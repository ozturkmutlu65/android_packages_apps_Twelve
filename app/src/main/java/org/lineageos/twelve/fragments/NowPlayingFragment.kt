/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.twelve.fragments

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import androidx.navigation.fragment.findNavController
import coil3.toBitmap
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.lineageos.twelve.R
import org.lineageos.twelve.ext.getViewProperty
import org.lineageos.twelve.ext.loadThumbnail
import org.lineageos.twelve.ext.navigateSafe
import org.lineageos.twelve.ext.updatePadding
import org.lineageos.twelve.ext.updateValueAndRange
import org.lineageos.twelve.models.FlowResult.Companion.getOrNull
import org.lineageos.twelve.models.OutputConfiguration
import org.lineageos.twelve.models.PlaybackState
import org.lineageos.twelve.models.RepeatMode
import org.lineageos.twelve.models.Result
import org.lineageos.twelve.ui.views.SwipeDownDismissLayout
import org.lineageos.twelve.utils.PlaybackSource
import org.lineageos.twelve.utils.TimestampFormatter
import org.lineageos.twelve.viewmodels.NowPlayingViewModel
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Now playing screen: blurred cover in the background, big cover, controls below.
 */
class NowPlayingFragment : Fragment(R.layout.fragment_now_playing) {
    // View models
    private val viewModel by viewModels<NowPlayingViewModel>()

    // Views
    private val albumArtCardView by getViewProperty<MaterialCardView>(R.id.albumArtCardView)
    private val albumArtImageView by getViewProperty<ImageView>(R.id.albumArtImageView)
    private val artistNameTextView by getViewProperty<TextView>(R.id.artistNameTextView)
    private val audioTitleTextView by getViewProperty<TextView>(R.id.audioTitleTextView)
    private val backgroundGradientView by getViewProperty<View>(R.id.backgroundGradientView)
    private val collapseMaterialButton by getViewProperty<MaterialButton>(R.id.collapseMaterialButton)
    private val currentTimestampTextView by getViewProperty<TextView>(R.id.currentTimestampTextView)
    private val durationTimestampTextView by getViewProperty<TextView>(R.id.durationTimestampTextView)
    private val insetsFrameLayout by getViewProperty<FrameLayout>(R.id.insetsFrameLayout)
    private val moreMaterialButton by getViewProperty<MaterialButton>(R.id.moreMaterialButton)
    private val linearProgressIndicator by getViewProperty<LinearProgressIndicator>(R.id.linearProgressIndicator)
    private val nextTrackMaterialButton by getViewProperty<MaterialButton>(R.id.nextTrackMaterialButton)
    private val playPauseMaterialButton by getViewProperty<MaterialButton>(R.id.playPauseMaterialButton)
    private val previousTrackMaterialButton by getViewProperty<MaterialButton>(R.id.previousTrackMaterialButton)
    private val progressSlider by getViewProperty<Slider>(R.id.progressSlider)
    private val queueMaterialButton by getViewProperty<MaterialButton>(R.id.queueMaterialButton)
    private val repeatIndicatorView by getViewProperty<View>(R.id.repeatIndicatorView)
    private val repeatMaterialButton by getViewProperty<MaterialButton>(R.id.repeatMaterialButton)
    private val swipeDownDismissLayout by getViewProperty<SwipeDownDismissLayout>(R.id.swipeDownDismissLayout)
    private val sourceTextView by getViewProperty<TextView>(R.id.sourceTextView)
    private val shuffleIndicatorView by getViewProperty<View>(R.id.shuffleIndicatorView)
    private val shuffleMaterialButton by getViewProperty<MaterialButton>(R.id.shuffleMaterialButton)
    private val statsMaterialButton by getViewProperty<MaterialButton>(R.id.statsMaterialButton)

    // Progress slider state
    private var isProgressSliderDragging = false

    // Color of the active shuffle and repeat buttons, from the cover
    private var accentColor = DEFAULT_ACCENT_COLOR
    private var isShuffleEnabled = false
    private var isRepeatEnabled = false

    // Status bar icons, restored when leaving
    private var wasAppearanceLightStatusBars: Boolean? = null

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

        // Background: gradient from the cover color to near black
        applyCoverColor(null)

        // Marquee
        audioTitleTextView.isSelected = true
        artistNameTextView.isSelected = true

        // Drag down anywhere to go back, like closing the player in the big music apps
        swipeDownDismissLayout.onDismiss = {
            findNavController().navigateUp()
        }

        // Swipe the cover sideways to change song
        setupCoverSwipe()

        // Top bar
        collapseMaterialButton.setOnClickListener {
            findNavController().navigateUp()
        }

        statsMaterialButton.setOnClickListener {
            findNavController().navigateSafe(
                R.id.action_nowPlayingFragment_to_fragment_now_playing_stats_dialog
            )
        }

        moreMaterialButton.setOnClickListener {
            viewModel.audio.value.getOrNull()?.let {
                findNavController().navigateSafe(
                    R.id.action_nowPlayingFragment_to_fragment_media_item_bottom_sheet_dialog,
                    MediaItemBottomSheetDialogFragment.createBundle(
                        it.uri,
                        fromNowPlaying = true,
                    )
                )
            }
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

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    // Keep the current song loaded: the more options menu reads it
                    viewModel.audio.collect()
                }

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

                    }
                }

                launch {
                    // "Now playing" subtitle: where the queue was started from (search, a home
                    // section, an album...), "autoplay" for the songs added after it, and the
                    // album or artist when nothing is known
                    combine(
                        viewModel.mediaItem,
                        viewModel.mediaMetadata,
                        PlaybackSource.label,
                        PlaybackSource.autoplayMediaIds,
                    ) { mediaItem, mediaMetadata, label, autoplayMediaIds ->
                        when {
                            mediaItem?.mediaId?.let { it in autoplayMediaIds } == true ->
                                getString(R.string.playback_source_autoplay)

                            !label.isNullOrBlank() -> label

                            else -> mediaMetadata.albumTitle?.toString()
                                ?.takeIf { it.isNotBlank() }
                                ?: mediaMetadata.artist?.toString()
                        }
                    }.collectLatest { source ->
                        if (sourceTextView.text?.toString() != source) {
                            sourceTextView.text = source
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
                    viewModel.outputConfiguration.collectLatest { outputConfiguration ->
                        statsMaterialButton.setIconResource(
                            when (outputConfiguration?.device?.type) {
                                OutputConfiguration.Device.Type.HEADPHONES ->
                                    R.drawable.ic_headphones

                                OutputConfiguration.Device.Type.EXTERNAL_SPEAKERS ->
                                    R.drawable.ic_speaker_group

                                OutputConfiguration.Device.Type.BLUETOOTH ->
                                    R.drawable.ic_bluetooth

                                OutputConfiguration.Device.Type.HDMI ->
                                    R.drawable.ic_settings_input_hdmi

                                OutputConfiguration.Device.Type.USB -> R.drawable.ic_usb

                                OutputConfiguration.Device.Type.REMOTE -> R.drawable.ic_cast

                                OutputConfiguration.Device.Type.HEARING_AID ->
                                    R.drawable.ic_hearing_aid

                                OutputConfiguration.Device.Type.BUILTIN,
                                null -> R.drawable.ic_mobile_speaker
                            }
                        )
                    }
                }

                launch {
                    viewModel.shuffleMode.collectLatest { shuffleModeEnabled ->
                        isShuffleEnabled = shuffleModeEnabled
                        updateToggleButtons()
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
                        isRepeatEnabled = it != RepeatMode.NONE
                        updateToggleButtons()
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
    }

    override fun onPause() {
        wasAppearanceLightStatusBars?.let { light ->
            windowInsetsController()?.isAppearanceLightStatusBars = light
        }
        wasAppearanceLightStatusBars = null

        super.onPause()
    }

    /**
     * Swipe the cover sideways to change song: left for the next one, right for the previous
     * one. The cover follows the finger, flies out, and the new one slides in.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupCoverSwipe() {
        val touchSlop = ViewConfiguration.get(requireContext()).scaledTouchSlop
        val minFlingVelocity = ViewConfiguration.get(requireContext()).scaledMinimumFlingVelocity
        var downX = 0f
        var downY = 0f
        var isSwiping = false
        var velocityTracker: VelocityTracker? = null

        fun settle() {
            albumArtCardView.animate()
                .translationX(0f)
                .alpha(1f)
                .rotation(0f)
                .setDuration(COVER_SWIPE_ANIMATION_MS)
                .start()
        }

        fun changeSong(next: Boolean) {
            val width = albumArtCardView.width.toFloat()
            val direction = if (next) -1f else 1f

            albumArtCardView.animate()
                .translationX(direction * width)
                .alpha(0f)
                .setDuration(COVER_SWIPE_ANIMATION_MS)
                .withEndAction {
                    when (next) {
                        true -> viewModel.seekToNext()
                        false -> viewModel.seekToPreviousSong()
                    }

                    // The new cover comes in from the other side
                    albumArtCardView.translationX = -direction * width
                    albumArtCardView.rotation = 0f
                    albumArtCardView.animate()
                        .translationX(0f)
                        .alpha(1f)
                        .setDuration(COVER_SWIPE_ANIMATION_MS)
                        .start()
                }
                .start()
        }

        albumArtCardView.setOnTouchListener { view, event ->
            val tracker = velocityTracker ?: VelocityTracker.obtain().also {
                velocityTracker = it
            }
            val copy = MotionEvent.obtain(event).apply { setLocation(event.rawX, event.rawY) }
            tracker.addMovement(copy)
            copy.recycle()

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.animate().cancel()
                    downX = event.rawX
                    downY = event.rawY
                    isSwiping = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY

                    if (!isSwiping && abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                        isSwiping = true
                        // Keep the swipe down to close from taking over
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                    }

                    if (isSwiping) {
                        view.translationX = dx
                        view.rotation = dx / view.width.coerceAtLeast(1) * COVER_SWIPE_MAX_ROTATION
                        view.alpha = 1f - (abs(dx) / view.width.coerceAtLeast(1)) * 0.5f
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    val dx = event.rawX - downX
                    tracker.computeCurrentVelocity(1000)
                    val velocityX = tracker.xVelocity

                    val far = abs(dx) > view.width * COVER_SWIPE_FRACTION
                    val fast = abs(velocityX) > minFlingVelocity * COVER_SWIPE_FLING_FACTOR &&
                            abs(dx) > touchSlop
                    val next = dx < 0

                    // At the ends of the queue the cover just bounces back
                    val canChange = when (next) {
                        true -> viewModel.hasNextSong()
                        false -> viewModel.hasPreviousSong()
                    }

                    if (isSwiping && (far || fast) && canChange) {
                        changeSong(next)
                    } else {
                        settle()
                    }

                    isSwiping = false
                    velocityTracker?.recycle()
                    velocityTracker = null
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    settle()
                    isSwiping = false
                    velocityTracker?.recycle()
                    velocityTracker = null
                    true
                }

                else -> false
            }
        }
    }

    private fun windowInsetsController() = activity?.window?.let { window ->
        WindowCompat.getInsetsController(window, window.decorView)
    }

    /**
     * Load the cover and color the background and the toggles after it.
     */
    private fun loadArtwork(data: Any?) {
        albumArtImageView.loadThumbnail(data) {
            target(
                onSuccess = { image ->
                    showCover(true)
                    albumArtImageView.setImageBitmap(image.toBitmap())
                    applyCoverColor(averageColor(image.toBitmap()))
                },
                onError = {
                    showCover(false)
                    albumArtImageView.setImageResource(R.drawable.ic_music_note)
                    applyCoverColor(null)
                },
            )
        }
    }

    /**
     * A cover fills the card; without one, show a small faded note in the middle instead of a
     * giant black one.
     */
    private fun showCover(hasCover: Boolean) {
        val padding = when (hasCover) {
            true -> 0
            false -> albumArtImageView.width.takeIf { it > 0 }?.let { it / 3 }
                ?: resources.getDimensionPixelSize(R.dimen.now_playing_placeholder_padding)
        }
        albumArtImageView.setPadding(padding, padding, padding, padding)
        albumArtImageView.scaleType = when (hasCover) {
            true -> ImageView.ScaleType.CENTER_CROP
            false -> ImageView.ScaleType.FIT_CENTER
        }
        albumArtImageView.imageTintList = when (hasCover) {
            true -> null
            false -> ColorStateList.valueOf(PLACEHOLDER_TINT_COLOR)
        }
    }

    private fun applyCoverColor(color: Int?) {
        // A dimmed cover color on top, fading to near black, as in the big streaming apps
        val top = color?.let { darken(it) } ?: DEFAULT_BACKGROUND_COLOR
        backgroundGradientView.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                top,
                ColorUtils.blendARGB(top, BACKGROUND_END_COLOR, 0.6f),
                BACKGROUND_END_COLOR,
            ),
        )

        accentColor = color?.let { ColorUtils.blendARGB(it, Color.WHITE, 0.45f) }
            ?: DEFAULT_ACCENT_COLOR
        linearProgressIndicator.setIndicatorColor(Color.WHITE)
        updateToggleButtons()
    }

    /**
     * Bring very light or very dark covers to a color white text reads well on.
     */
    private fun darken(color: Int): Int {
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(color, hsl)
        hsl[2] = hsl[2].coerceIn(0.18f, 0.32f)
        return ColorUtils.HSLToColor(hsl)
    }

    /**
     * On: cover color and a dot underneath. Off: plain white, slightly faded.
     */
    private fun updateToggleButtons() {
        listOf(
            Triple(shuffleMaterialButton, shuffleIndicatorView, isShuffleEnabled),
            Triple(repeatMaterialButton, repeatIndicatorView, isRepeatEnabled),
        ).forEach { (button, indicator, enabled) ->
            button.iconTint = ColorStateList.valueOf(
                if (enabled) accentColor else INACTIVE_TOGGLE_COLOR
            )
            indicator.backgroundTintList = ColorStateList.valueOf(accentColor)
            indicator.visibility = if (enabled) View.VISIBLE else View.INVISIBLE
        }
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

    companion object {
        private val LOG_TAG = NowPlayingFragment::class.simpleName!!

        private const val COVER_SWIPE_ANIMATION_MS = 180L
        private const val COVER_SWIPE_FRACTION = 0.3f
        private const val COVER_SWIPE_FLING_FACTOR = 8
        private const val COVER_SWIPE_MAX_ROTATION = 8f

        private const val DEFAULT_BACKGROUND_COLOR = 0xFF2A2A2A.toInt()
        private const val BACKGROUND_END_COLOR = 0xFF121212.toInt()
        private const val DEFAULT_ACCENT_COLOR = 0xFF9EF0E4.toInt()
        private const val INACTIVE_TOGGLE_COLOR = 0xB3FFFFFF.toInt()
        private const val PLACEHOLDER_TINT_COLOR = 0x66FFFFFF
    }
}

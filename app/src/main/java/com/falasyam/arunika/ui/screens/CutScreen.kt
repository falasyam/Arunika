package com.falasyam.arunika.ui.screens

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.falasyam.arunika.model.*
import com.falasyam.arunika.ui.resolveTitleFontFamily
import com.falasyam.arunika.ui.components.ColorGradingOverlay
import com.falasyam.arunika.ui.components.VideoPlayerView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CancellationException

private const val MIN_SPLITTABLE_CLIP_MS = 1000L
private const val TITLE_FRAME_RATE = 30
private const val TIMELINE_MILLIS_PER_DP = 30f
private const val MAX_SIMULTANEOUS_AUDIO_PREVIEW_CLIPS = 4

private data class AudioPreviewSource(
    val clipId: String,
    val uriString: String,
    val sourceOffsetMs: Long,
    val durationMs: Long,
    val speedMultiplier: Float
)

private fun splitOffsetAtPlayhead(clip: TimelineClip?, playheadMs: Long): Long? {
    if (clip == null || clip.durationMs < MIN_SPLITTABLE_CLIP_MS) return null
    val offsetMs = playheadMs - clip.startOffsetMs
    return offsetMs.takeIf { it > 0L && it < clip.durationMs }
}

private fun TitleElement.startTimeMs(): Long =
    startFrame.coerceAtLeast(0) * 1000L / TITLE_FRAME_RATE

private fun TitleElement.durationMs(): Long =
    durationFrames.coerceAtLeast(1) * 1000L / TITLE_FRAME_RATE

private fun timelineMsToTitleFrame(timeMs: Long): Int =
    (timeMs.coerceAtLeast(0L) * TITLE_FRAME_RATE / 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

private fun TransformValues.valueFor(property: AnimProperty): Float = when (property) {
    AnimProperty.POSITION_X -> posX
    AnimProperty.POSITION_Y -> posY
    AnimProperty.SCALE -> scale
    AnimProperty.ROTATION -> rotation
    AnimProperty.OPACITY -> opacity
}

/**
 * Tab 1: Cut & Assembly Editor
 * - Multi-Track Magnetic Timeline (V1: Video & Foto, A1: Audio Track)
 * - Dukungan Import Video, Foto, dan Audio dari Galeri / Penyimpanan HP maupun Preset Cepat
 * - Floating Island Action Bar (Split, Ripple Delete, Speed/Duration, Duplicate, Mute/Volume)
 * - Tampilan preview responsif dengan penanda aspek rasio & HUD Status
 */
@Composable
fun CutScreen(
    initialClips: List<TimelineClip> = emptyList(),
    initialAudioClips: List<TimelineClip> = emptyList(),
    onVideoClipsChanged: (List<TimelineClip>) -> Unit = {},
    onAudioClipsChanged: (List<TimelineClip>) -> Unit = {},
    aspectRatio: AspectRatioMode = AspectRatioMode.CINEMA_16_9,
    colorStudioState: ColorStudioState? = null,
    titlingState: TitlingState? = null,
    onEditTitle: (String) -> Unit = {},
    currentVideoUri: String? = null,
    onVideoUriChanged: (String?) -> Unit = {},
    currentTimeMs: Long = 0L,
    masterVolume: Float = 1f,
    isPlaying: Boolean = false,
    onTogglePlay: () -> Unit = {},
    sharedExoPlayer: ExoPlayer? = null,
    keyframeState: KeyframeState = remember { KeyframeState() }
) {
    val haptic = LocalHapticFeedback.current
    val context = LocalContext.current
    var relinkClipId by remember { mutableStateOf<String?>(null) }
    var inaccessibleMediaIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    val audioPreviewPlayers = remember { mutableMapOf<String, ExoPlayer>() }
    val loadedAudioPreviewSources = remember { mutableMapOf<String, AudioPreviewSource>() }
    var audioPreviewErrorIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    DisposableEffect(audioPreviewPlayers) {
        onDispose {
            audioPreviewPlayers.values.forEach(ExoPlayer::release)
            audioPreviewPlayers.clear()
            loadedAudioPreviewSources.clear()
        }
    }

    // State Klip Video & Foto (Track V1)
    var videoClips by remember(initialClips) { mutableStateOf(initialClips) }

    // State Klip Audio (Track A1) pada Timeline yang sama
    var audioClips by remember(initialAudioClips) { mutableStateOf(initialAudioClips) }

    LaunchedEffect(videoClips) {
        onVideoClipsChanged(videoClips)
    }
    LaunchedEffect(audioClips) {
        onAudioClipsChanged(audioClips)
    }
    val clipThumbnails = remember { mutableStateMapOf<String, Bitmap>() }

    LaunchedEffect(videoClips) {
            val videoClipsWithUris = videoClips.filter {
                it.uriString != null && it.mediaType == ClipMediaType.VIDEO
            }
            val currentThumbnailIds = videoClipsWithUris.mapTo(mutableSetOf()) { it.id }
            clipThumbnails.keys.filterNot { it in currentThumbnailIds }.forEach { clipId ->
                clipThumbnails.remove(clipId)?.recycle()
            }

            videoClipsWithUris.forEach { clip ->
                if (clipThumbnails.containsKey(clip.id)) return@forEach
                val thumbnail = withContext(Dispatchers.IO) {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, Uri.parse(clip.uriString))
                        retriever.extractThumbnailFrame(
                            (clip.sourceOffsetMs * 1000).coerceAtMost(1_000_000_000)
                        )
                    } catch (exception: Exception) {
                        Log.w("CutScreen", "Could not create thumbnail for ${clip.name}", exception)
                        null
                } finally {
                    retriever.release()
                }
            }
                thumbnail?.let { clipThumbnails[clip.id] = it }
            }
    }

    DisposableEffect(clipThumbnails) {
            onDispose {
                clipThumbnails.values.toList().forEach(Bitmap::recycle)
                clipThumbnails.clear()
            }
    }

    val mediaUris = remember(videoClips, audioClips) {
        (videoClips + audioClips).mapNotNull { clip ->
            clip.uriString?.let { clip.id to it }
        }
    }
    LaunchedEffect(mediaUris) {
        val missingIds = withContext(Dispatchers.IO) {
            mediaUris.mapNotNull { (clipId, uriString) ->
                try {
                    val descriptor = context.contentResolver.openFileDescriptor(
                        Uri.parse(uriString),
                        "r"
                    )
                    if (descriptor == null) {
                        clipId
                    } else {
                        descriptor.close()
                        null
                    }
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    Log.w("CutScreen", "Media is unavailable: $uriString", exception)
                    clipId
                }
            }.toSet()
        }
        inaccessibleMediaIds = missingIds
    }

    // ID dan Tipe klip yang sedang aktif dipilih
    var selectedClipId by remember(initialClips, initialAudioClips) {
        mutableStateOf(initialClips.firstOrNull()?.id ?: initialAudioClips.firstOrNull()?.id ?: "")
    }
    var selectedClipMediaType by remember(initialClips, initialAudioClips) {
        mutableStateOf(
            when {
                initialClips.isNotEmpty() -> initialClips.first().mediaType
                initialAudioClips.isNotEmpty() -> ClipMediaType.AUDIO
                else -> ClipMediaType.VIDEO
            }
        )
    }

    var nextIdCounter by remember { mutableStateOf(10) }
    var showImportDialog by remember { mutableStateOf(false) }
    var importDialogInitialTab by remember { mutableStateOf(0) } // 0: Video/Foto, 1: Audio
    var showSpeedDialog by remember { mutableStateOf(false) }
    var showVolumeDialog by remember { mutableStateOf(false) }
    var showKeyframeDialog by remember { mutableStateOf(false) }
    var keyframeProperty by remember { mutableStateOf(AnimProperty.SCALE) }
    var keyframeEasing by remember { mutableStateOf(EasingType.EASE_IN_OUT) }
    var selectedKeyframeId by remember { mutableStateOf<String?>(null) }
    // Helper untuk mengekstrak durasi media fisik dari URI
    fun extractMediaDurationMs(uri: Uri, defaultDuration: Long): Long {
        return try {
            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(context, uri)
            val durationStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            retriever.release()
            durationStr?.toLongOrNull()?.coerceAtLeast(500L) ?: defaultDuration
        } catch (_: Exception) {
            defaultDuration
        }
    }

    // Android ActivityResult Pickers untuk file fisik dari perangkat
    val videoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    it,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }.onFailure {
                android.util.Log.e("CutScreen", "Could not retain video permission for $uri", it)
            }
            val fileName = it.lastPathSegment?.substringAfterLast('/') ?: "Video_${System.currentTimeMillis()}.mp4"
            val realDuration = extractMediaDurationMs(it, 5000L)
            val newId = "v${nextIdCounter++}"
            val newClip = TimelineClip(
                id = newId,
                name = fileName,
                durationMs = realDuration,
                startOffsetMs = videoClips.sumOf { c -> c.durationMs },
                colorTag = 0xFF0284C7,
                mediaType = ClipMediaType.VIDEO,
                uriString = it.toString()
            )
            videoClips = videoClips + newClip
            selectedClipId = newId
            selectedClipMediaType = ClipMediaType.VIDEO
            onVideoUriChanged(it.toString())
        }
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    it,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }.onFailure {
                android.util.Log.e("CutScreen", "Could not retain photo permission for $uri", it)
            }
            val fileName = it.lastPathSegment?.substringAfterLast('/') ?: "Foto_${System.currentTimeMillis()}.jpg"
            val newId = "v${nextIdCounter++}"
            val newClip = TimelineClip(
                id = newId,
                name = fileName,
                durationMs = 3500, // Default 3.5 detik untuk still photo
                startOffsetMs = videoClips.sumOf { c -> c.durationMs },
                colorTag = 0xFF8B5CF6,
                mediaType = ClipMediaType.PHOTO,
                uriString = it.toString()
            )
            videoClips = videoClips + newClip
            selectedClipId = newId
            selectedClipMediaType = ClipMediaType.PHOTO
        }
    }

    val audioPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    it,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }.onFailure {
                android.util.Log.e("CutScreen", "Could not retain audio permission for $uri", it)
            }
            val fileName = it.lastPathSegment?.substringAfterLast('/') ?: "Audio_${System.currentTimeMillis()}.mp3"
            val realDuration = extractMediaDurationMs(it, 8000L)
            val newId = "a${nextIdCounter++}"
            val newClip = TimelineClip(
                id = newId,
                name = fileName,
                durationMs = realDuration,
                startOffsetMs = audioClips.sumOf { c -> c.durationMs },
                colorTag = 0xFF059669,
                mediaType = ClipMediaType.AUDIO,
                uriString = it.toString()
            )
            audioClips = audioClips + newClip
            selectedClipId = newId
            selectedClipMediaType = ClipMediaType.AUDIO
        }
    }

    // Shared scroll state untuk timeline
    val timelineScroll = rememberScrollState()

    // Posisi waktu Playhead saat ini dalam milidetik
    var currentPlayheadMs by remember { mutableStateOf(currentTimeMs) }

    val relinkPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val clipId = relinkClipId
        relinkClipId = null
        if (uri == null || clipId == null) return@rememberLauncherForActivityResult

        val target = (videoClips + audioClips).find { it.id == clipId }
        if (target == null) {
            Toast.makeText(context, "Klip yang akan ditautkan ulang tidak ditemukan.", Toast.LENGTH_LONG).show()
            return@rememberLauncherForActivityResult
        }

        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (exception: Exception) {
            Log.e("CutScreen", "Could not retain permission for relinked media $uri", exception)
            Toast.makeText(context, "Izin akses permanen tidak tersedia; media belum ditautkan.", Toast.LENGTH_LONG).show()
            return@rememberLauncherForActivityResult
        }

        val canReadReplacement = try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (exception: Exception) {
            Log.e("CutScreen", "Could not open relinked media $uri", exception)
            false
        }
        if (!canReadReplacement) {
            Toast.makeText(context, "File tidak dapat dibuka; media belum ditautkan.", Toast.LENGTH_LONG).show()
            return@rememberLauncherForActivityResult
        }

        val replacement = target.copy(
            name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: target.name,
            uriString = uri.toString()
        )
        if (target.mediaType == ClipMediaType.AUDIO) {
            audioClips = audioClips.map { if (it.id == clipId) replacement else it }
        } else {
            clipThumbnails.remove(clipId)?.recycle()
            videoClips = videoClips.map { if (it.id == clipId) replacement else it }
        }
        if (
            target.mediaType != ClipMediaType.AUDIO &&
            currentPlayheadMs >= target.startOffsetMs &&
            currentPlayheadMs < target.startOffsetMs + target.durationMs
        ) {
            onVideoUriChanged(uri.toString())
        }
        Toast.makeText(context, "Media berhasil ditautkan ulang.", Toast.LENGTH_SHORT).show()
    }

    val titleElements = titlingState?.elements?.toList().orEmpty()
    val totalTimelineDurationMs = remember(videoClips, audioClips, titleElements) {
        maxOf(
            videoClips.maxOfOrNull { it.startOffsetMs + it.durationMs } ?: 0L,
            audioClips.maxOfOrNull { it.startOffsetMs + it.durationMs } ?: 0L,
            titleElements.maxOfOrNull { it.startTimeMs() + it.durationMs() } ?: 0L,
            1000L
        )
    }
    val density = LocalDensity.current

    // Playback loop ticker: menggerakkan playhead dan detik timecode secara real-time saat diputar
    LaunchedEffect(isPlaying, totalTimelineDurationMs) {
        if (isPlaying) {
            val startClock = System.currentTimeMillis() - currentPlayheadMs
            while (isPlaying) {
                val elapsed = System.currentTimeMillis() - startClock
                if (elapsed >= totalTimelineDurationMs) {
                    currentPlayheadMs = totalTimelineDurationMs
                    onTogglePlay()
                    break
                }
                currentPlayheadMs = elapsed
                kotlinx.coroutines.delay(33L)
            }
        }
    }

    // Keep the playhead fixed while the timeline content scrolls beneath it.
    LaunchedEffect(currentPlayheadMs, isPlaying) {
        val scrollTarget = with(density) { (currentPlayheadMs / 30f).dp.roundToPx() }
        if (kotlin.math.abs(timelineScroll.value - scrollTarget) > 1) {
            timelineScroll.scrollTo(scrollTarget.coerceAtLeast(0))
        }
    }

    LaunchedEffect(timelineScroll, totalTimelineDurationMs) {
        snapshotFlow { timelineScroll.value }.collect { scrollPx ->
            val timelineTimeMs = with(density) {
                (scrollPx / density.density * 30f).toLong()
            }
            currentPlayheadMs = timelineTimeMs.coerceIn(0L, totalTimelineDurationMs)
        }
    }

    // Informasi Klip Terpilih berdasarkan playhead saat ini atau seleksi manual
    val activeClip = remember(currentPlayheadMs, selectedClipId, videoClips, audioClips) {
        if (selectedClipMediaType == ClipMediaType.AUDIO) {
            audioClips.find { it.id == selectedClipId } ?: videoClips.firstOrNull()
        } else {
            videoClips.find { clip ->
                currentPlayheadMs >= clip.startOffsetMs && currentPlayheadMs < (clip.startOffsetMs + clip.durationMs)
            } ?: videoClips.find { it.id == selectedClipId } ?: videoClips.firstOrNull()
        }
    }
    val previewVideoClip = videoClips.find {
        currentPlayheadMs >= it.startOffsetMs && currentPlayheadMs < it.startOffsetMs + it.durationMs
    }
    val activeTimelineAudioClips = audioClips.filter { clip ->
        currentPlayheadMs >= clip.startOffsetMs &&
            currentPlayheadMs < clip.startOffsetMs + clip.durationMs
    }
    val activePlayableAudioClips = activeTimelineAudioClips.filter {
        it.uriString != null && it.id !in inaccessibleMediaIds
    }
    val activeAudioSources = activePlayableAudioClips
        .take(MAX_SIMULTANEOUS_AUDIO_PREVIEW_CLIPS)
        .map { clip ->
            AudioPreviewSource(
                clipId = clip.id,
                uriString = requireNotNull(clip.uriString),
                sourceOffsetMs = clip.sourceOffsetMs,
                durationMs = clip.durationMs,
                speedMultiplier = clip.speedMultiplier
            )
        }

    LaunchedEffect(activeAudioSources) {
        val activeIds = activeAudioSources.mapTo(mutableSetOf()) { it.clipId }
        audioPreviewPlayers.keys.filterNot { it in activeIds }.toList().forEach { clipId ->
            audioPreviewPlayers.remove(clipId)?.release()
            loadedAudioPreviewSources.remove(clipId)
            audioPreviewErrorIds = audioPreviewErrorIds - clipId
        }

        activeAudioSources.forEach { source ->
            val player = audioPreviewPlayers.getOrPut(source.clipId) {
                ExoPlayer.Builder(context).build().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                            .build(),
                        false
                    )
                    addListener(object : Player.Listener {
                        override fun onPlayerError(error: PlaybackException) {
                            Log.e(
                                "CutScreen",
                                "Could not play audio clip ${source.clipId}",
                                error
                            )
                            audioPreviewErrorIds = audioPreviewErrorIds + source.clipId
                        }
                    })
                }
            }
            if (loadedAudioPreviewSources[source.clipId] != source) {
                try {
                    val endPositionMs = source.sourceOffsetMs +
                        (source.durationMs * source.speedMultiplier).roundToInt()
                    require(endPositionMs > source.sourceOffsetMs) {
                        "Audio clip duration must be greater than zero."
                    }
                    val mediaItem = MediaItem.Builder()
                        .setUri(Uri.parse(source.uriString))
                        .setClippingConfiguration(
                            MediaItem.ClippingConfiguration.Builder()
                                .setStartPositionMs(source.sourceOffsetMs)
                                .setEndPositionMs(endPositionMs)
                                .build()
                        )
                        .build()
                    player.setMediaItem(mediaItem)
                    player.playbackParameters = PlaybackParameters(
                        source.speedMultiplier.coerceIn(0.1f, 4f)
                    )
                    player.prepare()
                    loadedAudioPreviewSources[source.clipId] = source
                    audioPreviewErrorIds = audioPreviewErrorIds - source.clipId
                } catch (exception: Exception) {
                    Log.e("CutScreen", "Could not prepare audio clip ${source.clipId}", exception)
                    audioPreviewErrorIds = audioPreviewErrorIds + source.clipId
                }
            }
        }
    }

    LaunchedEffect(currentPlayheadMs, isPlaying, activeAudioSources, audioClips, masterVolume) {
        activeAudioSources.forEach { source ->
            val player = audioPreviewPlayers[source.clipId] ?: return@forEach
            val clip = audioClips.find { it.id == source.clipId } ?: return@forEach
            player.volume = (clip.volume * masterVolume).coerceIn(0f, 1f)
            player.playbackParameters = PlaybackParameters(
                clip.speedMultiplier.coerceIn(0.1f, 4f)
            )
            val relativeTimelineMs = (currentPlayheadMs - clip.startOffsetMs).coerceAtLeast(0L)
            val desiredPositionMs = (relativeTimelineMs * clip.speedMultiplier)
                .roundToInt()
                .toLong()
                .coerceAtLeast(0L)
            val seekThresholdMs = if (isPlaying) 250L else 80L
            if (kotlin.math.abs(player.currentPosition - desiredPositionMs) > seekThresholdMs) {
                player.seekTo(desiredPositionMs)
            }
            if (isPlaying && source.clipId !in audioPreviewErrorIds) {
                player.play()
            } else {
                player.pause()
            }
        }
    }

    LaunchedEffect(previewVideoClip?.id, previewVideoClip?.uriString) {
        onVideoUriChanged(previewVideoClip?.uriString)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // ============================================
        // 1. AREA MONITOR PREVIEW VIDEO & HUD
        // ============================================
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFF0F0F11)),
            contentAlignment = Alignment.Center
        ) {
            val ratio = aspectRatio.ratioFloat

            // Bingkai aspek rasio video responsif (16:9, 9:16, 1:1, 4:5, 21:9)
            BoxWithConstraints(
                modifier = Modifier
                    .padding(8.dp)
                    .aspectRatio(ratio, matchHeightConstraintsFirst = aspectRatio.isVertical)
                    .fillMaxHeight(if (aspectRatio.isVertical) 0.94f else 0.88f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF1E1E24)),
                contentAlignment = Alignment.Center
            ) {
                val canvasWidthPx = constraints.maxWidth
                val canvasHeightPx = constraints.maxHeight

                // Tampilan preview video nyata menggunakan ExoPlayer
                // ✅ Fix #1: colorStudioState diteruskan ke VideoPlayerView untuk grading GPU
                VideoPlayerView(
                    uri = currentVideoUri,
                    isPlaying = isPlaying,
                    seekToMs = if (previewVideoClip != null) {
                        previewVideoClip.sourceOffsetMs +
                            (((currentPlayheadMs - previewVideoClip.startOffsetMs).coerceAtLeast(0L) * previewVideoClip.speedMultiplier).toLong())
                    } else 0L,
                    volume = previewVideoClip?.volume ?: 1.0f,
                    speedMultiplier = previewVideoClip?.speedMultiplier ?: 1.0f,
                    colorState = colorStudioState,
                    modifier = Modifier.fillMaxSize(),
                    sharedExoPlayer = sharedExoPlayer
                )

                // 1. Real-time Color Grading Effect Overlay (Wheels, LUT, CST, Luma)
                if (colorStudioState != null) {
                    ColorGradingOverlay(
                        state = colorStudioState,
                        isBypassed = false,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                // 2. Real-time Track V2 Title / Subtitle Overlay dari Fusion Lite
                titleElements.filter {
                    currentPlayheadMs >= it.startTimeMs() &&
                        currentPlayheadMs < it.startTimeMs() + it.durationMs()
                }.forEach { element ->
                    val titleFontFamily = remember(element.id, element.font) {
                        resolveTitleFontFamily(context, element)
                    }
                    val transform = keyframeState.interpolateTransform(currentPlayheadMs)
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .offset {
                                IntOffset(
                                    (((element.x - 0.5f) * canvasWidthPx) + transform.posX * canvasWidthPx / 100f).roundToInt(),
                                    (((element.y - 0.5f) * canvasHeightPx) + transform.posY * canvasHeightPx / 100f).roundToInt()
                                )
                            }
                            .scale(transform.scale)
                            .alpha((element.opacity * transform.opacity).coerceIn(0f, 1f))
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(element.bgColor))
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        if (element.wordHighlight) {
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                element.text.split(" ").forEachIndexed { i, word ->
                                    Text(
                                        text = word,
                                        fontSize = (element.fontSize * 0.85f).sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (i == 1) Color(element.highlightColor) else Color(element.textColor)
                                    )
                                }
                            }
                        } else {
                            Text(
                                text = element.text,
                                fontSize = (element.fontSize * 0.85f).sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(element.textColor),
                                fontFamily = titleFontFamily
                            )
                        }
                    }
                }

                // Badge Format Aspek Rasio di sudut kiri atas video
                Surface(
                    color = Color.Black.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                ) {
                    Text(
                        text = aspectRatio.label.substringBefore(" "),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                    )
                }

                // Timestamp HUD di sudut video
                Surface(
                    color = Color.Black.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(10.dp)
                ) {
                    val curTotalSec = currentPlayheadMs / 1000
                    val curMins = curTotalSec / 60
                    val curSecs = curTotalSec % 60
                    val curFrames = ((currentPlayheadMs % 1000) * 30 / 1000)
                    val timeString = String.format(java.util.Locale.US, "%02d:%02d:%02d:%02d", 0, curMins, curSecs, curFrames)
                    val totalSec = ((activeClip?.durationMs ?: totalTimelineDurationMs) / 1000.0)
                    Text(
                        text = "$timeString / ${String.format(java.util.Locale.US, "%.1fs", totalSec)}",
                        color = Color.White,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }

                // Quick Import Badge di pojok kanan atas video
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            importDialogInitialTab = 0
                            showImportDialog = true
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            Icons.Rounded.AddCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "+ Import",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }

                activeClip?.takeIf { it.id in inaccessibleMediaIds }?.let { missingClip ->
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 48.dp, start = 8.dp, end = 8.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Media offline: ${missingClip.name}",
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            TextButton(
                                onClick = {
                                    relinkClipId = missingClip.id
                                    val mimeType = when (missingClip.mediaType) {
                                        ClipMediaType.VIDEO -> "video/*"
                                        ClipMediaType.PHOTO -> "image/*"
                                        ClipMediaType.AUDIO -> "audio/*"
                                    }
                                    relinkPickerLauncher.launch(arrayOf(mimeType))
                                }
                            ) {
                                Text("Cari file")
                            }
                        }

                        val failedAudioClip = activeTimelineAudioClips.firstOrNull {
                            it.id in audioPreviewErrorIds
                        }
                        val inaccessibleAudioClip = activeTimelineAudioClips.firstOrNull {
                            it.id in inaccessibleMediaIds
                        }
                        val sourceMissingAudioClip = activeTimelineAudioClips.firstOrNull {
                            it.uriString == null
                        }
                        val audioPreviewStatus = when {
                            failedAudioClip != null -> "Audio tidak dapat diputar: ${failedAudioClip.name}"
                            inaccessibleAudioClip != null ->
                                "Audio offline: ${inaccessibleAudioClip.name}. Gunakan Cari file untuk menautkan ulang."
                            sourceMissingAudioClip != null ->
                                "Sumber audio belum tersedia: ${sourceMissingAudioClip.name}."
                            activePlayableAudioClips.size > MAX_SIMULTANEOUS_AUDIO_PREVIEW_CLIPS ->
                                "Preview mencampur maksimal $MAX_SIMULTANEOUS_AUDIO_PREVIEW_CLIPS klip audio sekaligus."
                            else -> null
                        }
                        audioPreviewStatus?.let { message ->
                            Surface(
                                color = MaterialTheme.colorScheme.errorContainer,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .padding(
                                        top = if (activeClip?.id?.let { it in inaccessibleMediaIds } == true) {
                                            96.dp
                                        } else {
                                            48.dp
                                        }
                                    )
                            ) {
                                Text(
                                    text = message,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        // ========================================================
        // 2. FLOATING ACTION ISLAND (TOMBOL CEPAT EDITING M3)
        // ========================================================
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(24.dp),
            tonalElevation = 6.dp,
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .padding(vertical = 6.dp)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val hasSelectedClip = if (selectedClipMediaType == ClipMediaType.AUDIO) audioClips.any { it.id == selectedClipId } else videoClips.any { it.id == selectedClipId }
                val canDelete = if (selectedClipMediaType == ClipMediaType.AUDIO) audioClips.isNotEmpty() else videoClips.isNotEmpty()
                val selectedClip = if (selectedClipMediaType == ClipMediaType.AUDIO) {
                    audioClips.find { it.id == selectedClipId }
                } else {
                    videoClips.find { it.id == selectedClipId }
                }
                val splitOffsetMs = splitOffsetAtPlayhead(selectedClip, currentPlayheadMs)

                // 1. Split Clip (Video/Foto atau Audio)
                IconButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (selectedClipMediaType == ClipMediaType.AUDIO) {
                            val idx = audioClips.indexOfFirst { it.id == selectedClipId }
                            val target = audioClips.getOrNull(idx)
                            val offsetMs = splitOffsetAtPlayhead(target, currentPlayheadMs)
                            if (target != null && offsetMs != null) {
                                val part1 = target.copy(
                                    durationMs = offsetMs,
                                    name = "${target.name.substringBeforeLast(".")}_pt1"
                                )
                                val newId = "a${nextIdCounter++}"
                                val part2 = target.copy(
                                    id = newId,
                                    durationMs = target.durationMs - offsetMs,
                                    startOffsetMs = target.startOffsetMs + offsetMs,
                                    sourceOffsetMs = target.sourceOffsetMs + (offsetMs * target.speedMultiplier).toLong(),
                                    name = "${target.name.substringBeforeLast(".")}_pt2"
                                )
                                val updatedClips = audioClips.toMutableList()
                                updatedClips[idx] = part1
                                updatedClips.add(idx + 1, part2)
                                audioClips = updatedClips
                                selectedClipId = newId
                            }
                        } else {
                            val idx = videoClips.indexOfFirst { it.id == selectedClipId }
                            val target = videoClips.getOrNull(idx)
                            val offsetMs = splitOffsetAtPlayhead(target, currentPlayheadMs)
                            if (target != null && offsetMs != null) {
                                val part1 = target.copy(
                                    durationMs = offsetMs,
                                    name = "${target.name.substringBeforeLast(".")}_part1"
                                )
                                val newId = "v${nextIdCounter++}"
                                val part2 = target.copy(
                                    id = newId,
                                    durationMs = target.durationMs - offsetMs,
                                    startOffsetMs = target.startOffsetMs + offsetMs,
                                    sourceOffsetMs = target.sourceOffsetMs + (offsetMs * target.speedMultiplier).toLong(),
                                    name = "${target.name.substringBeforeLast(".")}_part2"
                                )
                                val updatedClips = videoClips.toMutableList()
                                updatedClips[idx] = part1
                                updatedClips.add(idx + 1, part2)
                                videoClips = updatedClips
                                selectedClipId = newId
                            }
                        }
                    },
                    enabled = splitOffsetMs != null
                ) {
                    Icon(Icons.Rounded.ContentCut, contentDescription = "Split klip pada playhead")
                }

                // 2. Ripple Delete
                IconButton(
                    onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    if (selectedClipMediaType == ClipMediaType.AUDIO) {
                        if (audioClips.size > 1) {
                            val idx = audioClips.indexOfFirst { it.id == selectedClipId }
                            if (idx != -1) {
                                val mutable = audioClips.toMutableList()
                                mutable.removeAt(idx)
                                var offset = 0L
                                audioClips = mutable.map { c -> c.copy(startOffsetMs = offset).also { offset += c.durationMs } }
                                selectedClipId = audioClips[maxOf(0, idx - 1)].id
                            }
                        }
                    } else {
                        if (videoClips.size > 1) {
                            val idx = videoClips.indexOfFirst { it.id == selectedClipId }
                            if (idx != -1) {
                                val mutable = videoClips.toMutableList()
                                mutable.removeAt(idx)
                                var offset = 0L
                                videoClips = mutable.map { c -> c.copy(startOffsetMs = offset).also { offset += c.durationMs } }
                                selectedClipId = videoClips[maxOf(0, idx - 1)].id
                            }
                        }
                    }
                    },
                    enabled = canDelete
                ) {
                    Icon(Icons.Rounded.DeleteSweep, contentDescription = "Ripple Delete")
                }

                // 3. Speed / Duration Settings
                IconButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        showSpeedDialog = true
                    },
                    enabled = hasSelectedClip
                ) {
                    Icon(Icons.Rounded.Speed, contentDescription = "Kecepatan Klip")
                }

                // 4. Volume / Mute Settings
                IconButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        showVolumeDialog = true
                    },
                    enabled = hasSelectedClip
                ) {
                    val currentVol = if (selectedClipMediaType == ClipMediaType.AUDIO) {
                        audioClips.find { it.id == selectedClipId }?.volume ?: 1.0f
                    } else {
                        videoClips.find { it.id == selectedClipId }?.volume ?: 1.0f
                    }
                    val icon = if (currentVol == 0f) Icons.Rounded.VolumeOff else Icons.Rounded.VolumeUp
                    Icon(icon, contentDescription = "Volume / Mute Klip")
                }

                // 5. Edit keyframes at the current playhead
                IconButton(
                    onClick = { showKeyframeDialog = true },
                    enabled = hasSelectedClip
                ) {
                    Icon(Icons.Rounded.AutoFixHigh, contentDescription = "Edit keyframes")
                }

                // 6. Duplicate
                IconButton(
                    onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (selectedClipMediaType == ClipMediaType.AUDIO) {
                        val idx = audioClips.indexOfFirst { it.id == selectedClipId }
                        if (idx != -1) {
                            val target = audioClips[idx]
                            val newId = "a${nextIdCounter++}"
                            val dup = target.copy(id = newId, name = "${target.name.substringBeforeLast(".")}_copy")
                            val mutable = audioClips.toMutableList()
                            mutable.add(idx + 1, dup)
                            var offset = 0L
                            audioClips = mutable.map { c -> c.copy(startOffsetMs = offset).also { offset += c.durationMs } }
                            selectedClipId = newId
                        }
                    } else {
                        val idx = videoClips.indexOfFirst { it.id == selectedClipId }
                        if (idx != -1) {
                            val target = videoClips[idx]
                            val newId = "v${nextIdCounter++}"
                            val dup = target.copy(id = newId, name = "${target.name.substringBeforeLast(".")}_copy")
                            val mutable = videoClips.toMutableList()
                            mutable.add(idx + 1, dup)
                            var offset = 0L
                            videoClips = mutable.map { c -> c.copy(startOffsetMs = offset).also { offset += c.durationMs } }
                            selectedClipId = newId
                        }
                    }
                }) {
                    Icon(Icons.Rounded.ControlPointDuplicate, contentDescription = "Duplicate")
                }

                // Divider vertikal tipis
                Box(
                    modifier = Modifier
                        .height(24.dp)
                        .width(1.dp)
                        .background(MaterialTheme.colorScheme.outlineVariant)
                )

                // 5. Tombol Pintas Impor Video / Foto
                IconButton(onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    importDialogInitialTab = 0
                    showImportDialog = true
                }) {
                    Icon(Icons.Rounded.VideoCall, contentDescription = "Import Video/Foto", tint = MaterialTheme.colorScheme.primary)
                }

                // 6. Tombol Pintas Impor Audio
                IconButton(onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    importDialogInitialTab = 1
                    showImportDialog = true
                }) {
                    Icon(Icons.Rounded.LibraryMusic, contentDescription = "Tambah Audio", tint = Color(0xFF10B981))
                }
            }
        }

        // ========================================================
        // 3. AREA MULTI-TRACK MAGNETIC TIMELINE (V1 + A1)
        // ========================================================
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .height(240.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            tonalElevation = 4.dp
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Header timeline & Tombol Import Aksi Utama
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            // Badge track video, audio, dan teks
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "V1",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Text(
                                        text = "•",
                                        fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.outline
                                    )
                                    Text(
                                        text = "A1",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 11.sp,
                                        color = Color(0xFF10B981)
                                    )
                                    Text(
                                        text = "•",
                                        fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.outline
                                    )
                                    Text(
                                        text = "T1",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.tertiary
                                    )
                                }
                            }

                            // Tombol Impor Video/Foto
                            FilledTonalButton(
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    importDialogInitialTab = 0
                                    showImportDialog = true
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Icon(Icons.Rounded.AddPhotoAlternate, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("+ Video/Foto", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }

                            // Tombol Tambah Audio
                            FilledTonalButton(
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    importDialogInitialTab = 1
                                    showImportDialog = true
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = Color(0xFF10B981).copy(alpha = 0.2f),
                                    contentColor = Color(0xFF10B981)
                                ),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Icon(Icons.Rounded.Audiotrack, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("+ Audio", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }

                            FilledTonalButton(
                                onClick = {
                                    titlingState?.addPlainText(timelineMsToTitleFrame(currentPlayheadMs))
                                        ?.let { title ->
                                            titlingState.selectedElementId = title.id
                                            onEditTitle(title.id)
                                        }
                                },
                                enabled = titlingState != null,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Icon(Icons.Rounded.Title, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("+ Teks", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }

                        // Tombol Play / Pause Utama
                        FilledIconButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onTogglePlay()
                            },
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = "Play/Pause"
                            )
                        }
                    }

                    // Divider track
                    Divider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                    // Kontainer Kedua Track (V1 Video/Foto & A1 Audio) dengan Playhead Bergerak
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(vertical = 4.dp)
                    ) {
                        val timelineViewportWidth = maxWidth
                        val timelineContentWidth = timelineViewportWidth + (totalTimelineDurationMs / 30f).dp
                        Column(
                            modifier = Modifier
                                .fillMaxHeight()
                                .horizontalScroll(timelineScroll),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                        // ============================================
                        // TRACK V1 (VIDEO & FOTO)
                        // ============================================
                        Row(
                            modifier = Modifier
                                .width(timelineContentWidth)
                                .height(72.dp)
                        ) {
                            Box(modifier = Modifier.fillMaxSize()) {
                            if (videoClips.isEmpty()) {
                                Surface(
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        importDialogInitialTab = 0
                                        showImportDialog = true
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.5f),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                                    modifier = Modifier
                                        .offset(x = 60.dp)
                                        .width(300.dp)
                                        .fillMaxHeight()
                                        .padding(vertical = 4.dp, horizontal = 2.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.Center
                                    ) {
                                        Icon(
                                            Icons.Rounded.AddCircleOutline,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = "Ketuk untuk tambah video/foto",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            } else {
                                videoClips.forEach { clip ->
                                    val isSelected = clip.id == selectedClipId && selectedClipMediaType != ClipMediaType.AUDIO
                                    val clipWidth = (clip.durationMs / 30f).dp

                                    Box(
                                        modifier = Modifier
                                            .offset(x = 60.dp + (clip.startOffsetMs / 30f).dp)
                                            .width(clipWidth.coerceAtLeast(1.dp))
                                            .fillMaxHeight()
                                            .padding(horizontal = 2.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(Color(clip.colorTag))
                                            .border(
                                                width = if (isSelected) 2.dp else 0.dp,
                                                color = if (isSelected) Color.White else Color.Transparent,
                                                shape = RoundedCornerShape(8.dp)
                                            )
                                            .clickable {
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                selectedClipId = clip.id
                                                selectedClipMediaType = clip.mediaType
                                                currentPlayheadMs = clip.startOffsetMs
                                                onVideoUriChanged(clip.uriString)
                                            }
                                            .padding(8.dp)
                                    ) {
                                        clipThumbnails[clip.id]?.let { bitmap ->
                                            Image(
                                                bitmap = bitmap.asImageBitmap(),
                                                contentDescription = "Thumbnail ${clip.name}",
                                                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                                                modifier = Modifier
                                                    .fillMaxSize()
                                                    .alpha(0.72f)
                                            )
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxSize()
                                                    .background(Color.Black.copy(alpha = 0.18f))
                                            )
                                        }
                                                keyframeState.keyframes
                                                    .filter { it.timeMs in clip.startOffsetMs..(clip.startOffsetMs + clip.durationMs) }
                                                    .forEach { keyframe ->
                                                        val fraction = if (clip.durationMs > 0) {
                                                            (keyframe.timeMs - clip.startOffsetMs).toFloat() / clip.durationMs
                                                        } else 0f
                                                        Text(
                                                            text = "◆",
                                                            color = Color.White,
                                                            fontSize = 10.sp,
                                                            modifier = Modifier
                                                                .align(Alignment.TopStart)
                                                                .offset(x = (fraction * clipWidth.value).dp - 4.dp)
                                                        )
                                                    }
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                imageVector = if (clip.mediaType == ClipMediaType.PHOTO) Icons.Rounded.Image else Icons.Rounded.Videocam,
                                                contentDescription = null,
                                                tint = Color.White.copy(alpha = 0.85f),
                                                modifier = Modifier.size(14.dp)
                                            )
                                            Text(
                                                text = clip.name,
                                                color = Color.White,
                                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }

                                        Surface(
                                            color = Color.Black.copy(alpha = 0.5f),
                                            shape = RoundedCornerShape(4.dp),
                                            modifier = Modifier.align(Alignment.BottomEnd)
                                        ) {
                                            Text(
                                                text = if (clip.speedMultiplier != 1.0f) "${clip.speedMultiplier}x • ${clip.durationMs / 1000.0}s" else "${clip.durationMs / 1000.0}s",
                                                color = Color.White.copy(alpha = 0.9f),
                                                style = MaterialTheme.typography.labelSmall,
                                                fontSize = 9.sp,
                                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                            )
                                        }
                                    }
                                }
                            }
                            }
                        }

                        // ============================================
                        // TRACK A1 (AUDIO & SFX)
                        // ============================================
                        Row(
                            modifier = Modifier
                                .width(timelineContentWidth)
                                .height(56.dp)
                        ) {
                            Box(modifier = Modifier.fillMaxSize()) {
                            if (audioClips.isEmpty()) {
                                Surface(
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        importDialogInitialTab = 1
                                        showImportDialog = true
                                    },
                                    shape = RoundedCornerShape(8.dp),
                                    color = Color(0xFF10B981).copy(alpha = 0.08f),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF10B981).copy(alpha = 0.25f)),
                                    modifier = Modifier
                                        .offset(x = 60.dp)
                                        .width(260.dp)
                                        .fillMaxHeight()
                                        .padding(vertical = 4.dp, horizontal = 2.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.Center
                                    ) {
                                        Icon(
                                            Icons.Rounded.Audiotrack,
                                            contentDescription = null,
                                            tint = Color(0xFF10B981),
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = "Ketuk untuk tambah musik/audio",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(0xFF10B981)
                                        )
                                    }
                                }
                            } else {
                                audioClips.forEach { clip ->
                                val isSelected = clip.id == selectedClipId && selectedClipMediaType == ClipMediaType.AUDIO
                                val clipWidth = (clip.durationMs / 30f).dp

                                Box(
                                    modifier = Modifier
                                        .offset(x = 60.dp + (clip.startOffsetMs / 30f).dp)
                                        .width(clipWidth.coerceAtLeast(1.dp))
                                        .fillMaxHeight()
                                        .padding(horizontal = 2.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color(clip.colorTag))
                                        .border(
                                            width = if (isSelected) 2.dp else 0.dp,
                                            color = if (isSelected) Color.White else Color.Transparent,
                                            shape = RoundedCornerShape(8.dp)
                                        )
                                        .clickable {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            selectedClipId = clip.id
                                            selectedClipMediaType = ClipMediaType.AUDIO
                                            currentPlayheadMs = clip.startOffsetMs
                                        }
                                        .padding(6.dp)
                                ) {
                                    Column(
                                        modifier = Modifier.fillMaxSize(),
                                        verticalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Audiotrack,
                                                contentDescription = null,
                                                tint = Color.White.copy(alpha = 0.9f),
                                                modifier = Modifier.size(12.dp)
                                            )
                                            Text(
                                                text = clip.name,
                                                color = Color.White,
                                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                maxLines = 1,
                                                fontSize = 10.sp,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }

                                        // Simulasi Waveform Audio Bar
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(14.dp),
                                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            val barHeights = listOf(0.4f, 0.7f, 0.9f, 0.5f, 0.8f, 1f, 0.6f, 0.3f, 0.8f, 0.5f, 0.9f, 0.7f, 0.4f)
                                            barHeights.forEach { h ->
                                                Box(
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .fillMaxHeight(h)
                                                        .background(Color.White.copy(alpha = 0.6f), RoundedCornerShape(1.dp))
                                                )
                                            }
                                        }
                                    }

                                    Surface(
                                        color = Color.Black.copy(alpha = 0.5f),
                                        shape = RoundedCornerShape(4.dp),
                                        modifier = Modifier.align(Alignment.BottomEnd)
                                    ) {
                                        Text(
                                            text = "${clip.durationMs / 1000.0}s",
                                            color = Color.White.copy(alpha = 0.9f),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontSize = 8.sp,
                                            modifier = Modifier.padding(horizontal = 3.dp, vertical = 1.dp)
                                        )
                                    }
                                }
                            }
                        }
                            }
                        }
                    }

                        // ============================================
                        // TRACK T1 (TITLE & TEXT OVERLAYS)
                        // ============================================
                        Row(
                            modifier = Modifier
                                .width(timelineContentWidth)
                                .height(52.dp)
                        ) {
                            Box(modifier = Modifier.fillMaxSize()) {
                                Surface(
                                    color = MaterialTheme.colorScheme.tertiaryContainer,
                                    shape = RoundedCornerShape(6.dp),
                                    modifier = Modifier
                                        .align(Alignment.CenterStart)
                                        .padding(start = 8.dp)
                                ) {
                                    Text(
                                        text = "T1",
                                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }

                                if (titleElements.isEmpty()) {
                                    Surface(
                                        onClick = {
                                            titlingState?.addPlainText(timelineMsToTitleFrame(currentPlayheadMs))
                                                ?.let { title -> onEditTitle(title.id) }
                                        },
                                        enabled = titlingState != null,
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f),
                                        border = androidx.compose.foundation.BorderStroke(
                                            1.dp,
                                            MaterialTheme.colorScheme.tertiary.copy(alpha = 0.35f)
                                        ),
                                        modifier = Modifier
                                            .offset(x = 60.dp)
                                            .width(260.dp)
                                            .fillMaxHeight()
                                            .padding(vertical = 4.dp, horizontal = 2.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.Center
                                        ) {
                                            Icon(
                                                Icons.Rounded.Title,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                                modifier = Modifier.size(14.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = "Ketuk untuk tambah teks",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onTertiaryContainer
                                            )
                                        }
                                    }
                                }

                                titleElements.forEach { title ->
                                    val latestTitle by rememberUpdatedState(title)
                                    val startMs = title.startTimeMs()
                                    val durationMs = title.durationMs()
                                    val clipWidth = (durationMs / TIMELINE_MILLIS_PER_DP).dp
                                    val isSelected = title.id == titlingState?.selectedElementId

                                    Box(
                                        modifier = Modifier
                                            .offset(x = 60.dp + (startMs / TIMELINE_MILLIS_PER_DP).dp)
                                            .width(clipWidth.coerceAtLeast(48.dp))
                                            .fillMaxHeight()
                                            .padding(horizontal = 2.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(MaterialTheme.colorScheme.tertiaryContainer)
                                            .border(
                                                width = if (isSelected) 2.dp else 0.dp,
                                                color = if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                                                shape = RoundedCornerShape(8.dp)
                                            )
                                            .clickable {
                                                titlingState?.selectedElementId = title.id
                                                currentPlayheadMs = startMs
                                                onEditTitle(title.id)
                                            }
                                            .pointerInput(title.id, density.density) {
                                                var initialStartFrame = title.startFrame.toFloat()
                                                var accumulatedDragFrames = 0f
                                                detectDragGestures(
                                                    onDragStart = {
                                                        initialStartFrame = latestTitle.startFrame.toFloat()
                                                        accumulatedDragFrames = 0f
                                                    }
                                                ) { change, dragAmount ->
                                                    change.consume()
                                                    accumulatedDragFrames +=
                                                        dragAmount.x / density.density *
                                                            (TITLE_FRAME_RATE / 1000f * TIMELINE_MILLIS_PER_DP)
                                                    val newStartFrame = (initialStartFrame + accumulatedDragFrames)
                                                        .roundToInt()
                                                        .coerceAtLeast(0)
                                                    titlingState?.updateElement(
                                                        latestTitle.copy(startFrame = newStartFrame)
                                                    )
                                                }
                                            }
                                            .padding(start = 8.dp, end = 12.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .padding(end = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                Icons.Rounded.Title,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                                modifier = Modifier.size(12.dp)
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text(
                                                text = title.text.ifBlank { "Teks" },
                                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Text(
                                                text = String.format(java.util.Locale.US, "%.1fs", durationMs / 1000f),
                                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontSize = 9.sp
                                            )
                                        }

                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.CenterEnd)
                                                .fillMaxHeight()
                                                .width(12.dp)
                                                .background(
                                                    MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.28f),
                                                    RoundedCornerShape(topEnd = 8.dp, bottomEnd = 8.dp)
                                                )
                                                .pointerInput(title.id, density.density) {
                                                    var initialDurationFrames = title.durationFrames.toFloat()
                                                    var accumulatedResizeFrames = 0f
                                                    detectDragGestures(
                                                        onDragStart = {
                                                            initialDurationFrames = latestTitle.durationFrames.toFloat()
                                                            accumulatedResizeFrames = 0f
                                                        }
                                                    ) { change, dragAmount ->
                                                        change.consume()
                                                        accumulatedResizeFrames +=
                                                            dragAmount.x / density.density *
                                                                (TITLE_FRAME_RATE / 1000f * TIMELINE_MILLIS_PER_DP)
                                                        val newDurationFrames = (initialDurationFrames + accumulatedResizeFrames)
                                                            .roundToInt()
                                                            .coerceAtLeast(1)
                                                        titlingState?.updateElement(
                                                            latestTitle.copy(durationFrames = newDurationFrames)
                                                        )
                                                    }
                                                }
                                        )
                                    }
                                }
                            }
                        }

                    // Fixed playhead; horizontal scrolling moves the tracks underneath.
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .offset(x = 60.dp)
                            .fillMaxHeight()
                            .width(2.dp)
                            .background(MaterialTheme.colorScheme.error)
                    ) {
                        // Kepala playhead bulat di bagian atas
                        Surface(
                            color = MaterialTheme.colorScheme.error,
                            shape = CircleShape,
                            modifier = Modifier
                                .size(12.dp)
                                .offset(x = (-5).dp, y = 0.dp)
                        ) {}
                    }
                }
            }
        }
    }

    // ========================================================
    // 4. DIALOG / MODAL IMPORT MEDIA & AUDIO
    // ========================================================
    if (showImportDialog) {
        ImportMediaDialog(
            initialTab = importDialogInitialTab,
            onDismiss = { showImportDialog = false },
            onPickVideo = {
                showImportDialog = false
                videoPickerLauncher.launch(arrayOf("video/*"))
            },
            onPickPhoto = {
                showImportDialog = false
                photoPickerLauncher.launch(arrayOf("image/*"))
            },
            onPickAudio = {
                showImportDialog = false
                audioPickerLauncher.launch(arrayOf("audio/*"))
            },
            onAddPresetVideoPhoto = { name, isPhoto, durationMs, color ->
                showImportDialog = false
                val newId = "v${nextIdCounter++}"
                val newClip = TimelineClip(
                    id = newId,
                    name = name,
                    durationMs = durationMs,
                    startOffsetMs = videoClips.sumOf { it.durationMs },
                    colorTag = color,
                    mediaType = if (isPhoto) ClipMediaType.PHOTO else ClipMediaType.VIDEO
                )
                videoClips = videoClips + newClip
                selectedClipId = newId
                selectedClipMediaType = newClip.mediaType
            },
            onAddPresetAudio = { name, durationMs, color ->
                showImportDialog = false
                val newId = "a${nextIdCounter++}"
                val newClip = TimelineClip(
                    id = newId,
                    name = name,
                    durationMs = durationMs,
                    startOffsetMs = audioClips.sumOf { it.durationMs },
                    colorTag = color,
                    mediaType = ClipMediaType.AUDIO
                )
                audioClips = audioClips + newClip
                selectedClipId = newId
                selectedClipMediaType = ClipMediaType.AUDIO
            }
        )
    }

    // ========================================================
    // 5. DIALOG PENGATURAN SPEED KELIP (0.25x - 4x)
    // ========================================================
    if (showSpeedDialog) {
        AlertDialog(
            onDismissRequest = { showSpeedDialog = false },
            title = { Text("Atur Kecepatan Klip", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val speeds = listOf(0.25f, 0.5f, 1.0f, 1.5f, 2.0f, 4.0f)
                    speeds.forEach { speed ->
                        OutlinedButton(
                            onClick = {
                                showSpeedDialog = false
                                val idx = videoClips.indexOfFirst { it.id == selectedClipId }
                                if (idx != -1) {
                                    val target = videoClips[idx]
                                    val baseDuration = (target.durationMs * target.speedMultiplier).toLong()
                                    val newDur = (baseDuration / speed).toLong().coerceAtLeast(500L)
                                    val mutable = videoClips.toMutableList()
                                    mutable[idx] = target.copy(durationMs = newDur, speedMultiplier = speed)
                                    var offset = 0L
                                    videoClips = mutable.map { c -> c.copy(startOffsetMs = offset).also { offset += c.durationMs } }
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("${speed}x Kecepatan")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSpeedDialog = false }) { Text("Tutup") }
            }
        )
    }

    // ========================================================
    // 6. DIALOG PENGATURAN VOLUME KLIP
    // ========================================================
    if (showVolumeDialog) {
        var tempVolume by remember {
            mutableStateOf(
                if (selectedClipMediaType == ClipMediaType.AUDIO) {
                    audioClips.find { it.id == selectedClipId }?.volume ?: 1.0f
                } else {
                    videoClips.find { it.id == selectedClipId }?.volume ?: 1.0f
                }
            )
        }
        AlertDialog(
            onDismissRequest = { showVolumeDialog = false },
            title = { Text("Atur Volume Klip", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Level Volume: ${(tempVolume * 100).toInt()}%")
                    Slider(
                        value = tempVolume,
                        onValueChange = { tempVolume = it },
                        valueRange = 0f..2f
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showVolumeDialog = false
                        if (selectedClipMediaType == ClipMediaType.AUDIO) {
                            val idx = audioClips.indexOfFirst { it.id == selectedClipId }
                            if (idx != -1) {
                                val mutable = audioClips.toMutableList()
                                mutable[idx] = mutable[idx].copy(volume = tempVolume)
                                audioClips = mutable
                            }
                        } else {
                            val idx = videoClips.indexOfFirst { it.id == selectedClipId }
                            if (idx != -1) {
                                val mutable = videoClips.toMutableList()
                                mutable[idx] = mutable[idx].copy(volume = tempVolume)
                                videoClips = mutable
                            }
                        }
                    }
                ) {
                    Text("Terapkan")
                }
            },
            dismissButton = {
                TextButton(onClick = { showVolumeDialog = false }) { Text("Batal") }
            }
        )
    }

    if (showKeyframeDialog) {
        val currentTransform = keyframeState.interpolateTransform(currentPlayheadMs)
        var editValue by remember(showKeyframeDialog, keyframeProperty, currentPlayheadMs) {
            mutableFloatStateOf(currentTransform.valueFor(keyframeProperty))
        }
        val selectedKeyframe = keyframeState.keyframes.find { it.id == selectedKeyframeId }
        var markerTargetTimeMs by remember(selectedKeyframeId, selectedKeyframe?.timeMs) {
            mutableFloatStateOf(selectedKeyframe?.timeMs?.toFloat() ?: 0f)
        }
        val markerRangeEndMs = maxOf(totalTimelineDurationMs, selectedKeyframe?.timeMs ?: 0L, 1L)
        var showEasingOptions by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { showKeyframeDialog = false },
            title = { Text("Editor Keyframe", fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 480.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Playhead: ${currentPlayheadMs} ms",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        AnimProperty.values().forEach { property ->
                            FilterChip(
                                selected = keyframeProperty == property,
                                onClick = {
                                    keyframeProperty = property
                                    editValue = keyframeState
                                        .interpolateTransform(currentPlayheadMs)
                                        .valueFor(property)
                                },
                                label = { Text(property.label, maxLines = 1) }
                            )
                        }
                    }

                    val formattedValue = when (keyframeProperty) {
                        AnimProperty.OPACITY -> "${(editValue * 100).roundToInt()}%"
                        AnimProperty.ROTATION -> "${editValue.roundToInt()}°"
                        else -> "%.2f".format(java.util.Locale.US, editValue)
                    }
                    Text(
                        text = "${keyframeProperty.label}: $formattedValue",
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
                    )
                    Slider(
                        value = editValue.coerceIn(keyframeProperty.minVal, keyframeProperty.maxVal),
                        onValueChange = { editValue = it },
                        valueRange = keyframeProperty.minVal..keyframeProperty.maxVal
                    )

                    Text("Interpolasi", style = MaterialTheme.typography.labelLarge)
                    Box {
                        TextButton(onClick = { showEasingOptions = true }) {
                            Text(keyframeEasing.displayName)
                        }
                        DropdownMenu(
                            expanded = showEasingOptions,
                            onDismissRequest = { showEasingOptions = false }
                        ) {
                            EasingType.values().forEach { easing ->
                                DropdownMenuItem(
                                    text = { Text(easing.displayName) },
                                    onClick = {
                                        keyframeEasing = easing
                                        showEasingOptions = false
                                    }
                                )
                            }
                        }
                    }

                    Button(
                        onClick = {
                            val keyframe = keyframeState.addOrUpdateKeyframe(
                                timeMs = currentPlayheadMs,
                                property = keyframeProperty,
                                value = editValue.coerceIn(keyframeProperty.minVal, keyframeProperty.maxVal),
                                easing = keyframeEasing
                            )
                            selectedKeyframeId = keyframe.id
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (keyframeState.hasKeyframeAt(currentPlayheadMs, keyframeProperty)) {
                                "Perbarui keyframe di playhead"
                            } else {
                                "Tambah keyframe di playhead"
                            }
                        )
                    }

                    Text("Keyframe timeline", style = MaterialTheme.typography.labelLarge)
                    if (keyframeState.keyframes.isEmpty()) {
                        Text(
                            "Belum ada keyframe. Pilih properti, atur nilainya, lalu tambahkan di playhead.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        keyframeState.keyframes
                            .sortedWith(compareBy<Keyframe> { it.timeMs }.thenBy { it.property.name })
                            .forEach { keyframe ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(
                                            if (keyframe.id == selectedKeyframeId) {
                                                MaterialTheme.colorScheme.secondaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.surfaceContainer
                                            }
                                        )
                                        .clickable {
                                            selectedKeyframeId = keyframe.id
                                            keyframeProperty = keyframe.property
                                            keyframeEasing = keyframe.easing
                                            currentPlayheadMs = keyframe.timeMs
                                        }
                                        .padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "◆",
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(end = 8.dp)
                                    )
                                    Text(
                                        text = "${keyframe.timeMs} ms · ${keyframe.property.label} · ${keyframe.value}",
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                    }

                    selectedKeyframe?.let { marker ->
                        Text(
                            text = "Geser marker: ${markerTargetTimeMs.roundToInt()} ms",
                            style = MaterialTheme.typography.labelMedium
                        )
                        Slider(
                            value = markerTargetTimeMs.coerceIn(0f, markerRangeEndMs.toFloat()),
                            onValueChange = { markerTargetTimeMs = it },
                            valueRange = 0f..markerRangeEndMs.toFloat()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    keyframeState.removeKeyframe(marker.id)
                                    val moved = keyframeState.addOrUpdateKeyframe(
                                        timeMs = markerTargetTimeMs.roundToInt()
                                            .toLong()
                                            .coerceIn(0L, markerRangeEndMs),
                                        property = marker.property,
                                        value = marker.value,
                                        easing = marker.easing
                                    )
                                    selectedKeyframeId = moved.id
                                },
                                enabled = markerTargetTimeMs.roundToInt().toLong() != marker.timeMs
                            ) {
                                Text("Pindahkan")
                            }
                            TextButton(
                                onClick = {
                                    keyframeState.removeKeyframe(marker.id)
                                    selectedKeyframeId = null
                                }
                            ) {
                                Text("Hapus")
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showKeyframeDialog = false }) {
                    Text("Selesai")
                }
            }
        )
    }
}
}

/**
 * Dialog Tabbed Import Media & Audio
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImportMediaDialog(
    initialTab: Int = 0,
    onDismiss: () -> Unit,
    onPickVideo: () -> Unit,
    onPickPhoto: () -> Unit,
    onPickAudio: () -> Unit,
    onAddPresetVideoPhoto: (String, Boolean, Long, Long) -> Unit,
    onAddPresetAudio: (String, Long, Long) -> Unit
) {
    var selectedTab by remember { mutableStateOf(initialTab) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Import Media ke Timeline",
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Tab Pilihan: Video & Foto vs Audio / Musik
                PrimaryTabRow(
                    selectedTabIndex = selectedTab,
                    containerColor = Color.Transparent
                ) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        text = { Text("Video & Foto (V1)", fontWeight = FontWeight.Bold, fontSize = 12.sp) }
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        text = { Text("Audio / Musik (A1)", fontWeight = FontWeight.Bold, fontSize = 12.sp) }
                    )
                }

                if (selectedTab == 0) {
                    // TAB 0: IMPORT VIDEO & FOTO
                    Text(
                        text = "Pilih dari Penyimpanan / Galeri HP:",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = onPickVideo,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Rounded.Videocam, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Impor Video", fontSize = 11.sp)
                        }

                        FilledTonalButton(
                            onClick = onPickPhoto,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Rounded.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Impor Foto", fontSize = 11.sp)
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Koleksi Preset & B-Roll Cepat:",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    val presets = listOf(
                        Quadruple("Drone_Sunset_Coast.mp4", false, 6500L, 0xFF0284C7),
                        Quadruple("Tokyo_City_Neon_Night.mp4", false, 5000L, 0xFF3B82F6),
                        Quadruple("Still_Camera_Portrait.jpg", true, 3500L, 0xFF8B5CF6),
                        Quadruple("Still_Product_Hero.jpg", true, 4000L, 0xFFA855F7),
                        Quadruple("Macro_Coffee_Pouring.mp4", false, 4800L, 0xFFF59E0B)
                    )

                    presets.forEach { (name, isPhoto, dur, col) ->
                        Surface(
                            onClick = { onAddPresetVideoPhoto(name, isPhoto, dur, col) },
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = if (isPhoto) Icons.Rounded.Image else Icons.Rounded.Videocam,
                                        contentDescription = null,
                                        tint = Color(col),
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Column {
                                        Text(name, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                        Text(if (isPhoto) "Foto Still • ${(dur / 1000.0)}s" else "Video Clip • ${(dur / 1000.0)}s", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Icon(Icons.Rounded.AddCircleOutline, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                } else {
                    // TAB 1: IMPORT AUDIO
                    Text(
                        text = "Pilih dari Penyimpanan HP:",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Button(
                        onClick = onPickAudio,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF059669)),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Rounded.LibraryMusic, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Impor File Audio (MP3 / WAV / M4A)")
                    }

                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Koleksi BGM & Sound Effects (SFX):",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    val audioPresets = listOf(
                        Triple("Cinematic_Ambient_Score.mp3", 16000L, 0xFF059669),
                        Triple("Lo-Fi_Chill_Beats.mp3", 14000L, 0xFF10B981),
                        Triple("Whoosh_Fast_Transition.wav", 1800L, 0xFFEA580C),
                        Triple("Camera_Shutter_Click.wav", 900L, 0xFF0284C7),
                        Triple("Voiceover_Narrator_Intro.m4a", 7500L, 0xFFD97706)
                    )

                    audioPresets.forEach { (name, dur, col) ->
                        Surface(
                            onClick = { onAddPresetAudio(name, dur, col) },
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Audiotrack,
                                        contentDescription = null,
                                        tint = Color(col),
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Column {
                                        Text(name, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                        Text("Audio Track • ${(dur / 1000.0)}s", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Icon(Icons.Rounded.AddCircleOutline, contentDescription = null, tint = Color(col))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Tutup")
            }
        }
    )
}

// Helper container data untuk 4 parameter
private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

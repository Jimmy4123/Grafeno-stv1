package com.example.ui.components

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.example.KoriAnimeApp
import com.example.core.concurrency.AppDispatchers
import com.example.core.media.ProfileMediaLimits
import com.example.core.network.UrlSecurity
import com.example.domain.model.BannerAudioConfig
import com.example.domain.model.BannerAudioSourceType
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * Plays a profile's BannerAudioConfig ONLY while mounted with [enabled] = true.
 * Never mount or enable this inside comments or community directory cards.
 */
@OptIn(UnstableApi::class)
@Composable
fun ProfileBannerAudioPlayer(
    audioConfig: BannerAudioConfig,
    enabled: Boolean,
    muted: Boolean = false,
) {
    val safeConfig = remember(audioConfig) { audioConfig.clamped() }
    if (!enabled || !safeConfig.hasAudio) return
    ActiveProfileBannerAudioPlayer(
        safeConfig = safeConfig,
        muted = muted,
    )
}

@OptIn(UnstableApi::class)
@Composable
private fun ActiveProfileBannerAudioPlayer(
    safeConfig: BannerAudioConfig,
    muted: Boolean,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentMuted by rememberUpdatedState(muted)
    val currentVolume by rememberUpdatedState(safeConfig.volume)

    val player = remember(context) {
        val appContext = context.applicationContext
        val okHttpClient = (appContext as? KoriAnimeApp)?.container?.httpClient?.okHttpClient
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 2_000,
                /* maxBufferMs = */ 8_000,
                /* bufferForPlaybackMs = */ 1_000,
                /* bufferForPlaybackAfterRebufferMs = */ 2_000,
            )
            .setTargetBufferBytes(2 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val renderersFactory = DefaultRenderersFactory(appContext)
            .setEnableDecoderFallback(true)
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val builder = ExoPlayer.Builder(appContext, renderersFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ false)
            .setHandleAudioBecomingNoisy(false)
        if (okHttpClient != null) {
            val dataSourceFactory = DefaultDataSource.Factory(
                appContext,
                OkHttpDataSource.Factory(okHttpClient),
            )
            builder.setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
        }
        builder.build().apply {
            playWhenReady = false
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY && isCurrentMediaItemLive) {
                        runCatching {
                            stop()
                            clearMediaItems()
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    runCatching {
                        stop()
                        clearMediaItems()
                    }
                }
            })
        }
    }

    LaunchedEffect(player, safeConfig) {
        val mediaUri: Uri? = withContext(AppDispatchers.io) {
            when (safeConfig.sourceType) {
                BannerAudioSourceType.NONE -> null
                BannerAudioSourceType.HTTPS_URL -> {
                    UrlSecurity.validatePublicHttpsUrl(safeConfig.audioValue)
                        ?.substringBefore('#')
                        ?.let(Uri::parse)
                }
                BannerAudioSourceType.DATA_URI -> {
                    materializeDataUriToCache(context.applicationContext, safeConfig.audioValue, safeConfig.mimeType)
                }
            }
        }

        if (mediaUri == null) {
            player.stop()
            player.clearMediaItems()
            return@LaunchedEffect
        }

        val itemBuilder = MediaItem.Builder().setUri(mediaUri)
        if (safeConfig.sourceType == BannerAudioSourceType.HTTPS_URL) {
            itemBuilder.setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(0L)
                    .setEndPositionMs(ProfileMediaLimits.MAX_EXTERNAL_MEDIA_DURATION_MS)
                    .build(),
            )
        }

        val safeVolume = safeConfig.volume.coerceIn(0f, 1f)
        val shouldPlayAudio = !muted && safeVolume > 0f
        player.repeatMode = if (safeConfig.loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !shouldPlayAudio)
            .build()
        player.volume = if (shouldPlayAudio) safeVolume else 0f
        player.setMediaItem(itemBuilder.build())
        player.prepare()
        player.playWhenReady = shouldPlayAudio
    }

    LaunchedEffect(player, muted, safeConfig.volume) {
        val safeVolume = safeConfig.volume.coerceIn(0f, 1f)
        val shouldPlayAudio = !muted && safeVolume > 0f
        val currentParams = player.trackSelectionParameters
        val isDisabled = C.TRACK_TYPE_AUDIO in currentParams.disabledTrackTypes
        if (isDisabled == shouldPlayAudio) {
            player.trackSelectionParameters = currentParams
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !shouldPlayAudio)
                .build()
        }
        player.volume = if (shouldPlayAudio) safeVolume else 0f
        if (shouldPlayAudio) {
            if (player.playbackState != Player.STATE_IDLE) player.play()
        } else {
            player.pause()
        }
    }

    DisposableEffect(lifecycleOwner, player) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> player.pause()
                Lifecycle.Event.ON_RESUME -> {
                    if (!currentMuted && currentVolume > 0f && player.playbackState != Player.STATE_IDLE) {
                        player.play()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(player) {
        onDispose {
            runCatching {
                player.stop()
                player.release()
            }
        }
    }
}

private val audioCacheLock = Any()
private const val MAX_AUDIO_BASE64_CHARS = 360_000
private const val MAX_AUDIO_DECODED_BYTES = 260 * 1024

private fun materializeDataUriToCache(
    context: Context,
    dataUri: String,
    mimeType: String,
): Uri? = runCatching {
    val base64Part = dataUri.substringAfter("base64,", "")
    if (base64Part.isBlank() || base64Part.length > MAX_AUDIO_BASE64_CHARS) return@runCatching null
    val bytes = Base64.decode(base64Part, Base64.DEFAULT)
    if (bytes.isEmpty() || bytes.size > MAX_AUDIO_DECODED_BYTES) return@runCatching null

    val cacheFolder = File(context.cacheDir, "banner_audio").apply { mkdirs() }
    val ext = when {
        mimeType.contains("ogg") -> "ogg"
        mimeType.contains("mp4") || mimeType.contains("m4a") || mimeType.contains("aac") -> "m4a"
        mimeType.contains("wav") -> "wav"
        else -> "mp3"
    }
    val hash = sha256ShortHex(bytes)
    val targetFile = File(cacheFolder, "banner_$hash.$ext")
    synchronized(audioCacheLock) {
        if (!targetFile.exists() || targetFile.length() != bytes.size.toLong()) {
            val tmpFile = File(cacheFolder, "banner_${hash}_${Thread.currentThread().id}.tmp")
            try {
                tmpFile.writeBytes(bytes)
                if (!tmpFile.renameTo(targetFile)) {
                    targetFile.writeBytes(bytes)
                }
            } finally {
                if (tmpFile.exists()) tmpFile.delete()
            }
        }
        targetFile.setLastModified(System.currentTimeMillis())
        trimAudioCache(cacheFolder, maxFiles = 8, keepFile = targetFile)
    }
    Uri.fromFile(targetFile)
}.getOrNull()

private fun sha256ShortHex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return buildString(32) {
        for (i in 0 until 16) {
            append(((digest[i].toInt() and 0xFF) or 0x100).toString(16).substring(1))
        }
    }
}

private fun trimAudioCache(folder: File, maxFiles: Int, keepFile: File) {
    val files = folder.listFiles()?.toList().orEmpty()
    if (files.size <= maxFiles) return
    files
        .filter { it.absolutePath != keepFile.absolutePath }
        .sortedBy { it.lastModified() }
        .take((files.size - maxFiles).coerceAtLeast(0))
        .forEach { it.delete() }
}

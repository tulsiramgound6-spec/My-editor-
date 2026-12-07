package com.example.myeditor

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.text.SpannableString
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.OverlaySettings
import androidx.media3.effect.TextOverlay
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.ui.PlayerView
import com.google.common.collect.ImmutableList
import kotlinx.coroutines.delay
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.abs

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    EditorScreen()
                }
            }
        }
    }
}

// Ek keyframe: time (ms) par text ki position (0..1), size, rotation
data class Kf(val t: Long, val x: Float, val y: Float, val s: Float, val r: Float)

// Do keyframes ke beech ki value nikalta hai (linear)
fun evalKf(kfs: List<Kf>, t: Long, def: Kf): Kf {
    if (kfs.isEmpty()) return def
    if (t <= kfs.first().t) return kfs.first()
    if (t >= kfs.last().t) return kfs.last()
    val i = kfs.indexOfLast { it.t <= t }
    val a = kfs[i]
    val b = kfs[i + 1]
    val f = (t - a.t).toFloat() / (b.t - a.t).toFloat()
    return Kf(
        t,
        a.x + (b.x - a.x) * f,
        a.y + (b.y - a.y) * f,
        a.s + (b.s - a.s) * f,
        a.r + (b.r - a.r) * f
    )
}

fun fmt(ms: Long): String {
    val totalSec = ms / 1000
    val tenth = (ms % 1000) / 100
    return "%d:%02d.%d".format(totalSec / 60, totalSec % 60, tenth)
}

// Cache me bani video ko Gallery (Movies/MyEditor) me save karta hai
fun saveToGallery(context: Context, file: File): Boolean {
    return try {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "edit_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/MyEditor")
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: return false
        resolver.openOutputStream(uri)?.use { out ->
            file.inputStream().use { it.copyTo(out) }
        }
        true
    } catch (e: Exception) {
        false
    }
}

val textColors = listOf(Color.White, Color.Yellow, Color.Red, Color.Cyan, Color.Green)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen() {
    val context = LocalContext.current
    val density = LocalDensity.current

    var videoUri by remember { mutableStateOf<Uri?>(null) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var range by remember { mutableStateOf(0f..1f) }
    var posMs by remember { mutableLongStateOf(0L) }
    var exporting by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }

    var videoH by remember { mutableIntStateOf(0) }
    var videoRatio by remember { mutableFloatStateOf(16f / 9f) }
    var boxW by remember { mutableIntStateOf(0) }
    var boxH by remember { mutableIntStateOf(0) }

    // Text layer (abhi dikhne wali values)
    var textValue by remember { mutableStateOf("") }
    var tx by remember { mutableFloatStateOf(0.5f) }
    var ty by remember { mutableFloatStateOf(0.5f) }
    var tScale by remember { mutableFloatStateOf(1f) }
    var tRot by remember { mutableFloatStateOf(0f) }
    var tColor by remember { mutableStateOf(Color.White) }
    var showTextDialog by remember { mutableStateOf(false) }
    var textDraft by remember { mutableStateOf("") }

    // Keyframes
    var keyframes by remember { mutableStateOf(listOf<Kf>()) }

    fun upsertKf() {
        val t = posMs
        keyframes = (keyframes.filter { abs(it.t - t) > 50 } + Kf(t, tx, ty, tScale, tRot))
            .sortedBy { it.t }
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            videoUri = uri
            durationMs = 0L
            posMs = 0L
            keyframes = emptyList()
            status = ""
        }
    }

    val player = remember { ExoPlayer.Builder(context).build() }
    DisposableEffect(Unit) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY && durationMs == 0L) {
                    durationMs = player.duration
                    range = 0f..durationMs.toFloat()
                }
            }

            override fun onVideoSizeChanged(size: VideoSize) {
                if (size.width > 0 && size.height > 0) {
                    videoH = size.height
                    videoRatio = size.width * size.pixelWidthHeightRatio / size.height
                }
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    LaunchedEffect(videoUri) {
        videoUri?.let {
            player.setMediaItem(MediaItem.fromUri(it))
            player.prepare()
            player.playWhenReady = true
        }
    }

    // Har ~33ms: playhead update, trim end par pause, keyframe se text ki value set
    LaunchedEffect(Unit) {
        while (true) {
            delay(33)
            val p = player.currentPosition
            posMs = p
            if (player.isPlaying && p >= range.endInclusive.toLong()) {
                player.pause()
            }
            if (keyframes.isNotEmpty() && textValue.isNotEmpty()) {
                val k = evalKf(keyframes, p, Kf(p, tx, ty, tScale, tRot))
                tx = k.x; ty = k.y; tScale = k.s; tRot = k.r
            }
        }
    }

    fun startExport() {
        val uri = videoUri ?: return
        val startMs = range.start.toLong()
        val endMs = range.endInclusive.toLong()
        if (endMs - startMs < 500) {
            Toast.makeText(context, "Trim bahut chhota hai", Toast.LENGTH_SHORT).show()
            return
        }
        player.pause()
        exporting = true
        status = "Export ho raha hai..."

        val clip = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(startMs)
            .setEndPositionMs(endMs)
            .build()
        val mediaItem = MediaItem.Builder()
            .setUri(uri)
            .setClippingConfiguration(clip)
            .build()

        val videoEffects = mutableListOf<Effect>()
        if (textValue.isNotBlank() && videoH > 0) {
            val kfs = keyframes.toList()
            val base = Kf(0, tx, ty, tScale, tRot)
            // Sabse bada size ke hisaab se text banate hain, taaki bada hone par blur na ho
            val maxS = (kfs.maxOfOrNull { it.s } ?: tScale).coerceAtLeast(0.2f)
            val sizePx = (videoH * 0.06f * maxS).toInt().coerceAtLeast(8)
            val spannable = SpannableString(textValue)
            spannable.setSpan(
                ForegroundColorSpan(tColor.toArgb()), 0, textValue.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            spannable.setSpan(
                AbsoluteSizeSpan(sizePx, false), 0, textValue.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            val overlay = object : TextOverlay() {
                override fun getText(presentationTimeUs: Long): SpannableString = spannable

                override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
                    val t = startMs + presentationTimeUs / 1000
                    val k = evalKf(kfs, t, base)
                    val sc = k.s / maxS
                    return OverlaySettings.Builder()
                        .setBackgroundFrameAnchor(k.x * 2f - 1f, 1f - k.y * 2f)
                        .setScale(sc, sc)
                        .setRotationDegrees(-k.r)
                        .build()
                }
            }
            videoEffects.add(OverlayEffect(ImmutableList.of(overlay)))
        }

        val edited = EditedMediaItem.Builder(mediaItem)
            .setEffects(Effects(listOf<AudioProcessor>(), videoEffects))
            .build()
        val outFile = File(context.cacheDir, "export_${System.currentTimeMillis()}.mp4")

        val transformer = Transformer.Builder(context)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    thread {
                        val ok = saveToGallery(context, outFile)
                        outFile.delete()
                        status = if (ok) "Ho gaya! Gallery > Movies > MyEditor me dekho"
                        else "Gallery me save nahi hua"
                        exporting = false
                    }
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    status = "Error: ${exportException.message}"
                    exporting = false
                }
            })
            .build()
        transformer.start(edited, outFile.absolutePath)
    }

    if (showTextDialog) {
        AlertDialog(
            onDismissRequest = { showTextDialog = false },
            title = { Text("Text likhein") },
            text = {
                OutlinedTextField(
                    value = textDraft,
                    onValueChange = { textDraft = it },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    textValue = textDraft.trim()
                    showTextDialog = false
                }) { Text("OK") }
            },
            dismissButton = {
                TextButton(onClick = { showTextDialog = false }) { Text("Cancel") }
            }
        )
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .aspectRatio(videoRatio)
                    .onSizeChanged { boxW = it.width; boxH = it.height }
                    .pointerInput(textValue.isNotEmpty()) {
                        if (textValue.isNotEmpty()) {
                            detectTransformGestures { _, pan, zoom, rotation ->
                                if (boxW > 0 && boxH > 0) {
                                    tx = (tx + pan.x / boxW).coerceIn(0f, 1f)
                                    ty = (ty + pan.y / boxH).coerceIn(0f, 1f)
                                }
                                tScale = (tScale * zoom).coerceIn(0.2f, 8f)
                                tRot += rotation
                                // Animation on ho to har badlav apne aap keyframe ban jata hai
                                if (keyframes.isNotEmpty()) upsertKf()
                            }
                        }
                    }
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            this.player = player
                            useController = false
                        }
                    }
                )

                if (textValue.isNotEmpty() && boxH > 0) {
                    Text(
                        text = textValue,
                        color = tColor,
                        fontSize = with(density) { (boxH * 0.06f * tScale).toSp() },
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .layout { measurable, _ ->
                                val p = measurable.measure(Constraints())
                                layout(p.width, p.height) {
                                    p.placeRelative(
                                        (tx * boxW - p.width / 2f).toInt(),
                                        (ty * boxH - p.height / 2f).toInt()
                                    )
                                }
                            }
                            .graphicsLayer { rotationZ = tRot }
                    )
                }
            }
        }

        if (durationMs > 0L) {
            Spacer(Modifier.height(4.dp))
            Text("Time: ${fmt(posMs)} / ${fmt(durationMs)}   |   Keyframes: ${keyframes.size}")
            Slider(
                value = posMs.toFloat().coerceIn(0f, durationMs.toFloat()),
                onValueChange = {
                    posMs = it.toLong()
                    player.seekTo(it.toLong())
                },
                valueRange = 0f..durationMs.toFloat(),
                enabled = !exporting
            )
            // Keyframe ke nishaan (peele dot)
            Canvas(
                modifier = Modifier.fillMaxWidth().height(10.dp).padding(horizontal = 10.dp)
            ) {
                keyframes.forEach { k ->
                    drawCircle(
                        color = Color.Yellow,
                        radius = 4.dp.toPx(),
                        center = Offset(
                            size.width * (k.t.toFloat() / durationMs.toFloat()),
                            size.height / 2
                        )
                    )
                }
            }
            Text("Trim: ${fmt(range.start.toLong())}  to  ${fmt(range.endInclusive.toLong())}")
            RangeSlider(
                value = range,
                onValueChange = {
                    val startMoved = it.start != range.start
                    range = it
                    player.seekTo(if (startMoved) it.start.toLong() else it.endInclusive.toLong())
                },
                valueRange = 0f..durationMs.toFloat(),
                enabled = !exporting
            )
        }

        if (textValue.isNotEmpty() && keyframes.isEmpty()) {
            Text("Animation ke liye: Key + dabao, time aage le jao, text ko nayi jagah kheencho")
        }
        if (status.isNotEmpty()) {
            Text(status)
        }

        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                enabled = !exporting,
                onClick = {
                    picker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                    )
                }
            ) { Text("Video") }

            if (durationMs > 0L) {
                Button(
                    enabled = !exporting,
                    onClick = {
                        player.seekTo(range.start.toLong())
                        player.play()
                    }
                ) { Text("Preview") }

                Button(
                    enabled = !exporting,
                    onClick = {
                        textDraft = textValue
                        showTextDialog = true
                    }
                ) { Text(if (textValue.isEmpty()) "Text" else "Text badlo") }

                if (textValue.isNotEmpty()) {
                    Button(enabled = !exporting, onClick = {
                        player.pause()
                        upsertKf()
                    }) { Text("Key +") }

                    OutlinedButton(enabled = !exporting, onClick = {
                        val t = posMs
                        keyframes = keyframes.filter { abs(it.t - t) > 300 }
                    }) { Text("Key -") }

                    textColors.forEach { c ->
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(c)
                                .clickable { tColor = c }
                        )
                    }
                    OutlinedButton(onClick = {
                        textValue = ""
                        keyframes = emptyList()
                        tx = 0.5f; ty = 0.5f; tScale = 1f; tRot = 0f
                    }) { Text("Hatao") }
                }

                Button(enabled = !exporting, onClick = { startExport() }) {
                    Text("Export")
                }
            }
        }
    }
}

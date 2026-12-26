package dev.miccam.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import dev.miccam.CameraViewModel
import dev.miccam.Clip
import dev.miccam.Clips
import java.text.DateFormat
import java.util.Date

/** Plays back saved clips; swipe to move between them. The camera and mic are off while this is open. */
@OptIn(UnstableApi::class)
@Composable
fun Viewer(vm: CameraViewModel) {
    val clips by vm.clips.collectAsStateWithLifecycle()
    BackHandler { vm.closeViewer() }
    LaunchedEffect(clips.isEmpty()) { if (clips.isEmpty()) vm.closeViewer() }
    if (clips.isEmpty()) return

    val context = LocalContext.current
    val player = remember {
        ExoPlayer.Builder(context)
            // Take over from other apps' sound, and pause if the headphones disconnect.
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true).build()
    }
    DisposableEffect(Unit) { onDispose { player.release() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { player.pause() }

    val pager = rememberPagerState { clips.size }
    val current = clips.getOrNull(pager.settledPage)
    LaunchedEffect(current?.uri) {
        if (current == null || current.photo) { player.stop(); player.clearMediaItems(); return@LaunchedEffect }
        val uri = current.uri
        player.setMediaItem(MediaItem.fromUri(uri))
        player.prepare()
        player.play()
    }
    var confirmDelete by remember { mutableStateOf<Clip?>(null) }

    Column(Modifier.fillMaxSize().background(Color.Black).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.fillMaxWidth().padding(8.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Chip("Camera", false) { vm.closeViewer() }
            Column(Modifier.weight(1f)) {
                current?.let {
                    Text(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it.takenMs)), color = Color.White, fontSize = 14.sp, maxLines = 1)
                    Text("${pager.settledPage + 1} of ${clips.size} · ${"%.1f".format(it.bytes / 1e6)} MB", color = Dim, fontSize = 13.sp, maxLines = 1)
                }
            }
            Chip("Share", false, current != null) {
                current?.let {
                    player.pause()
                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(if (it.photo) "image/jpeg" else "video/mp4")
                        .putExtra(Intent.EXTRA_STREAM, it.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
                }
            }
            Chip("Delete", false, current != null) { player.pause(); confirmDelete = current }
        }
        HorizontalPager(pager, Modifier.fillMaxSize(), key = { clips.getOrNull(it)?.uri?.toString() ?: it }) { page ->
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                if (page == pager.settledPage && clips.getOrNull(page)?.photo == false) AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { PlayerView(it).apply {
                        this.player = player
                        setShowNextButton(false); setShowPreviousButton(false)
                        controllerShowTimeoutMs = 2500
                    } },
                    onRelease = { it.player = null },
                ) else clips.getOrNull(page)?.let { clip ->
                    rememberThumbnail(vm.clipStore, clip, if (clip.photo) 2048 else 1024)?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                }
            }
        }
    }

    confirmDelete?.let { clip ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(if (clip.photo) "Delete this photo?" else "Delete this clip?") },
            text = { Text("It is removed from the phone for good.") },
            confirmButton = { TextButton(onClick = { confirmDelete = null; player.stop(); vm.deleteClip(clip) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Keep") } },
        )
    }
}

@Composable
fun rememberThumbnail(store: Clips, clip: Clip?, px: Int): ImageBitmap? =
    produceState<ImageBitmap?>(null, clip?.uri) { value = clip?.let { store.thumbnail(it.uri, px)?.asImageBitmap() } }.value

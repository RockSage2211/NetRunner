package com.livechase.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.EmojiEvents
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.SentimentVeryDissatisfied
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import org.osmdroid.config.Configuration
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        val cfg = Configuration.getInstance()
        cfg.load(applicationContext, getSharedPreferences("osmdroid", MODE_PRIVATE))
        cfg.userAgentValue = packageName
        cfg.osmdroidBasePath = File(cacheDir, "osmdroid")
        cfg.osmdroidTileCache = File(cacheDir, "osmdroid/tiles")
        setContent { LiveChaseTheme { LiveChaseApp() } }
    }
}

private fun fmtTime(ms: Long): String {
    val s = ms / 1000
    return String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
}

@Composable
fun LiveChaseApp(vm: GameViewModel = viewModel()) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val snack = remember { SnackbarHostState() }
    val cs = MaterialTheme.colorScheme

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r[Manifest.permission.ACCESS_FINE_LOCATION] == true || r[Manifest.permission.ACCESS_COARSE_LOCATION] == true) vm.startLocation()
        else vm.onPermissionDenied()
    }
    LaunchedEffect(Unit) {
        val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (granted) vm.startLocation()
        else permLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }
    LaunchedEffect(Unit) { vm.messages.collect { snack.showSnackbar(it) } }

    val view = LocalView.current
    DisposableEffect(ui.phase) {
        view.keepScreenOn = ui.phase == Phase.COUNTDOWN || ui.phase == Phase.CHASE
        onDispose { }
    }

    Box(Modifier.fillMaxSize().background(cs.surface)) {
        MapLayer(ui, vm)

        if (ui.phase == Phase.COUNTDOWN) CountdownOverlay(ui.countdown)

        Hud(ui, Modifier.align(Alignment.TopStart))
        Fabs(ui, vm, Modifier.align(Alignment.TopEnd))

        Column(Modifier.align(Alignment.BottomCenter)) {
            SnackbarHost(snack, Modifier.padding(horizontal = 8.dp))
            BottomPanel(ui, vm)
        }

        val res = ui.result
        if (ui.showResult && res != null) ResultDialog(res, ui.bestKm, vm)
    }
}

// ------------------------------------------------------------------ map

@Composable
private fun MapLayer(ui: UiState, vm: GameViewModel) {
    val ctx = LocalContext.current
    val holder = remember { MapHolder(ctx, vm) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_RESUME -> holder.map.onResume()
                Lifecycle.Event.ON_PAUSE -> holder.map.onPause()
                else -> {}
            }
        }
        lifecycle.addObserver(obs)
        onDispose {
            lifecycle.removeObserver(obs)
            holder.map.onDetach()
        }
    }
    AndroidView(factory = { holder.map }, modifier = Modifier.fillMaxSize(), update = { holder.sync(ui) })
}

// ------------------------------------------------------------------ HUD

@Composable
private fun Hud(ui: UiState, modifier: Modifier) {
    val cs = MaterialTheme.colorScheme
    Column(
        modifier.statusBarsPadding().padding(start = 12.dp, top = 12.dp, end = 80.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Surface(shape = RoundedCornerShape(20.dp), color = cs.surfaceContainer, shadowElevation = 3.dp) {
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Stat(String.format(Locale.US, "%.2f", ui.distM / 1000), "km", Modifier.weight(1f))
                Stat(fmtTime(ui.elapsedMs), "time", Modifier.weight(1f))
                Stat(String.format(Locale.US, "%.1f", ui.speedKmh), "km/h", Modifier.weight(1f))
            }
        }
        AnimatedVisibility(ui.phase == Phase.CHASE) {
            val (bg, fg, dot) = when {
                ui.gapM < 15 -> Triple(cs.errorContainer, cs.onErrorContainer, cs.error)
                ui.gapM < 40 -> Triple(Color(0xFF5C3A00), Color(0xFFFFDDB8), Color(0xFFFFB86B))
                else -> Triple(cs.secondaryContainer, cs.onSecondaryContainer, cs.tertiary)
            }
            Surface(shape = RoundedCornerShape(12.dp), color = bg) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).background(dot, CircleShape))
                    Text("  Chaser ${ui.gapM} m behind", color = fg, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun Stat(value: String, label: String, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Medium)
        Text(label.uppercase(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Fabs(ui: UiState, vm: GameViewModel, modifier: Modifier) {
    Column(
        modifier.statusBarsPadding().padding(top = 12.dp, end = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val cs = MaterialTheme.colorScheme
        MapFab(
            Icons.Filled.Explore, "Follow",
            if (ui.follow) cs.primaryContainer else cs.surfaceContainerHigh,
            if (ui.follow) cs.onPrimaryContainer else cs.onSurface
        ) { vm.toggleFollow() }
        if (ui.phase == Phase.IDLE) {
            MapFab(
                if (ui.finish != null) Icons.Filled.Close else Icons.Filled.Flag, "Finish flag",
                if (ui.placingFlag) cs.tertiaryContainer else cs.surfaceContainerHigh,
                if (ui.placingFlag) cs.onTertiaryContainer else cs.onSurface
            ) { vm.toggleFlag() }
        }
        MapFab(Icons.Filled.MyLocation, "Centre on me", cs.surfaceContainerHigh, cs.onSurface) { vm.recenter() }
    }
}

@Composable
private fun MapFab(icon: ImageVector, desc: String, container: Color, content: Color, onClick: () -> Unit) {
    FloatingActionButton(
        onClick = onClick,
        modifier = Modifier.size(52.dp),
        shape = RoundedCornerShape(16.dp),
        containerColor = container,
        contentColor = content,
        elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 3.dp)
    ) { Icon(icon, contentDescription = desc) }
}

// ------------------------------------------------------------------ countdown

@Composable
private fun CountdownOverlay(n: Int) {
    val cs = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize().background(cs.surface.copy(alpha = 0.72f)), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("RUN! CHASER STARTS IN", style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant)
            Text("$n", fontSize = 128.sp, fontWeight = FontWeight.Light, color = cs.primary)
            Text("Keep moving to build your lead", color = cs.onSurfaceVariant)
        }
    }
}

// ------------------------------------------------------------------ bottom sheet

@Composable
private fun BottomPanel(ui: UiState, vm: GameViewModel) {
    val cs = MaterialTheme.colorScheme
    Surface(
        Modifier.fillMaxWidth(),
        color = cs.surfaceContainer,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        shadowElevation = 6.dp
    ) {
        Column(Modifier.navigationBarsPadding().padding(horizontal = 24.dp).padding(top = 12.dp, bottom = 20.dp)) {
            when (ui.phase) {
                Phase.IDLE -> IdleContent(ui, vm)
                Phase.COUNTDOWN, Phase.CHASE -> FilledTonalButton(
                    onClick = { vm.giveUp() },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(containerColor = cs.errorContainer, contentColor = cs.onErrorContainer)
                ) { Text("Give up", fontSize = 16.sp) }
                Phase.ENDED -> Button(
                    onClick = { vm.resetGame() },
                    modifier = Modifier.fillMaxWidth().height(56.dp)
                ) { Text("New game", fontSize = 16.sp) }
            }
        }
    }
}

@Composable
private fun ColumnScope.IdleContent(ui: UiState, vm: GameViewModel) {
    val cs = MaterialTheme.colorScheme
    Box(
        Modifier.align(Alignment.CenterHorizontally).size(width = 32.dp, height = 4.dp)
            .background(cs.outline.copy(alpha = 0.6f), RoundedCornerShape(2.dp))
    )
    Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Live Chase", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
        Surface(shape = RoundedCornerShape(8.dp), color = cs.surfaceContainerHigh) {
            Text(
                ui.gpsText, style = MaterialTheme.typography.labelLarge,
                color = if (ui.hasFix) cs.tertiary else cs.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
    }
    LabeledSlider("Head start", "${ui.delay} s", ui.delay.toFloat(), 1f..60f) { vm.setDelay(it.roundToInt()) }
    LabeledSlider("Chaser minimum speed", "${ui.minSpeed} km/h", ui.minSpeed.toFloat(), 0f..30f) { vm.setMinSpeed(it.roundToInt()) }
    Text(
        if (ui.bestKm > 0) "Best run: ${String.format(Locale.US, "%.2f", ui.bestKm)} km"
        else "Run away from your own ghost. Add a finish flag to race to a goal.",
        style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
        textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
    )
    Button(
        onClick = { vm.startRun() }, enabled = ui.hasFix,
        modifier = Modifier.fillMaxWidth().padding(top = 14.dp).height(56.dp)
    ) { Text(if (ui.hasFix) "Start run" else "Waiting for GPS…", fontSize = 16.sp) }
    Text(
        "Map © Esri", style = MaterialTheme.typography.labelSmall, color = cs.outline,
        textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
    )
}

@Composable
private fun LabeledSlider(label: String, value: String, v: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        Text(label, color = cs.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, color = cs.primary, fontWeight = FontWeight.Medium)
    }
    Slider(value = v, onValueChange = onChange, valueRange = range)
}

// ------------------------------------------------------------------ result dialog

@Composable
private fun ResultDialog(r: RunResult, best: Double, vm: GameViewModel) {
    val cs = MaterialTheme.colorScheme
    val (icon, tint, title, msg) = when (r.outcome) {
        Outcome.WIN -> Quad(Icons.Filled.EmojiEvents, cs.tertiary, "You win!", "You reached the finish line.")
        Outcome.LOSE -> Quad(Icons.Filled.SentimentVeryDissatisfied, cs.error, "Caught!", "The chaser got you.")
        Outcome.QUIT -> Quad(Icons.Filled.Flag, cs.primary, "You gave up", "Run ended early.")
    }
    AlertDialog(
        onDismissRequest = { vm.dismissResult() },
        icon = { Icon(icon, null, tint = tint, modifier = Modifier.size(36.dp)) },
        title = { Text(title, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) },
        text = {
            Column {
                Text(msg, color = cs.onSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Tile(String.format(Locale.US, "%.2f", r.km), "km", Modifier.weight(1f))
                    Tile(fmtTime(r.timeMs), "time", Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Tile(String.format(Locale.US, "%.1f", r.avgKmh), "avg km/h", Modifier.weight(1f))
                    Tile(String.format(Locale.US, "%.2f", best), "best km", Modifier.weight(1f))
                }
                if (r.newBest) Text(
                    "New personal best!", color = Color(0xFFFFB86B), fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
                )
            }
        },
        confirmButton = { TextButton(onClick = { vm.resetGame() }) { Text("Retry") } },
        dismissButton = { TextButton(onClick = { vm.viewRun() }) { Text("View run") } }
    )
}

private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

@Composable
private fun Tile(value: String, label: String, modifier: Modifier) {
    Surface(modifier, shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Medium)
            Text(label.uppercase(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

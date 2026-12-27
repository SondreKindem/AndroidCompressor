package dev.compressor

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.compressor.ui.AddScreen
import dev.compressor.ui.CompareScreen
import dev.compressor.ui.Comparison
import dev.compressor.ui.DuplicatesScreen
import dev.compressor.ui.QueueScreen
import dev.compressor.ui.SamplesScreen
import dev.compressor.ui.SettingsScreen
import dev.compressor.ui.VideoSettingsScreen
import dev.compressor.ui.VideoTestScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as App
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = when {
                Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(this)
                Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(this)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colors) { Surface(Modifier.fillMaxSize()) { Root(app) } }
        }
    }
}

private enum class Tab { QUEUE, TRY, DUPLICATES, SETTINGS }

@Composable
private fun Root(app: App) {
    var allowed by rememberSaveable { mutableStateOf(Environment.isExternalStorageManager()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { allowed = Environment.isExternalStorageManager() }
    if (!allowed) return AccessScreen()

    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    var tab by rememberSaveable { mutableStateOf(Tab.QUEUE) }
    var mode by rememberSaveable { mutableStateOf(Mode.IMAGES) }
    var videoMatch by rememberSaveable { mutableStateOf(VideoMatch.CONTENT) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var comparing by remember { mutableStateOf<Comparison?>(null) }
    val space = app.workspace(mode)

    if (adding) {
        if (tab == Tab.DUPLICATES) AddScreen(
            app, mode, space.duplicateExtensions, space.duplicateScan, "Search",
            onPick = { files, options -> space.duplicates.start(files, options, videoMatch) }, onClose = { adding = false },
        ) else AddScreen(
            app, mode, space.extensions, space.scan, "Add", onPick = space.scanner::add, onClose = { adding = false },
        )
        return
    }
    comparing?.let {
        CompareScreen(app, it, onClose = { comparing = null })
        return
    }
    BackHandler(tab != Tab.QUEUE) { tab = Tab.QUEUE }
    Scaffold(
        topBar = {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Mode.entries.forEachIndexed { i, m ->
                    SegmentedButton(mode == m, { mode = m }, SegmentedButtonDefaults.itemShape(i, Mode.entries.size)) {
                        Text(if (m == Mode.IMAGES) "Images" else "Videos")
                    }
                }
            }
        },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t,
                        onClick = { tab = t },
                        label = {
                            Text(
                                when (t) {
                                    Tab.QUEUE -> "Queue"
                                    Tab.TRY -> if (mode == Mode.IMAGES) "Samples" else "Test"
                                    Tab.DUPLICATES -> "Duplicates"
                                    Tab.SETTINGS -> "Settings"
                                }
                            )
                        },
                        icon = {
                            if (t == Tab.DUPLICATES) Icon(painterResource(R.drawable.ic_duplicates), contentDescription = null)
                            else Icon(
                                when (t) {
                                    Tab.QUEUE -> Icons.AutoMirrored.Filled.List
                                    Tab.TRY -> Icons.Default.Search
                                    else -> Icons.Default.Settings
                                },
                                contentDescription = null,
                            )
                        },
                    )
                }
            }
        },
    ) { padding ->
        val modifier = Modifier.padding(padding)
        // Keyed so that no screen carries its selections over to the other mode.
        key(mode) {
            when (tab) {
                Tab.QUEUE -> QueueScreen(app, space, onAdd = { adding = true }, modifier)
                Tab.TRY -> if (mode == Mode.IMAGES) SamplesScreen(app, { comparing = it }, modifier) else VideoTestScreen(app, { comparing = it }, modifier)
                Tab.DUPLICATES -> DuplicatesScreen(app, space, videoMatch, { videoMatch = it }, onChoose = { adding = true }, modifier)
                Tab.SETTINGS -> if (mode == Mode.IMAGES) SettingsScreen(app, modifier) else VideoSettingsScreen(app, modifier)
            }
        }
    }
}

@Composable
private fun AccessScreen() {
    val context = LocalContext.current
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        Alignment.CenterHorizontally,
    ) {
        Text("File access needed", style = MaterialTheme.typography.headlineSmall)
        Text("Compressor needs access to all files to scan whole folders quickly and to replace originals. Nothing leaves your device.")
        Button(onClick = {
            context.startActivity(
                Intent(ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.fromParts("package", context.packageName, null))
            )
        }) { Text("Open settings") }
    }
}

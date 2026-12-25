package com.kaleab.downloader

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kaleab.downloader.core.CONCURRENCY_CHOICES
import com.kaleab.downloader.core.DownloadItem
import com.kaleab.downloader.core.Status

/** Freely available test files. */
private val SAMPLES = listOf(
    "PDF (small)" to "https://www.w3.org/WAI/ER/tests/xhtml/testfiles/resources/pdf/dummy.pdf",
    "10 Mb test file" to "https://proof.ovh.net/files/10Mb.dat",
    "100 Mb test file" to "https://proof.ovh.net/files/100Mb.dat",
    "MP4 (CC BY)" to "https://download.blender.org/peach/bigbuckbunny_movies/BigBuckBunny_320x180.mp4",
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { MaterialTheme { DownloaderScreen() } }
    }
}

@Composable
private fun DownloaderScreen(model: MainViewModel = viewModel()) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    NotificationPermission()

    Scaffold { insets ->
        Column(Modifier.padding(insets).fillMaxSize()) {
            TabRow(selectedTabIndex = tab) {
                Tab(tab == 0, onClick = { tab = 0 }, text = { Text("Downloads") })
                Tab(tab == 1, onClick = { tab = 1 }, text = { Text("Metrics") })
            }
            if (tab == 0) Downloads(model) else Metrics(model)
        }
    }
}

@Composable
private fun NotificationPermission() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED) {
            launcher.launch(permission)
        }
    }
}

@Composable
private fun Downloads(model: MainViewModel) {
    val items by model.items.collectAsStateWithLifecycle()
    val concurrency by model.concurrency.collectAsStateWithLifecycle()
    var url by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf<String?>(null) }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            OutlinedTextField(
                value = url,
                onValueChange = { url = it; error = null },
                label = { Text("Direct file link") },
                singleLine = true,
                isError = error != null,
                supportingText = error?.let { { Text(it) } },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            Button(onClick = {
                error = model.add(url)
                if (error == null) url = ""
            }) { Text("Download") }
            Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                SAMPLES.forEach { (label, link) ->
                    AssistChip(onClick = { url = link; error = null }, label = { Text(label) })
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Parallel:")
                CONCURRENCY_CHOICES.forEach { n ->
                    FilterChip(n == concurrency, onClick = { model.setConcurrency(n) }, label = { Text("$n") })
                }
            }
        }
        items(items, key = { it.id }) { DownloadRow(it, model) }
    }
}

@Composable
private fun DownloadRow(item: DownloadItem, model: MainViewModel) {
    val context = LocalContext.current
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(item.fileName, style = MaterialTheme.typography.titleSmall)
            val size = if (item.total > 0) " of ${Formatter.formatFileSize(context, item.total)}" else ""
            Text("${item.status.name.lowercase()} · ${Formatter.formatFileSize(context, item.downloaded)}$size")
            item.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            val modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
            if (item.total > 0) {
                LinearProgressIndicator(progress = { item.downloaded.toFloat() / item.total }, modifier = modifier)
            } else if (item.status == Status.RUNNING) {
                LinearProgressIndicator(modifier)
            }
            Row {
                when (item.status) {
                    Status.QUEUED, Status.RUNNING -> TextButton({ model.pause(item) }) { Text("Pause") }
                    Status.PAUSED -> TextButton({ model.resume(item) }) { Text("Resume") }
                    Status.FAILED -> TextButton({ model.resume(item) }) { Text("Retry") }
                    Status.COMPLETED -> {
                        TextButton({ openFile(context, model.fileFor(item)) }) { Text("Open") }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            TextButton({ model.export(item) }) { Text("Save to Downloads") }
                        }
                    }
                }
                TextButton({ model.remove(item) }) {
                    Text(if (item.status == Status.COMPLETED) "Delete" else "Cancel")
                }
            }
        }
    }
}

@Composable
private fun Metrics(model: MainViewModel) {
    val metrics by model.metrics.collectAsStateWithLifecycle()
    val items by model.items.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // Reload whenever a download changes state.
    LaunchedEffect(items.map { it.status }) { model.refreshMetrics() }

    Column(Modifier.padding(horizontal = 16.dp)) {
        Row {
            TextButton({
                val send = Intent(Intent.ACTION_SEND)
                    .setType("text/csv")
                    .putExtra(Intent.EXTRA_TEXT, model.metricsCsv())
                context.startActivity(Intent.createChooser(send, "Share metrics"))
            }) { Text("Share CSV") }
            TextButton({ model.clearMetrics() }) { Text("Clear") }
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(metrics) { m ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text("${m.fileName} · ${m.outcome}", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "${"%.1f".format(m.elapsedMs / 1000.0)} s · " +
                                "${Formatter.formatFileSize(context, m.bytesTransferred)} · " +
                                "${Formatter.formatFileSize(context, m.bytesPerSecond)}/s"
                        )
                        Text(
                            "retries ${m.retries} · parallel ${m.concurrency} · " +
                                "resumed from ${Formatter.formatFileSize(context, m.resumedFrom)}"
                        )
                        if (m.failureReason.isNotBlank()) Text(m.failureReason, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

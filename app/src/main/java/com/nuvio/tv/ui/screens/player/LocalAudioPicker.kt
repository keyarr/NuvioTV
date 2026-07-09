package com.nuvio.tv.ui.screens.player

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import com.nuvio.tv.R
import com.nuvio.tv.ui.screens.detail.requestFocusAfterFrames
import java.util.concurrent.TimeUnit

data class LocalAudioFile(
    val uri: android.net.Uri,
    val name: String,
    val durationMs: Long
)

// Extensions that MediaStore Files can hold but that the AUDIO table usually
// does NOT classify as audio/* (e.g. .ac3, .dts, .eac3, .truehd, .dtshd).
private val AUDIO_EXTENSIONS = listOf(
    "mp3", "m4a", "aac", "ogg", "oga", "wav", "flac", "wma", "amr",
    "opus", "ac3", "eac3", "dts", "dtshd", "truehd", "mp2", "mpa", "mka"
)

private fun requiredPermission(): String? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_AUDIO
    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        Manifest.permission.READ_EXTERNAL_STORAGE
    } else {
        null
    }

private fun hasAudioPermission(context: Context): Boolean {
    val perm = requiredPermission() ?: return true
    val granted = context.checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED
    return granted
}

fun queryLocalAudioFiles(context: Context): List<LocalAudioFile> {
    val fromStore = mutableListOf<LocalAudioFile>()
    val resolver = context.contentResolver
    val uri = MediaStore.Files.getContentUri("external")
    val proj = arrayOf(
        MediaStore.Files.FileColumns._ID,
        MediaStore.Files.FileColumns.DISPLAY_NAME,
        MediaStore.Files.FileColumns.DURATION,
        MediaStore.Files.FileColumns.DATA
    )
    val likeClauses = AUDIO_EXTENSIONS.joinToString(" OR ") { "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ? ESCAPE '\\'" }
    val selection = "($likeClauses) AND ${MediaStore.Files.FileColumns.SIZE} > ?"
    val selectionArgs = AUDIO_EXTENSIONS.map { "%.$it" }.toMutableList().apply { add("0") }.toTypedArray()
    val sortOrder = "${MediaStore.Files.FileColumns.DISPLAY_NAME} ASC"
    try {
        resolver.query(uri, proj, selection, selectionArgs, sortOrder)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val durCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DURATION)
            val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATA)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val name = cursor.getString(nameCol) ?: "audio_$id"
                val data = cursor.getString(dataCol)
                // Use a direct file:// URI so ExoPlayer can read it without a
                // persistable (SAF) grant. Skip entries with no resolvable path.
                val fileUri = if (!data.isNullOrBlank()) {
                    runCatching { android.net.Uri.fromFile(java.io.File(data)) }.getOrNull()
                } else {
                    null
                }
                if (fileUri != null) {
                    fromStore.add(
                        LocalAudioFile(
                            uri = fileUri,
                            name = name,
                            durationMs = cursor.getLong(durCol)
                        )
                    )
                } else {
                    LocalAudioLogFile.log(context, "MediaStore entry skipped (no file path) id=$id name=$name")
                }
            }
        }
    } catch (e: Exception) {
        LocalAudioLogFile.log(context, "MediaStore query failed error=${e.message}")
    }

    // MediaStore often does NOT index non-media audio like .ac3/.dts.
    // Fallback: walk well-known external directories directly from the filesystem.
    val fromFiles = walkFileSystemAudio(context)

    val merged = (fromStore + fromFiles).distinctBy { it.uri.toString() }
        .sortedBy { it.name.lowercase() }
    LocalAudioLogFile.log(
        context,
        "local audio scan store=${fromStore.size} fs=${fromFiles.size} merged=${merged.size}"
    )
    return merged
}

private fun walkFileSystemAudio(context: Context): List<LocalAudioFile> {
    val out = mutableListOf<LocalAudioFile>()
    val extSet = AUDIO_EXTENSIONS.toSet()
    val roots = buildList {
        runCatching { add(android.os.Environment.getExternalStorageDirectory()) }
        runCatching {
            add(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS))
        }
        runCatching {
            add(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MUSIC))
        }
        runCatching {
            add(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MOVIES))
        }
    }
    val seen = mutableSetOf<String>()
    for (root in roots) {
        if (root == null || !root.exists() || !root.canRead()) continue
        walkDir(root, extSet, seen, out, depth = 0, maxDepth = 4)
    }
    return out
}

private fun walkDir(
    dir: java.io.File,
    extSet: Set<String>,
    seen: MutableSet<String>,
    out: MutableList<LocalAudioFile>,
    depth: Int,
    maxDepth: Int
) {
    if (depth > maxDepth) return
    if (out.size > 500) return
    val entries = runCatching { dir.listFiles() }.getOrNull() ?: return
    for (f in entries) {
        if (!f.canRead()) continue
        if (f.isDirectory) {
            walkDir(f, extSet, seen, out, depth + 1, maxDepth)
        } else {
            val name = f.name.lowercase()
            val ext = name.substringAfterLast('.', "")
            if (ext in extSet && f.length() > 0) {
                val path = f.absolutePath
                if (seen.add(path)) {
                    out.add(
                        LocalAudioFile(
                            uri = android.net.Uri.fromFile(f),
                            name = f.name,
                            durationMs = 0L
                        )
                    )
                }
            }
        }
    }
}

private fun formatDuration(ms: Long): String {
    if (ms <= 0) return ""
    val totalSec = ms / 1000
    val h = TimeUnit.SECONDS.toHours(totalSec)
    val m = TimeUnit.SECONDS.toMinutes(totalSec) % 60
    val s = totalSec % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
    else String.format("%d:%02d", m, s)
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun LocalAudioPickerScreen(
    context: Context,
    onPicked: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val files = remember { mutableStateOf<List<LocalAudioFile>?>(null) }
    val permissionDenied = remember { mutableStateOf(false) }
    // focusRequester for the first focusable in the picker. We anchor it to
    // the first list item when the list is populated, otherwise to Cancel.
    val firstItemFocusRequester = remember { FocusRequester() }
    val cancelFocusRequester = remember { FocusRequester() }

    fun load() {
        if (!hasAudioPermission(context)) {
            permissionDenied.value = true
            files.value = emptyList()
            return
        }
        permissionDenied.value = false
        runCatching { files.value = queryLocalAudioFiles(context) }
            .onFailure { e ->
                LocalAudioLogFile.log(context, "local audio query failed error=${e.message}")
                files.value = emptyList()
            }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) load() else permissionDenied.value = true
    }

    LaunchedEffect(Unit) {
        val perm = requiredPermission()
        if (perm != null && !hasAudioPermission(context)) {
            permissionLauncher.launch(perm)
        } else {
            load()
        }
    }

    // Focus must target a composable that is ALWAYS composed on the first
    // frame (the Cancel Button), otherwise the focusRequester isn't yet
    // attached and D-pad focus falls through to the underlying audio overlay.
    // Once the list is populated, focus is redirected to its first item so
    // the user can browse local audio files instead of landing on Cancel.
    LaunchedEffect(permissionDenied.value, files.value) {
        if (!permissionDenied.value && !files.value.isNullOrEmpty()) {
            firstItemFocusRequester.requestFocusAfterFrames(frames = 2)
        } else {
            cancelFocusRequester.requestFocusAfterFrames(frames = 3)
        }
    }

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.7f)
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = stringResource(R.string.player_local_audio_picker_title),
                style = MaterialTheme.typography.titleLarge,
                color = Color.White,
                modifier = Modifier.padding(bottom = 16.dp)
            )

            when {
                permissionDenied.value -> {
                    Text(
                        text = stringResource(R.string.player_local_audio_permission_required),
                        color = Color.White.copy(alpha = 0.8f),
                        modifier = Modifier.padding(vertical = 24.dp)
                    )
                }
                files.value.isNullOrEmpty() -> {
                    Text(
                        text = stringResource(R.string.player_local_audio_picker_empty),
                        style = MaterialTheme.typography.bodyLarge,
                        color = Color.White.copy(alpha = 0.7f),
                        modifier = Modifier.padding(vertical = 32.dp)
                    )
                }
                else -> {
                    val list = files.value!!
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        itemsIndexed(list, key = { i, _ -> i }) { index, file ->
                            val isFirst = index == 0
                            val isLast = index == list.lastIndex
                            Card(
                                onClick = { onPicked(file.uri.toString()) },
                                modifier = Modifier
                                    .then(
                                        if (isFirst) Modifier.focusRequester(firstItemFocusRequester)
                                        else Modifier
                                    )
                                    .focusProperties {
                                        if (isFirst) up = FocusRequester.Cancel
                                        if (isLast) down = cancelFocusRequester
                                        left = FocusRequester.Cancel
                                        right = FocusRequester.Cancel
                                    },
                                colors = CardDefaults.colors(
                                    containerColor = Color.White.copy(alpha = 0.08f),
                                    focusedContainerColor = MaterialTheme.colorScheme.primary
                                )
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 10.dp)
                                ) {
                                    Text(
                                        text = file.name,
                                        color = Color.White,
                                        fontSize = 16.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val dur = formatDuration(file.durationMs)
                                    if (dur.isNotEmpty()) {
                                        Text(
                                            text = dur,
                                            color = Color.White.copy(alpha = 0.6f),
                                            fontSize = 13.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Button(
                onClick = onDismiss,
                modifier = Modifier
                    .padding(top = 16.dp)
                    .focusRequester(cancelFocusRequester)
                    .focusProperties {
                        up = firstItemFocusRequester
                        down = FocusRequester.Cancel
                        left = FocusRequester.Cancel
                        right = FocusRequester.Cancel
                    },
                colors = ButtonDefaults.colors(
                    containerColor = Color.White.copy(alpha = 0.12f)
                )
            ) {
                Text(text = stringResource(R.string.player_local_audio_picker_cancel))
            }
        }
    }
}

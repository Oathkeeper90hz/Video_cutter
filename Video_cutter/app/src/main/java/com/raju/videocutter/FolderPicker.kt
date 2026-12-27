package com.raju.videocutter

import android.os.Environment
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun FolderPickerDialog(
    title: String,
    initialPath: String,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val roots = remember {
        context.getExternalFilesDirs(null)
            .filterNotNull()
            .map { File(it.path.substringBefore("/Android/")) }
            .distinctBy { it.absolutePath }
    }
    val defaultRoot = roots.firstOrNull() ?: Environment.getExternalStorageDirectory()

    var currentDir by remember {
        val candidate = File(initialPath)
        mutableStateOf(if (candidate.isDirectory) candidate else defaultRoot)
    }
    var children by remember { mutableStateOf(emptyList<File>()) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var creatingFolder by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }

    LaunchedEffect(currentDir, refreshTick) {
        val list = withContext(Dispatchers.IO) {
            if (!currentDir.isDirectory) null
            else currentDir.listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") }
                ?.sortedBy { it.name.lowercase() }
                .orEmpty()
        }
        if (list == null) {
            currentDir = defaultRoot
        } else {
            children = list
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(
                    currentDir.absolutePath,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        roots.forEachIndexed { idx, vol ->
                            val label = when {
                                idx == 0 -> "Internal"
                                roots.size == 2 -> "SD Card"
                                else -> "SD $idx"
                            }
                            TextButton(
                                onClick = { currentDir = vol },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(label)
                            }
                        }
                    }
                    TextButton(
                        onClick = { creatingFolder = !creatingFolder },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text("+ New")
                    }
                }

                if (creatingFolder) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedTextField(
                            value = newFolderName,
                            onValueChange = { newFolderName = it },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            placeholder = { Text("Folder name") }
                        )
                        Button(
                            onClick = {
                                val clean = newFolderName.trim()
                                if (clean.isNotEmpty()) {
                                    val target = File(currentDir, clean)
                                    if (target.mkdirs() || target.isDirectory) {
                                        currentDir = target
                                        newFolderName = ""
                                        creatingFolder = false
                                        refreshTick++
                                    }
                                }
                            }
                        ) { Text("Add") }
                    }
                }

                HorizontalDivider()

                LazyColumn(modifier = Modifier.height(290.dp)) {
                    if (roots.none { it.absolutePath == currentDir.absolutePath }) {
                        item {
                            Text(
                                ".. (Up one folder)",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { currentDir = currentDir.parentFile ?: defaultRoot }
                                    .padding(vertical = 12.dp, horizontal = 8.dp),
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                    if (children.isEmpty()) {
                        item {
                            Text(
                                "No subfolders here",
                                modifier = Modifier.padding(12.dp),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    } else {
                        items(children, key = { it.absolutePath }) { child ->
                            Text(
                                child.name,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { currentDir = child }
                                    .padding(vertical = 11.dp, horizontal = 8.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onPick(currentDir.absolutePath) }) {
                Text("Use This Folder")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

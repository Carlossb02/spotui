package com.music.spotui.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.music.spotui.sync.GoogleDeviceSync
import com.music.spotui.sync.SharedSongLinks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DriveSongLinksScreen(navController: NavController) {
    val account by GoogleDeviceSync.status.collectAsState()
    val view by SharedSongLinks.view.collectAsState()
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val owner = account.uid
    var search by remember(owner) { mutableStateOf("") }
    var selected by remember(owner) { mutableStateOf(emptySet<String>()) }
    var editing by remember(owner) { mutableStateOf<String?>(null) }
    var link by remember(owner) { mutableStateOf("") }
    var deleting by remember(owner) { mutableStateOf<Set<String>?>(null) }
    var confirmClear by remember(owner) { mutableStateOf(false) }
    var localError by remember(owner) { mutableStateOf<String?>(null) }
    var saving by remember(owner) { mutableStateOf(false) }

    val links = remember(view.links, view.owner, owner) {
        if (owner.isBlank() || view.owner != owner) emptyMap()
        else view.links.filterValues { it.videoId != null }
    }
    val rows = remember(links, search) {
        val term = search.trim()
        links.entries.filter { (_, row) ->
            term.isEmpty() || row.title.contains(term, true) || row.artist.contains(term, true) ||
                row.youtubeUrl?.contains(term, true) == true
        }.sortedWith(compareBy({ it.value.title.lowercase() }, { it.value.artist.lowercase() }, { it.key }))
    }
    LaunchedEffect(owner) { if (owner.isNotBlank()) SharedSongLinks.requestSync() }
    LaunchedEffect(links.keys) { selected = selected.intersect(links.keys) }

    fun save(action: suspend () -> Unit) {
        if (saving || owner.isBlank()) return
        scope.launch {
            saving = true
            localError = null
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                localError = "No se pudo guardar el cambio."
            } finally {
                saving = false
            }
        }
    }

    val green = Color(0xFF1ED760)
    val muted = Color(0xFFB3B3B3)
    val surface = Color(0xFF121212)
    val manual = remember(links) { links.values.count { it.manual } }
    Scaffold(containerColor = surface, contentColor = Color.White, topBar = {
        TopAppBar(colors = TopAppBarDefaults.topAppBarColors(containerColor = surface, titleContentColor = Color.White, navigationIconContentColor = Color.White), title = { Text("Enlaces guardados", fontWeight = FontWeight.Bold, fontSize = 19.sp) }, navigationIcon = {
            IconButton(onClick = { navController.popBackStack() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Volver")
            }
        }, actions = {
            TextButton(onClick = SharedSongLinks::requestSync, enabled = owner.isNotBlank() && !view.syncing) {
                Icon(Icons.Default.Sync, "Sincronizar", tint = green)
            }
        })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
            if (view.syncing) LinearProgressIndicator(Modifier.fillMaxWidth())
            (localError ?: view.error?.takeIf { view.owner == owner })?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 8.dp))
            }
            if (owner.isBlank()) {
                Text("Vincula tu cuenta de Google para gestionar los enlaces.")
                return@Column
            }
            Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)
                .background(Color(0xFF20352C), RoundedCornerShape(18.dp)).padding(18.dp)) {
                Text("Google Drive", color = green, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Text(links.size.toString() + if (links.size == 1) " enlace" else " enlaces",
                    fontSize = 28.sp, fontWeight = FontWeight.Black)
                Text(if (view.syncing) "Sincronizando…" else
                    (links.size - manual).toString() + " automáticos  ·  " + manual + " manuales", color = muted)
            }
            OutlinedTextField(
                leadingIcon = { Icon(Icons.Default.Search, null, tint = muted) },
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = green, unfocusedBorderColor = Color(0xFF333333),
                    focusedTextColor = Color.White, unfocusedTextColor = Color.White, unfocusedLabelColor = muted, focusedLabelColor = green),
                value = search, onValueChange = { search = it }, singleLine = true,
                label = { Text("Buscar canción, artista o enlace") }, modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = {
                    selected = if (rows.isNotEmpty() && rows.all { it.key in selected }) emptySet()
                    else rows.mapTo(mutableSetOf()) { it.key }
                }, enabled = rows.isNotEmpty() && !saving) {
                    Text(if (rows.isNotEmpty() && rows.all { it.key in selected }) "Deseleccionar" else "Seleccionar visibles")
                }
                if (selected.isNotEmpty()) {
                    TextButton(onClick = { deleting = selected }, enabled = !saving) {
                        Text("Eliminar (" + selected.size + ")")
                    }
                } else {
                    TextButton(onClick = { confirmClear = true }, enabled = !saving && (links.isNotEmpty() || account.authorized)) {
                        Text("Borrar todo", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            if (rows.isEmpty()) Text(if (links.isEmpty()) "Todavía no hay enlaces guardados." else "Sin resultados.")
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 160.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(rows, key = { it.key }) { (key, row) ->
                    Row(Modifier.fillMaxWidth().background(if (key in selected) Color(0xFF19372A) else Color(0xFF1E1E1E),
                        RoundedCornerShape(14.dp)).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(colors = CheckboxDefaults.colors(checkedColor = green, uncheckedColor = muted), checked = key in selected, onCheckedChange = {
                            selected = if (it) selected + key else selected - key
                        })
                        Column(Modifier.weight(1f)) {
                            Text(row.title.ifBlank { "Canción" }, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(row.artist, color = muted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val seconds = row.durationMs / 1000
                            val length = if (seconds > 0) "%d:%02d  ·  ".format(seconds / 60, seconds % 60) else ""

                            row.youtubeUrl?.let { url ->
                                Text(length + (if (row.manual) "Manual" else "Automático"), color = muted, fontSize = 12.sp)
                                Text("youtu.be/" + row.videoId + " ↗", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                                    color = green,
                                    modifier = Modifier.clickable {
                                        runCatching { uriHandler.openUri(url) }.onFailure { localError = "No se pudo abrir el enlace." }
                                    })
                            }
                        }
                        IconButton(onClick = {
                            link = row.youtubeUrl.orEmpty()
                            editing = key
                        }, enabled = !saving) { Icon(Icons.Default.Edit, "Editar", tint = muted, modifier = Modifier.size(20.dp)) }
                        IconButton(onClick = { deleting = setOf(key) }, enabled = !saving) { Icon(Icons.Default.DeleteOutline, "Eliminar", tint = muted, modifier = Modifier.size(21.dp)) }
                    }
                }
            }
        }
    }

    editing?.let { key ->
        val videoId = remember(link) { SharedSongLinks.videoId(link) }
        AlertDialog(
            onDismissRequest = { editing = null }, title = { Text("Editar enlace") },
            text = {
                OutlinedTextField(value = link, onValueChange = { link = it },
                    label = { Text("Enlace de YouTube") }, singleLine = true)
            },
            confirmButton = {
                TextButton(enabled = videoId != null && !saving, onClick = {
                    val id = videoId ?: return@TextButton
                    save { SharedSongLinks.edit(owner, key, id); editing = null }
                }) { Text("Guardar") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Cancelar") } },
        )
    }

    val targets = deleting
    if (targets != null || confirmClear) {
        AlertDialog(
            onDismissRequest = { deleting = null; confirmClear = false },
            title = { Text(if (confirmClear) "¿Borrar la base de enlaces?" else "¿Eliminar los enlaces seleccionados?") },
            text = { Text("El borrado se sincronizará con los dispositivos de esta cuenta.") },
            confirmButton = {
                TextButton(enabled = !saving, onClick = {
                    save {
                        if (confirmClear) SharedSongLinks.clear(owner)
                        else SharedSongLinks.remove(owner, targets.orEmpty())
                        deleting = null
                        confirmClear = false
                        selected = emptySet()
                    }
                }) { Text("Eliminar", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleting = null; confirmClear = false }) { Text("Cancelar") } },
        )
    }
}

package com.music.spotui.ui.screens

import com.music.spotui.sync.GoogleDeviceSync
import com.music.spotui.sync.SyncOptions
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavController
import com.bumptech.glide.integration.compose.ExperimentalGlideComposeApi
import com.bumptech.glide.integration.compose.GlideImage
import com.bumptech.glide.integration.compose.placeholder
import com.music.spotui.R
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.preferences.*
import com.music.spotui.di.SongPlayer
import com.music.spotui.ui.components.AppSearchBar
import com.music.spotui.ui.components.SongOptionsSheet
import com.music.spotui.ui.navigation.artistRoute
import com.music.spotui.ui.viewmodel.PlayerViewModel
import com.music.spotui.util.uiLocalized
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

private enum class RecapPeriod(val label: String) { MONTH("Mes"), YEAR("Año"), ALL("Todo") }
private enum class HistoryTab(val label: String) { OVERVIEW("Resumen"), DAILY("Por día"), LOG("Historial") }
private data class RecapData(val history: List<HistoryEntry> = emptyList(), val months: List<java.time.YearMonth> = emptyList()) {
    val stats = ListeningHistoryStats(history)
}

private val SpotifyGreen = Color(0xFF1ED760)
private val MutedText = Color(0xFFB3B3B3)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(navController: NavController) {
    val context = LocalContext.current
    val playerViewModel: PlayerViewModel = hiltViewModel()
    val scope = rememberCoroutineScope()
    val revision by listeningHistoryVersion.collectAsState()
    val today = remember { java.time.LocalDate.now() }
    var period by remember { mutableStateOf(RecapPeriod.MONTH) }
    var year by remember { mutableStateOf(today.year) }
    var month by remember { mutableStateOf(today.monthValue) }
    var periodMenu by remember { mutableStateOf(false) }
    var tab by remember { mutableStateOf(HistoryTab.OVERVIEW) }
    val sync by GoogleDeviceSync.status.collectAsState()
    val options by SyncOptions.values.collectAsState()
    val shared = sync.authorized && options[SyncOptions.Category.HISTORY] != false
    DisposableEffect(shared, sync.uid) {
        val token = "history-" + java.util.UUID.randomUUID()
        if (shared) GoogleDeviceSync.libraryVisible(token, true)
        onDispose { if (shared) GoogleDeviceSync.libraryVisible(token, false) }
    }
    val request = Triple(year.takeUnless { period == RecapPeriod.ALL }, if (period == RecapPeriod.MONTH) month else null, revision)
    val data by produceState(RecapData(), context, request) {
        value = withContext(Dispatchers.IO) {
            RecapData(getListeningHistory(context, request.first, request.second, Int.MAX_VALUE), listeningHistoryMonths(context))
        }
    }
    val timeRevision by com.music.spotui.sync.DailyListening.revision.collectAsState()
    val days by produceState(emptyList<com.music.spotui.sync.ListeningDay>(), timeRevision, revision, shared, sync.uid) {
        value = withContext(Dispatchers.IO) { com.music.spotui.sync.DailyListening.read(context) }
    }
    val months = remember(days, data.months) { (data.months + days.map { java.time.YearMonth.from(it.date) }).distinct() }
    val activeDays = remember(days, period, year, month) {
        days.filter { period == RecapPeriod.ALL || it.date.year == year && (period == RecapPeriod.YEAR || it.date.monthValue == month) }
    }
    val history = data.history
    val stats = data.stats
    val years = remember(months, today.year) { (months.map { it.year } + today.year).distinct().sortedDescending() }
    val storageError = uiLocalized("No se pudo actualizar el historial")
    fun editHistory(work: () -> Unit) {
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(work) }
            if (result.isFailure) android.widget.Toast.makeText(context, storageError, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    var kind by remember { mutableStateOf(HistoryKind.MUSIC) }
    var searchQuery by remember { mutableStateOf("") }
    var currentSort by remember { mutableStateOf(getHistorySortOption(context)) }
    var descending by remember { mutableStateOf(isHistorySortDescending(context)) }
    var showSortSheet by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }
    var removeTarget by remember { mutableStateOf<HistoryEntry?>(null) }
    var menuSong by remember { mutableStateOf<SongsModel?>(null) }
    menuSong?.let { SongOptionsSheet(song = it, navController = navController, context = context, onDismiss = { menuSong = null }) }
    fun playEntry(entry: HistoryEntry) {
        if (entry.url.isBlank()) return
        val song = entry.asSong()
        playerViewModel.updateQueue(listOf(song), sourceName = "Historial de escucha")
        playerViewModel.updateSongState(song.coverUri, song.title, song.singer, true, song.id, 0, song.album)
        SongPlayer.playSong(song.url, context, "song/${song.id}")
    }
    val selected = remember(stats, kind) { stats.filtered(kind) }
    val filtered = remember(selected, searchQuery, currentSort, descending) {
        val matches = selected.filter { searchQuery.isBlank() || it.title.contains(searchQuery, true) || it.singer.contains(searchQuery, true) || it.album.contains(searchQuery, true) }
        when (currentSort) {
            HistorySortOption.DATE -> if (descending) matches.sortedByDescending { it.ts } else matches.sortedBy { it.ts }
            HistorySortOption.TITLE -> if (descending) matches.sortedByDescending { it.title.lowercase() } else matches.sortedBy { it.title.lowercase() }
            HistorySortOption.ARTIST -> if (descending) matches.sortedByDescending { it.singer.lowercase() } else matches.sortedBy { it.singer.lowercase() }
        }
    }
    val listState = rememberLazyListState()
    val inset = ((LocalConfiguration.current.screenWidthDp - 840) / 2f).coerceAtLeast(0f).dp
    Box(Modifier.fillMaxSize().background(Color(0xFF121212)).statusBarsPadding()) {
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(start = inset, end = inset, bottom = 144.dp)) {
            item(key = "header") {
                Row(Modifier.fillMaxWidth().padding(12.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { navController.navigateUp() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, uiLocalized("Volver"), tint = Color.White) }
                    Text(uiLocalized("Historial de escucha"), color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    if (history.isNotEmpty() || days.isNotEmpty()) IconButton(onClick = { showClearDialog = true }) { Icon(Icons.Default.DeleteOutline, uiLocalized("Borrar historial"), tint = MutedText) }
                }
            }
            item(key = "period") {
                val accent = if (kind == HistoryKind.MUSIC) SpotifyGreen else Color(0xFF91C4FF)
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(HistoryKind.MUSIC, HistoryKind.PODCASTS).forEach { option ->
                            val active = option == kind
                            Text(if (option == HistoryKind.MUSIC) "Música" else "Pódcasts",
                                color = if (active) Color.Black else Color.White, fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.clip(CircleShape).background(if (active) accent else Color(0xFF292929))
                                    .clickable { kind = option }.padding(horizontal = 18.dp, vertical = 10.dp))
                        }
                    }
                    Row(Modifier.fillMaxWidth().background(Color(0xFF202020), CircleShape).padding(4.dp)) {
                        RecapPeriod.entries.forEach { option ->
                            Box(Modifier.weight(1f).clip(CircleShape)
                                .background(if (period == option) Color(0xFF414141) else Color.Transparent)
                                .clickable {
                                    if (period != option) {
                                        if (option == RecapPeriod.MONTH && period == RecapPeriod.YEAR) {
                                            month = months.filter { it.year == year }.maxOfOrNull { it.monthValue } ?: today.monthValue
                                        }
                                        period = option
                                    }
                                }.padding(vertical = 9.dp), contentAlignment = Alignment.Center) {
                                Text(option.label, color = if (period == option) Color.White else MutedText, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    val choices = when (period) {
                        RecapPeriod.MONTH -> (months + YearMonth.from(today)).distinct().sortedDescending()
                        RecapPeriod.YEAR -> years.map { YearMonth.of(it, 1) }
                        RecapPeriod.ALL -> emptyList()
                    }
                    val current = YearMonth.of(year, if (period == RecapPeriod.YEAR) 1 else month)
                    val index = choices.indexOf(current)
                    fun label(value: YearMonth) = when (period) {
                        RecapPeriod.ALL -> "Todo el historial"
                        RecapPeriod.YEAR -> "Año completo · " + value.year
                        RecapPeriod.MONTH -> value.format(DateTimeFormatter.ofPattern("LLLL yyyy", Locale.forLanguageTag("es")))
                            .replaceFirstChar { it.uppercase() }
                    }
                    fun select(value: YearMonth) {
                        year = value.year
                        if (period == RecapPeriod.MONTH) month = value.monthValue
                        periodMenu = false
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        if (choices.isNotEmpty()) IconButton(enabled = index + 1 in choices.indices,
                            onClick = { select(choices[index + 1]) }) { Icon(Icons.Default.ChevronLeft, "Anterior", tint = if (index + 1 in choices.indices) Color.White else Color.Gray) }
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            Row(Modifier.clickable(enabled = choices.isNotEmpty()) { periodMenu = true }.padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(label(current), color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                                if (choices.isNotEmpty()) Icon(Icons.Default.KeyboardArrowDown, "Seleccionar periodo", tint = accent)
                            }
                            DropdownMenu(expanded = periodMenu, onDismissRequest = { periodMenu = false }, modifier = Modifier.heightIn(max = 360.dp)) {
                                choices.forEach { value ->
                                    DropdownMenuItem(text = { Text(label(value), color = if (value == current) accent else Color.White) },
                                        onClick = { select(value) })
                                }
                            }
                        }
                        if (choices.isNotEmpty()) IconButton(enabled = index > 0,
                            onClick = { select(choices[index - 1]) }) { Icon(Icons.Default.ChevronRight, "Siguiente", tint = if (index > 0) Color.White else Color.Gray) }
                    }
                    Row(Modifier.fillMaxWidth()) {
                        HistoryTab.entries.forEach { section ->
                            Column(Modifier.weight(1f).clickable { tab = section }, horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(section.label, color = if (tab == section) Color.White else MutedText, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(10.dp))
                                Box(Modifier.fillMaxWidth().height(3.dp).background(if (tab == section) accent else Color(0xFF282828)))
                            }
                        }
                    }
                }
            }
            if (tab != HistoryTab.LOG) {
                val podcast = kind == HistoryKind.PODCASTS
                val accent = if (podcast) Color(0xFF91C4FF) else SpotifyGreen
                val values = activeDays.map { it.date to if (podcast) it.podcasts else it.music }.filter { it.second > 0 }
                if (tab == HistoryTab.OVERVIEW || values.isEmpty()) item(key = "summary") {
                    HistorySummary(values, selected.sumOf { it.playCount }, accent, podcast)
                }
                if (values.isNotEmpty()) {
                    item(key = "chart") {
                        val end = when (period) {
                            RecapPeriod.MONTH -> minOf(today, YearMonth.of(year, month).atEndOfMonth())
                            RecapPeriod.YEAR -> minOf(today, LocalDate.of(year, 12, 31))
                            RecapPeriod.ALL -> today
                        }
                        val start = when (period) {
                            RecapPeriod.MONTH -> LocalDate.of(year, month, 1)
                            RecapPeriod.YEAR -> LocalDate.of(year, 1, 1)
                            RecapPeriod.ALL -> values.last().first
                        }
                        key(start, end, kind) { DailyChart(values, start, end, accent) }
                    }
                }
                item(key = "sync") {
                    Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (shared) Icons.Default.Sync else Icons.Default.PhoneAndroid, null, tint = MutedText, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(when {
                            !shared -> "Solo este dispositivo"
                            sync.needsDrive || sync.driveBlocked || sync.error != null || sync.pending > 0 || sync.lastSync == 0L -> "Sincronización pendiente"
                            else -> "Última sincronización · " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(sync.lastSync))
                        }, color = MutedText, fontSize = 12.sp)
                    }
                }
                if (tab == HistoryTab.DAILY && values.isNotEmpty()) {
                    item { HistoryHeading("Días con actividad") }
                    val peak = values.maxOf { it.second }
                    items(values, key = { it.first.toEpochDay() }) { (date, ms) ->
                        DailyRow(date, ms, peak, accent)
                    }
                }
            }
            if (tab == HistoryTab.OVERVIEW && selected.isNotEmpty()) {
                if (kind != HistoryKind.PODCASTS && stats.tracks.isNotEmpty()) item(key = "video_recap") {
                    HistoryHeading(uiLocalized("Tus canciones más escuchadas"))
                    val previews = rememberLazyListState()
                    val activePreview by remember { derivedStateOf {
                        val layout = previews.layoutInfo
                        layout.visibleItemsInfo.maxByOrNull { item ->
                            minOf(item.offset + item.size, layout.viewportEndOffset) - maxOf(item.offset, layout.viewportStartOffset)
                        }?.index ?: 0
                    } }
                    LazyRow(state = previews, contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        itemsIndexed(stats.tracks, key = { _, rank -> rank.latest.recordingKey() }) { index, rank ->
                            HistoryCanvasCard(rank, index == activePreview && !previews.isScrollInProgress && !listState.isScrollInProgress,
                                lookup = { id -> playerViewModel.historyCanvas(id) }, onClick = { playEntry(rank.latest) })
                        }
                    }
                }
                if (kind != HistoryKind.PODCASTS && stats.artists.isNotEmpty()) {
                    item(key = "artist_title") { HistoryHeading(uiLocalized("Tus artistas más escuchados")) }
                    items(stats.artists, key = { "artist_${it.name}" }) { rank ->
                        HistoryRankCard(stats.artists.indexOf(rank) + 1, rank, SpotifyGreen, playable = false) { navController.navigate(artistRoute(rank.name)) }
                    }
                }
                if (kind != HistoryKind.MUSIC && stats.shows.isNotEmpty()) {
                    item(key = "podcast_title") { HistoryHeading(uiLocalized("Tus podcasts más escuchados")) }
                    items(stats.shows, key = { "show_${it.name}" }) { rank ->
                        HistoryRankCard(stats.shows.indexOf(rank) + 1, rank, Color(0xFFCFB0FF)) { playEntry(rank.latest) }
                    }
                }
            }
            if (tab == HistoryTab.LOG) {
                item(key = "recent_title") {
                    Row(Modifier.fillMaxWidth().padding(20.dp, 20.dp, 12.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(uiLocalized("Reproducciones"), color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        IconButton(onClick = { showSortSheet = true }) { Icon(Icons.Default.Sort, uiLocalized("Ordenar"), tint = SpotifyGreen) }
                    }
                    AppSearchBar(query = searchQuery, onQueryChange = { searchQuery = it }, placeholder = uiLocalized("Buscar en el historial"), modifier = Modifier.padding(horizontal = 16.dp))
                    Spacer(Modifier.height(10.dp))
                }
                if (filtered.isEmpty()) item(key = "empty") {
                    Text(uiLocalized(if (history.isEmpty()) "Aún no hay reproducciones." else "No hay reproducciones para este filtro."), color = MutedText, modifier = Modifier.padding(20.dp, 28.dp))
                }
                items(filtered, key = { it.storageKey() }) { entry ->
                    HistoryRow(entry, onRemove = { removeTarget = entry }, onClick = { playEntry(entry) }, onLongClick = { menuSong = entry.asSong() })
                }
            }
        }
    }
    if (showSortSheet) com.music.spotui.ui.components.CollectionSortSheet(
 selected = currentSort.name, descending = descending, choices = listOf("DATE" to "Fecha", "TITLE" to "Título", "ARTIST" to "Artista"),
 onDismiss = { showSortSheet = false },
 onSelected = { key ->
 val option = HistorySortOption.valueOf(key)
 descending = if (currentSort == option) !descending else option == HistorySortOption.DATE
 currentSort = option
 setHistorySortOption(context, option, descending)
 showSortSheet = false
 })
    if (showClearDialog) AlertDialog(onDismissRequest = { showClearDialog = false }, containerColor = Color(0xFF242424),
        title = { Text(uiLocalized("¿Borrar el historial?"), color = Color.White) },
        text = { Text(uiLocalized("Se eliminará tu historial de música y podcasts."), color = MutedText) },
        confirmButton = { TextButton(onClick = { editHistory { clearListeningHistory(context) }; showClearDialog = false }) { Text(uiLocalized("Borrar"), color = Color(0xFFFF8E9D)) } },
        dismissButton = { TextButton(onClick = { showClearDialog = false }) { Text(uiLocalized("Cancelar"), color = Color.White) } })
    removeTarget?.let { entry -> AlertDialog(onDismissRequest = { removeTarget = null }, containerColor = Color(0xFF242424),
        title = { Text(uiLocalized("¿Quitar estas reproducciones?"), color = Color.White) },
        text = { Text("${entry.playCount} ${uiLocalized("reproducciones de esta canción en este mes")}", color = MutedText) },
        confirmButton = { TextButton(onClick = { editHistory { removeListeningHistory(context, entry) }; removeTarget = null }) { Text(uiLocalized("Quitar"), color = SpotifyGreen) } },
        dismissButton = { TextButton(onClick = { removeTarget = null }) { Text(uiLocalized("Cancelar"), color = Color.White) } }) }

}



private val dailyDate = DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.forLanguageTag("es"))
private fun listeningTime(ms: Long): String {
    val sec = ms / 1000
    return if (sec >= 3600) "%d h %02d min %02d s".format(sec / 3600, sec / 60 % 60, sec % 60)
        else "%d min %02d s".format(sec / 60, sec % 60)
}

@Composable
private fun HistorySummary(values: List<Pair<LocalDate, Long>>, plays: Int, accent: Color, podcast: Boolean) {
    val total = values.sumOf { it.second }
    val peak = values.maxByOrNull { it.second }
    Column(Modifier.fillMaxWidth().padding(20.dp, 14.dp).clip(RoundedCornerShape(18.dp))
        .background(Brush.verticalGradient(listOf(if (podcast) Color(0xFF173650) else Color(0xFF16422F), Color(0xFF202020))))
        .padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("TIEMPO DE ESCUCHA", color = accent, fontSize = 11.sp, letterSpacing = 1.6.sp, fontWeight = FontWeight.Bold)
        Text(listeningTime(total), color = Color.White, fontWeight = FontWeight.Black, fontSize = 30.sp)
        if (peak == null) Text("No hay tiempo medido para este periodo.", color = MutedText, fontSize = 13.sp)
        HorizontalDivider(color = Color.White.copy(alpha = .14f))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Reproducciones" to plays.toString(), "Días activos" to values.size.toString(),
                "Media por día activo" to if (values.isEmpty()) "—" else listeningTime(total / values.size)).forEach { (name, value) ->
                Column(Modifier.weight(1f)) {
                    Text(value, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text(name, color = MutedText, fontSize = 12.sp, lineHeight = 16.sp)
                }
            }
        }
        if (peak != null) {
            HorizontalDivider(color = Color.White.copy(alpha = .14f))
            Text("Día con más escucha", color = MutedText, fontSize = 12.sp)
            Text(peak.first.format(dailyDate) + "  ·  " + listeningTime(peak.second), color = Color.White,
                fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        }
    }
}

internal fun chartDays(start: LocalDate, end: LocalDate): List<LocalDate> =
    (6L downTo 0L).map { end.minusDays(it) }.filter { it >= start }

@Composable
private fun DailyChart(values: List<Pair<LocalDate, Long>>, start: LocalDate, end: LocalDate, accent: Color) {
    val totals = remember(values) { values.toMap() }
    var until by remember { mutableStateOf(values.first().first.coerceAtMost(end)) }
    val dates = chartDays(start, until)
    if (dates.isEmpty()) return
    var focus by remember(until) { mutableStateOf(until) }
    val peak = dates.maxOf { totals[it] ?: 0L }.coerceAtLeast(1L)
    val label = DateTimeFormatter.ofPattern("d MMM", Locale.forLanguageTag("es"))
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).background(Color(0xFF202020),
        RoundedCornerShape(18.dp)).padding(16.dp)) {
        Text("Actividad diaria", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 19.sp)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { until = until.minusDays(7) }, enabled = dates.first() > start) {
                Icon(Icons.Default.ChevronLeft, "Siete días antes", tint = if (dates.first() > start) Color.White else Color.Gray)
            }
            Text(dates.first().format(label) + " – " + dates.last().format(label), color = MutedText,
                modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            IconButton(onClick = { until = until.plusDays(7).coerceAtMost(end) }, enabled = until < end) {
                Icon(Icons.Default.ChevronRight, "Siete días después", tint = if (until < end) Color.White else Color.Gray)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            dates.forEach { day ->
                val ms = totals[day] ?: 0L
                Column(Modifier.weight(1f).clip(RoundedCornerShape(6.dp)).clickable { focus = day }
                    .padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.height(95.dp).width(17.dp), contentAlignment = Alignment.BottomCenter) {
                        Box(Modifier.fillMaxWidth().height(if (ms == 0L) 3.dp else (ms.toFloat() / peak * 95).coerceAtLeast(5f).dp)
                            .background(when { ms == 0L -> Color.DarkGray; day == focus -> accent
                                else -> accent.copy(alpha = .48f) }, CircleShape))
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(day.dayOfMonth.toString(), color = if (day == focus) accent else MutedText, fontSize = 13.sp)
                }
            }
        }
        Text(focus.format(dailyDate) + "  ·  " + listeningTime(totals[focus] ?: 0L),
            color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
            modifier = Modifier.padding(top = 8.dp))
    }
}

@Composable
private fun DailyRow(date: LocalDate, ms: Long, peak: Long, accent: Color) {
    Column(Modifier.padding(horizontal = 20.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(date.format(dailyDate), color = MutedText, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Text(listeningTime(ms), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
        }
        Spacer(Modifier.height(7.dp))
        Box(Modifier.fillMaxWidth().height(5.dp).background(Color(0xFF343434), CircleShape)) {
            Box(Modifier.fillMaxWidth(ms.toFloat() / peak).fillMaxHeight().background(accent, CircleShape))
        }
    }
}

@Composable
private fun HistoryHeading(title: String) { Text(title, color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(20.dp, 20.dp, 20.dp, 8.dp)) }

@OptIn(ExperimentalGlideComposeApi::class)
@Composable
private fun HistoryRankCard(position: Int, rank: HistoryRanking, accent: Color, playable: Boolean = true, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(20.dp, 4.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xFF202020)).clickable(onClick = onClick).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(position.toString().padStart(2, '0'), color = accent, fontSize = 23.sp, fontWeight = FontWeight.Black, modifier = Modifier.width(42.dp))
        GlideImage(model = rank.latest.image, contentDescription = null, contentScale = ContentScale.Crop, failure = placeholder(R.drawable.placeholder), loading = placeholder(R.drawable.placeholder), modifier = Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)))
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(rank.name, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${rank.plays} ${uiLocalized("reproducciones")}", color = MutedText, fontSize = 12.sp)
        }
        Icon(if (playable) Icons.Default.PlayArrow else Icons.Default.ChevronRight, null, tint = accent, modifier = Modifier.size(24.dp))
    }
}

@OptIn(ExperimentalGlideComposeApi::class)
@Composable
private fun HistoryCanvasCard(rank: HistoryRanking, active: Boolean, lookup: suspend (String) -> String?, onClick: () -> Unit) {
    val track = rank.latest
    val canvas by produceState<String?>(null, track.spotifyTrackId, active) {
        value = null
        if (active && track.spotifyTrackId.isNotBlank()) {
            while (SongPlayer.isPreparingTrack()) delay(200L)
            value = withContext(Dispatchers.IO) { runCatching { lookup(track.spotifyTrackId) }.getOrNull() }
        }
    }
    Box(Modifier.width(190.dp).height(280.dp).clip(RoundedCornerShape(20.dp)).background(Color(0xFF252525)).clickable(onClick = onClick)) {
        GlideImage(model = track.image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
            failure = placeholder(R.drawable.placeholder), loading = placeholder(R.drawable.placeholder))
        if (active && canvas != null) com.music.spotui.ui.components.VideoCanvasBackground(
            media = com.music.spotui.ui.components.CanvasMedia(canvas!!), shouldPlay = true, modifier = Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xEE121212)))))
        Column(Modifier.align(Alignment.BottomStart).padding(16.dp)) {
            Text(track.title, color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Black, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                if(track.explicit)com.music.spotui.ui.components.ExplicitBadge()
                Text(track.singer, color = Color.White, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text("${rank.plays} ${uiLocalized("reproducciones")}", color = SpotifyGreen, fontWeight = FontWeight.Bold, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalGlideComposeApi::class)
@Composable
private fun HistoryRow(
    entry: HistoryEntry,
    onRemove: () -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp, 6.dp)
            .clip(RoundedCornerShape(8.dp))
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onLongClick = onLongClick,
                onClick = onClick,
            ),
    ) {
        if (entry.isPodcast()) {
            com.music.spotui.ui.components.EpisodeArtwork(
                episode = com.music.spotui.data.entity.SongsModel(
                    id = entry.songId, title = entry.title, album = entry.album,
                    singer = entry.singer, coverUri = entry.image, url = entry.url
                ),
                modifier = Modifier.size(44.dp), radius = 4.dp
            )
        } else {
            GlideImage(
                modifier = Modifier.size(44.dp).clip(RoundedCornerShape(4.dp)),
                model = entry.image, contentScale = ContentScale.Crop,
                failure = placeholder(R.drawable.placeholder),
                loading = placeholder(R.drawable.placeholder),
                contentDescription = "",
            )
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = 10.dp, end = 8.dp),
        ) {
            Text(entry.title, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            if(entry.explicit)com.music.spotui.ui.components.ExplicitBadge()
            if (entry.durationMs > 0) Text("%d:%02d".format(entry.durationMs / 60000, entry.durationMs / 1000 % 60),
                color = MutedText, fontSize = 12.sp)
            Text(
                "${entry.playCount} ${uiLocalized("reproducciones")} • ${if (entry.isPodcast()) "Podcast • " else ""}${entry.singer} • ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(entry.ts))}",
                color = Color.Gray, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            }
        }
        Icon(
            imageVector = Icons.Default.Close,
            contentDescription = uiLocalized("Remove"),
            tint = MutedText,
            modifier = Modifier
                .size(18.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { onRemove() },
        )
    }
}

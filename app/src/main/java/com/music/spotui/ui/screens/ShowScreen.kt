package com.music.spotui.ui.screens

import com.music.spotui.ui.components.scrollingCollectionBackground
import androidx.compose.ui.draw.shadow
import androidx.compose.material.icons.filled.Pause
import com.music.spotui.util.uiLocalized

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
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
import com.music.spotui.data.api.Response
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.preferences.PodcastResumeStore
import com.music.spotui.ui.components.ShowEpisodeContent
import com.music.spotui.ui.components.episodeDisplayOrder
import com.music.spotui.data.preferences.ShowSortOption
import com.music.spotui.data.preferences.SubscribedPodcastPref
import com.music.spotui.data.preferences.getShowSortOption
import com.music.spotui.data.preferences.isShowSortDescending
import com.music.spotui.data.preferences.setShowSortOption
import com.music.spotui.di.SongPlayer
import com.music.spotui.ui.components.CollectionPullSearch
import com.music.spotui.ui.components.rememberCollectionSearchState
import com.music.spotui.ui.components.Loader
import com.music.spotui.ui.components.SongOptionsSheet
import com.music.spotui.ui.components.SwipeToPlayNextWrapper
import com.music.spotui.ui.theme.AppBackground
import com.music.spotui.ui.theme.AppPalette
import com.music.spotui.ui.viewmodel.PlayerViewModel
import com.music.spotui.ui.viewmodel.ShowViewModel

@OptIn(ExperimentalGlideComposeApi::class, ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ShowScreen(navController: NavController, showId: String, showName: String = "") {
    val vm: ShowViewModel = hiltViewModel()
    val playerViewModel: PlayerViewModel = hiltViewModel()
    val context = LocalContext.current

    LaunchedEffect(showId) { vm.loadShow(context, showId, showName) }

    val episodesState by vm.episodes.collectAsState()
    val show by vm.show.collectAsState()
    val subscriptionRevision by SubscribedPodcastPref.revision.collectAsState()
    val isSubscribed = remember(context, show?.id, showId, subscriptionRevision) {
        SubscribedPodcastPref.isPodcastSubscribed(context, show?.id ?: showId)
    }
    val visibleCount by vm.visibleCount.collectAsState()
    val rows = (episodesState as? Response.Success)?.data.orEmpty()
    val missingSummary = rows.take(15).any { it.description.isBlank() || it.description == it.title }
    var summaries by remember(showId) { mutableStateOf(emptyMap<String, String>()) }
    LaunchedEffect(showId, missingSummary) {
        if (missingSummary) {
            kotlinx.coroutines.delay(750L)
            summaries = com.music.spotui.providers.PodcastDescriptions.load(showId)
        }
    }
    val episodes = remember(rows, summaries) {
        if (summaries.isEmpty()) rows else rows.map { row ->
            val summary = summaries[row.url.removePrefix("yt_ep:").substringBefore('|')]
            if (!summary.isNullOrBlank() && (row.description.isBlank() || row.description == row.title))
                row.copy(description = summary) else row
        }
    }
    val displayShowTitle = show?.name?.takeIf { it.isNotBlank() && it != "Podcast" }
        ?: showName.takeIf { it.isNotBlank() && it != "Podcast" }
        ?: episodes.firstOrNull()?.album?.takeIf { it.isNotBlank() && it != "Podcast" }
        ?: "Podcast"

    var searchQuery by remember(showId) { mutableStateOf("") }
    var currentSort by remember(showId) { mutableStateOf(getShowSortOption(context, showId)) }
    var isDescending by remember(showId) { mutableStateOf(isShowSortDescending(context, showId)) }
    var showSortSheet by remember { mutableStateOf(false) }
    var menuSong by remember { mutableStateOf<SongsModel?>(null) }
    var isNotificationOn by remember { mutableStateOf(false) }

    menuSong?.let { sel ->
        SongOptionsSheet(
            song = sel,
            navController = navController,
            context = context,
            onDismiss = { menuSong = null },
        )
    }

    val filteredEpisodes = remember(episodes, searchQuery, currentSort, isDescending) {
        val filtered = if (searchQuery.isBlank()) {
            episodes
        } else {
            episodes.filter {
                it.title.contains(searchQuery, ignoreCase = true) ||
                        it.singer.contains(searchQuery, ignoreCase = true) ||
                        it.description.contains(searchQuery, ignoreCase = true)
            }
        }
        when (currentSort) {
            ShowSortOption.DATE -> if (isDescending) filtered else filtered.reversed()
            ShowSortOption.TITLE -> if (isDescending) filtered.sortedByDescending { it.title.lowercase() } else filtered.sortedBy { it.title.lowercase() }
            ShowSortOption.DURATION -> if (isDescending) filtered.sortedByDescending { it.durationMs } else filtered.sortedBy { it.durationMs }
        }
    }

    LaunchedEffect(context) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { PodcastResumeStore.ensureLoaded(context) }
    }
    val recentKeys by PodcastResumeStore.visibleKeys.collectAsState()
    val resumeIndex = remember(filteredEpisodes, recentKeys, searchQuery) {
        if (searchQuery.isNotBlank()) -1 else {
            val positions = filteredEpisodes.indices.associateBy { PodcastResumeStore.episodeKey(filteredEpisodes[it].url) }
            recentKeys.firstNotNullOfOrNull { key -> positions[key]?.takeIf {
                (PodcastResumeStore.observeEpisode(key).value?.positionMs ?: 0L) > 0L
            } } ?: -1
        }
    }
    // Only the presentation changes. The queue, chapter jumps and selected index keep the user's sort.
    val displayOrder = remember(filteredEpisodes.size, visibleCount, resumeIndex) {
        episodeDisplayOrder(filteredEpisodes.size, visibleCount, resumeIndex)
    }
    val listState = rememberLazyListState()
    val collapsedTitle = com.music.spotui.ui.components.rememberCollectionTitleState(listState, "podcast_header")
    val searchReveal = rememberCollectionSearchState(listState, showId)
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    // Leave search expanded when the keyboard is dismissed. Back while the
    // keyboard is already hidden is the explicit exit from search mode.
    BackHandler(enabled = (searchReveal.expanded || searchQuery.isNotBlank()) && !keyboardVisible) {
        searchQuery = ""
        searchReveal.close()
        keyboard?.hide()
        focusManager.clearFocus()
    }
    searchReveal.onDismissByScroll = {
        searchQuery = ""
        focusManager.clearFocus()
        keyboard?.hide()
    }
    LaunchedEffect(keyboardVisible) {
        if (keyboardVisible) listState.scrollToItem(0)
    }

    val collectionGlass = com.music.spotui.ui.components.rememberCollectionGlassBackdrop()
    com.music.spotui.ui.components.CollectionContentViewport(modifier = Modifier.fillMaxSize()
        .scrollingCollectionBackground(Color(0xFF1E2A38), Color(AppBackground.toArgb()), listState, "podcast_header",
            coverUri = show?.coverUri?.takeIf { it.isNotBlank() } ?: episodes.firstOrNull()?.coverUri.orEmpty(),
            glass = collectionGlass)) {
        LazyColumn(
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                start = com.music.spotui.ui.components.LocalCollectionInset.current,
                end = com.music.spotui.ui.components.LocalCollectionInset.current),
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(searchReveal.nestedScrollConnection)
                .statusBarsPadding(),
        ) {
            if (episodes.isNotEmpty()) {
                item(key = "podcast_pull_search") {
                    CollectionPullSearch(
                        state = searchReveal,
                        query = searchQuery,
                        onQueryChange = { searchQuery = it },
                        placeholder = uiLocalized("Buscar en episodios")
                    )
                }
            }
            // Back Button
            item {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    tint = Color.White,
                    contentDescription = uiLocalized("Volver"),
                    modifier = Modifier
                        .padding(16.dp, 12.dp)
                        .size(26.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            if (searchReveal.expanded || searchQuery.isNotBlank()) {
                                searchQuery = ""
                                searchReveal.close()
                                keyboard?.hide()
                                focusManager.clearFocus()
                            } else navController.navigateUp()
                        },
                )
            }

            // Hide the show header while typing so search results remain visible.
            if (!keyboardVisible && !searchReveal.expanded && searchQuery.isBlank()) item(key = "podcast_header") {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    // Show Cover Image
                    val resolvedCover = show?.coverUri?.takeIf { it.isNotBlank() }
                        ?: episodes.firstOrNull { it.coverUri.isNotBlank() }?.coverUri
                    val resolvedTitle = displayShowTitle
                    val resolvedPublisher = show?.publisher?.takeIf { it.isNotBlank() }
                        ?: episodes.firstOrNull()?.singer?.takeIf { it.isNotBlank() }
                        ?: ""

                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        GlideImage(
                            model = show?.let { com.music.spotui.ui.notification.PodcastCover.preferredShowUri(
                                context, it.id, resolvedCover.orEmpty()) } ?: resolvedCover,
                            contentScale = ContentScale.Crop,
                            failure = placeholder(R.drawable.placeholder),
                            modifier = Modifier.size(78.dp).clip(RoundedCornerShape(8.dp)),
                            contentDescription = null,
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(resolvedTitle, modifier = Modifier.then(collapsedTitle.titleModifier),
                                color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (listOf(resolvedPublisher, displayShowTitle, episodes.firstOrNull()?.singer.orEmpty())
                                        .any { it.contains("Podimo", ignoreCase = true) }) {
                                    androidx.compose.foundation.Image(
                                        androidx.compose.ui.res.painterResource(R.drawable.podimo_brand),
                                        "Podimo", Modifier.size(18.dp).clip(RoundedCornerShape(4.dp)))
                                    Spacer(Modifier.width(6.dp))
                                }
                                Text(resolvedPublisher, color = Color(0xFFB3B3B3), fontSize = 14.sp,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }

                    Spacer(Modifier.height(18.dp))

                    val msgSubscribedAdded = uiLocalized("Añadido a tus podcasts seguidos")
                    val msgSubscribedRemoved = uiLocalized("Eliminado de tus podcasts")
                    val msgNotifOn = uiLocalized("Notificaciones activadas")
                    val msgNotifOff = uiLocalized("Notificaciones desactivadas")

                    // Subscription controls stay above the collection playback actions.
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // Seguir / Siguiendo Capsule Button
                            Surface(
                                color = if (isSubscribed) Color(0xFF1ED760) else Color.Transparent,
                                shape = RoundedCornerShape(20.dp),
                                border = if (isSubscribed) null else androidx.compose.foundation.BorderStroke(1.dp, Color.White),
                                modifier = Modifier.clickable {
                                    vm.toggleSubscription(context)
                                    val msg = if (vm.isSubscribed.value) msgSubscribedAdded else msgSubscribedRemoved
                                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
                                }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (isSubscribed) {
                                        Icon(
                                            imageVector = Icons.Default.Check,
                                            contentDescription = null,
                                            tint = Color.Black,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                    }
                                    Text(
                                        text = if (isSubscribed) uiLocalized("Following") else uiLocalized("Follow"),
                                        color = if (isSubscribed) Color.Black else Color.White,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.width(12.dp))

                            // Bell Icon Button
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .clickable {
                                        isNotificationOn = !isNotificationOn
                                        val msg = if (isNotificationOn) msgNotifOn else msgNotifOff
                                        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Notifications,
                                    contentDescription = uiLocalized("Notificaciones"),
                                    tint = if (isNotificationOn) Color(0xFF1ED760) else Color.White,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }

                        // The common bar keeps identical slots while episodes load.
                        run {
                            com.music.spotui.ui.components.CollectionActionBar(
 navController = navController,
 glass = collectionGlass,
 storyPodcast = com.music.spotui.data.entity.PodcastModel(show?.id ?: showId, displayShowTitle, resolvedPublisher, resolvedCover.orEmpty()),
 storySongs = episodes, storyTitle = displayShowTitle, storyCover = resolvedCover.orEmpty(),
 accent = com.music.spotui.ui.components.rememberCollectionAccent(show?.coverUri?.takeIf { it.isNotBlank() } ?: episodes.firstOrNull()?.coverUri.orEmpty()),
 sortMode = currentSort.name, sortDescending = isDescending,
 modifier = Modifier.fillMaxWidth(),
 enabled = episodes.isNotEmpty(), playing = episodes.any { it.id == playerViewModel.currentSongId.value } && playerViewModel.currentSongPlayingState.value,
 download = { com.music.spotui.ui.components.CollectionDownloadButton(episodes, "Descargar") { complete ->
                                    com.music.spotui.data.preferences.OfflineCollectionsPref.saveCollectionAsync(context, "show:$showId",
                                        displayShowTitle, resolvedCover.orEmpty(), resolvedPublisher, false, episodes)
                                    if (!complete) SongPlayer.downloadAll(episodes, context)
                                } },
 onSort = { showSortSheet = true },
 onQueue = { playerViewModel.addAllToQueue(episodes) },
 onShuffle = {
                                    vm.startShuffled(filteredEpisodes, displayShowTitle)?.let { first ->
                                        vm.updateSongState(first.coverUri, first.title, first.singer, true, first.id, 0, first.album)
                                        com.music.spotui.ui.notification.PodcastCover.preserve(context, first)
                                        SongPlayer.playSong(first.url, context, "song/" + first.id)
                                    }
                                 },
 onPlay = {
                                            if (episodes.any { it.id == playerViewModel.currentSongId.value }) {
                                                playerViewModel.setPlaying(!playerViewModel.currentSongPlayingState.value)
                                                return@CollectionActionBar
                                            }
                                            val firstEp = filteredEpisodes.firstOrNull() ?: return@CollectionActionBar
                                            vm.updateQueue(filteredEpisodes)
                                            vm.updateSongState(firstEp.coverUri, firstEp.title, firstEp.singer, true, firstEp.id, 0, firstEp.album)
                                            com.music.spotui.ui.notification.PodcastCover.preserve(context, firstEp)
                                            SongPlayer.playSong(firstEp.url, context, "song/${firstEp.id}")
                                         }
)
                        }
                    }
                }
            }

            if (episodesState is Response.Loading) {
                item { Loader() }
            }
            if (episodesState is Response.Error) {
                item {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = (episodesState as Response.Error).error,
                            color = Color(0xFFB3B3B3),
                            fontSize = 13.sp,
                            maxLines = 3,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(
                            uiLocalized("Reintentar episodios"),
                            color = Color(0xFF1ED760),
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.clickable { vm.retryShow(context, showId, showName) }.padding(12.dp)
                        )
                    }
                }
            }

            if (filteredEpisodes.isEmpty() && searchQuery.isNotBlank()) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 40.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "${uiLocalized("No matches found for")} \"$searchQuery\"",
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            } else {
                // Render batch of displayed episodes
                items(displayOrder.size, key = { index -> filteredEpisodes[displayOrder[index]].url }) { index ->
                    val i = displayOrder[index]
                    val ep = filteredEpisodes[i]
                    val featured = i == resumeIndex
                    if (featured || index == (if (resumeIndex >= 0) 1 else 0)) {
                        Text(if (featured) "Continuar escuchando" else "Todos los episodios",
                            color = Color.White, fontWeight = FontWeight.Bold, fontSize = 21.sp,
                            modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 8.dp))
                    }
                    val active = ep.id == vm.currentSongId.value
                    val playEpisode: () -> Unit = {
                        if (active && SongPlayer.isPrepared()) {
                            playerViewModel.setPlaying(!vm.currentSongPlayingState.value)
                        } else {
                            vm.updateQueue(filteredEpisodes)
                            vm.updateSongState(ep.coverUri, ep.title, ep.singer, true, ep.id, i, ep.album)
                            com.music.spotui.ui.notification.PodcastCover.preserve(context, ep)
                            PodcastResumeStore.observeEpisode(ep.url).value?.positionMs?.takeIf { it > 0L }?.let {
                                SongPlayer.setRestorePoint(ep.url, it)
                            }
                            SongPlayer.playSong(ep.url, context, "song/" + ep.id)
                        }
                    }
                    val chapters = remember(ep.description) { parsePodcastChapters(ep.description) }
                    // No renderizar descripciones erróneamente almacenadas como fecha.
                    val releaseDate = remember(ep.releaseDate) {
                        com.music.spotui.providers.PodcastProvider.validatedReleaseDate(ep.releaseDate).orEmpty()
                    }

                    SwipeToPlayNextWrapper(
                        onPlayNext = {
                            playerViewModel.playNext(ep)
                            android.widget.Toast.makeText(
                                context,
                                "${ep.title} se reproducirá a continuación",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        }
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clipToBounds()
                                .combinedClickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onLongClick = { menuSong = ep },
                                    onClick = playEpisode,
                                )
                                .padding(horizontal = 16.dp, vertical = 6.dp),
                        ) {
                            ShowEpisodeContent(
                                episode = ep, showName = displayShowTitle, cover = show?.coverUri.orEmpty(),
                                featured = featured, active = active, playing = active && vm.currentSongPlayingState.value,
                                date = releaseDate, duration = formatDuration(ep.durationMs),
                                onAdd = { playerViewModel.addToQueue(ep) }, onOptions = { menuSong = ep },
                                onPlay = playEpisode,
                            )

                            // Chapters: compact horizontal chips to avoid giant episode cards.
                            if (chapters.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(10.dp))
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Surface(
                                        color = Color(0x1422C55E),
                                        shape = RoundedCornerShape(12.dp)
                                    ) {
                                        Text(
                                            text = "${chapters.size} ${uiLocalized("chapters")}",
                                            color = Color(0xFF1ED760),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = uiLocalized("Pulsa un bloque para saltar"),
                                        color = Color(0xFF8E8E93),
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                LazyRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    items(chapters.take(3).size) { cIdx ->
                                        val chapter = chapters[cIdx]
                                        val skippingToText = uiLocalized("Saltando a")
                                        Surface(
                                            color = Color(0xFF2A2A30),
                                            shape = RoundedCornerShape(16.dp),
                                            modifier = Modifier.clickable {
                                                val activeSongId = vm.currentSongId.value
                                                val isSameEpisode = activeSongId == ep.id && SongPlayer.isPrepared()
                                                vm.updateQueue(filteredEpisodes)
                                                vm.updateSongState(ep.coverUri, ep.title, ep.singer, true, ep.id, i, ep.album)
                                                if (isSameEpisode) {
                                                    SongPlayer.seekTo(chapter.timeMs)
                                                } else {
                                                    SongPlayer.setRestorePoint(ep.url, chapter.timeMs)
                                                    com.music.spotui.ui.notification.PodcastCover.preserve(context, ep)
                                        SongPlayer.playSong(ep.url, context, "song/${ep.id}")
                                                }
                                                android.widget.Toast.makeText(
                                                    context,
                                                    "$skippingToText ${chapter.timeFormatted}: ${chapter.title}",
                                                    android.widget.Toast.LENGTH_SHORT
                                                ).show()
                                            }
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = chapter.timeFormatted,
                                                    color = Color(0xFF1ED760),
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                                Spacer(modifier = Modifier.width(6.dp))
                                                Text(
                                                    text = chapter.title,
                                                    color = Color.White,
                                                    fontSize = 12.sp,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                    if (chapters.size > 3) {
                                        item {
                                            Surface(
                                                color = Color(0xFF202026),
                                                shape = RoundedCornerShape(16.dp)
                                            ) {
                                                Text(
                                                    text = "+${chapters.size - 3} más",
                                                    color = Color(0xFFB3B3B3),
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(12.dp))
                            if (!featured) HorizontalDivider(color = Color(0xFF282828))
                        }
                    }
                }

                // Spotify Green "Cargar más" Button
                if (filteredEpisodes.size > displayOrder.size) {
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 20.dp, bottom = 42.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Surface(
                                color = Color(0xFF1ED760),
                                shape = RoundedCornerShape(24.dp),
                                modifier = Modifier
                                    .clickable { vm.loadMoreEpisodes() }
                            ) {
                                Text(
                                    text = uiLocalized("Cargar más episodios"),
                                    color = Color.Black,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 28.dp, vertical = 12.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Reserve room for the mini-player, system navigation and large font scales.
            item { Spacer(Modifier.height(230.dp)) }
        }

        if (collapsedTitle.collapsed && !searchReveal.expanded && searchQuery.isBlank()) {
            androidx.compose.material3.CenterAlignedTopAppBar(
                modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth(),
                title = { Text(displayShowTitle,
                    color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    androidx.compose.material3.IconButton(onClick = { navController.navigateUp() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = uiLocalized("Volver"), tint = Color.White)
                    }
                },
                colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(
                    containerColor = com.music.spotui.ui.components.collectionToolbarColor(Color(0xFF1E2A38), AppBackground))
            )
        }

        // Sort Options Modal Bottom Sheet
        if (showSortSheet) com.music.spotui.ui.components.CollectionSortSheet(
 selected = currentSort.name, descending = isDescending, choices = listOf("DATE" to "Fecha", "TITLE" to "Título", "DURATION" to "Duración"),
 onDismiss = { showSortSheet = false },
 onSelected = { key ->
 val option = ShowSortOption.valueOf(key)
 isDescending = if (currentSort == option) !isDescending else option == ShowSortOption.DATE
 currentSort = option
 setShowSortOption(context, showId, currentSort, isDescending)
 showSortSheet = false
 })
    }
}

internal data class PodcastChapter(
    val title: String,
    val timeMs: Long,
    val timeFormatted: String
)

private fun parseTimeToMs(time: String): Long {
    val parts = time.split(":").map { it.toLongOrNull() ?: 0L }
    return when (parts.size) {
        3 -> (parts[0] * 3600 + parts[1] * 60 + parts[2]) * 1000
        2 -> (parts[0] * 60 + parts[1]) * 1000
        else -> -1L
    }
}

internal fun parsePodcastChapters(description: String): List<PodcastChapter> {
    if (description.isBlank()) return emptyList()
    val regex = Regex("(\\[?\\d{1,2}:\\d{2}(?::\\d{2})?\\]?)[-:\\s]+(.*)")
    val chapters = mutableListOf<PodcastChapter>()
    description.lineSequence().forEach { line ->
        regex.find(line.trim())?.let { match ->
            val rawTime = match.groupValues[1].removePrefix("[").removeSuffix("]")
            val titleStr = match.groupValues[2].trim()
            val timeMs = parseTimeToMs(rawTime)
            if (timeMs >= 0 && titleStr.isNotBlank() && chapters.none { it.timeMs == timeMs }) {
                chapters.add(PodcastChapter(title = titleStr, timeMs = timeMs, timeFormatted = rawTime))
            }
        }
    }
    return chapters
}

internal fun buildEpisodePreview(description: String): String {
    if (description.isBlank()) return ""

    // The provider can include raw YouTube descriptions with ads, links and chapter lists.
    // Pick the first editorial paragraph, not the first arbitrary string (e.g. "Publi").
    val chapterLine = Regex("""^\s*(?:\[?\d{1,2}:\d{2}(?::\d{2})?\]?\s*[-:·•\s]+).*$""")
    val promotionLine = Regex(
        """(?i)^(?:[-*#\s]*)?(?:publi(?:cidad)?|patrocinad[oa]|sponsor(?:ed)?|ad(?:vertisement)?|sígueme|s[ií]guenos|suscr[ií]bete|hazte miembro|hazte socio|código descuento|codigo descuento|descuento|colaboraci[oó]n comercial|tienda|merch|mail para|contacto|mis libros?|mi libro|el libro|nuevo libro|redes sociales|instagram|facebook|twitter|tiktok|canal de yt|web oficial|jordi wild web|realizaci[oó]n y edici[oó]n|momentos clave|cap[ií]tulos|marcas de tiempo)\b.*$"""
    )
    val url = Regex("""(?i)(?:https?://|www\.)\S+""")
    val normalized = description
        .replace(Regex("""(?i)<br\s*/?>|</p>"""), "\n")
        .replace(Regex("""<[^>]*>"""), " ")
        .replace("\u2028", "\n")
        .replace("\u2029", "\n")

    val excerpt = normalized.lineSequence()
        .map { url.replace(it, " ").replace(Regex("""\s+"""), " ").trim() }
        .filter { it.isNotBlank() }
        .filterNot { chapterLine.matches(it) || promotionLine.matches(it) }
        .filter { line -> line.count { it.isLetter() } >= 35 }
        .firstOrNull()
        ?: return ""

    return if (excerpt.length <= 200) excerpt
    else excerpt.take(197).trimEnd('.', ',', ';', ':', ' ') + "..."
}

private fun formatDuration(ms: Int): String {
    if (ms <= 0) return ""
    val totalSecs = ms / 1000
    val hours = totalSecs / 3600
    val minutes = (totalSecs % 3600) / 60
    return if (hours > 0) {
        "$hours h $minutes min"
    } else {
        "$minutes min"
    }
}

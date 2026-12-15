package com.music.spotui.ui.screens

import androidx.compose.foundation.gestures.animateScrollBy
import kotlinx.coroutines.flow.first

import com.music.spotui.util.uiLocalized
import androidx.lifecycle.repeatOnLifecycle
import com.music.spotui.ui.components.releaseNewsBorder
import com.music.spotui.ui.components.MusicNewsColor
import com.music.spotui.ui.components.PodcastNewsColor
import com.music.spotui.ui.components.rememberReleaseCheck
import com.music.spotui.data.preferences.ReleaseKind
import com.music.spotui.data.hasUnreadReleases

import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.music.spotui.data.api.SpotifySync
import com.music.spotui.data.preferences.OfflineCollectionsPref
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavController
import com.bumptech.glide.integration.compose.ExperimentalGlideComposeApi
import com.bumptech.glide.integration.compose.GlideImage
import com.bumptech.glide.integration.compose.placeholder
import com.music.spotui.R
import com.music.spotui.data.api.Response
import com.music.spotui.data.entity.AlbumsModel
import com.music.spotui.data.entity.ArtistsModel
import com.music.spotui.data.entity.HomeFeedModel
import com.music.spotui.data.entity.HomeItem
import com.music.spotui.data.entity.HomeSection
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.di.SongPlayer
import com.music.spotui.ui.components.Loader
import com.music.spotui.ui.components.SongOptionsSheet
import com.music.spotui.ui.navigation.Routes
import com.music.spotui.ui.navigation.albumRoute
import com.music.spotui.ui.navigation.artistRoute
import com.music.spotui.ui.navigation.playlistRoute
import com.music.spotui.ui.navigation.showRoute
import com.music.spotui.ui.theme.AppBackground
import com.music.spotui.ui.theme.AppPalette
import com.music.spotui.ui.theme.GridBackground
import com.music.spotui.ui.viewmodel.HomeViewModel
import com.music.spotui.ui.viewmodel.PlayerViewModel
import java.time.LocalTime


private val LocalWrappedSeason = androidx.compose.runtime.staticCompositionLocalOf<Int?> { null }
private val LocalHomeFilterScroll = androidx.compose.runtime.staticCompositionLocalOf<androidx.compose.foundation.lazy.LazyListState?> { null }

@RequiresApi(Build.VERSION_CODES.O)
@Composable
fun HomeScreen(navController: NavController, initialFilter: String? = null){

    val homeViewModel : HomeViewModel = hiltViewModel()
    val home by homeViewModel.home.collectAsState()
    val albums by homeViewModel.albums.collectAsState()
    val artists by homeViewModel.artists.collectAsState()
    val songs by homeViewModel.songs.collectAsState()
    val podcastFeed by homeViewModel.podcastFeed.collectAsState()
    val podcastsLoading by homeViewModel.isPodcastsLoading.collectAsState()
    val audiobooks by homeViewModel.audiobooks.collectAsState()
    val followedArtists by homeViewModel.followedArtists.collectAsState()
    LaunchedEffect(initialFilter) { initialFilter?.let { homeViewModel.setSelectedFilter(it) } }
    val selectedFilter by homeViewModel.selectedFilter.collectAsState()
    val isFollowingOnly by homeViewModel.isFollowingOnly.collectAsState()
    androidx.activity.compose.BackHandler(enabled = selectedFilter != "All") { homeViewModel.resetFilters() }
    val context = androidx.compose.ui.platform.LocalContext.current
    var menuSong by remember { mutableStateOf<SongsModel?>(null) }
    menuSong?.let { sel ->
        SongOptionsSheet(
            song = sel,
            navController = navController,
            context = context,
            onDismiss = { menuSong = null },
        )
    }

    LaunchedEffect(selectedFilter) {
        if (selectedFilter == "Podcasts") {
            homeViewModel.ensurePodcastsLoaded()
        } else if (selectedFilter == "Audiobooks") {
            homeViewModel.ensureAudiobooksLoaded()
        }
    }

    val headerScroll = androidx.compose.foundation.lazy.rememberLazyListState()
    val season = rememberWrappedSeason()
    LaunchedEffect(season, selectedFilter) {
        if (season == null && selectedFilter == "Wrapped") homeViewModel.resetFilters()
    }
    androidx.compose.runtime.CompositionLocalProvider(LocalHomeFilterScroll provides headerScroll, LocalWrappedSeason provides season) {
    Surface(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(AppBackground.toArgb()))
            .statusBarsPadding()
    ) {
        val feed = (home as? Response.Success)?.data
        val albumsList = (albums as? Response.Success)?.data.orEmpty()
        val artistsList = (artists as? Response.Success)?.data.orEmpty()
        val songsList = (songs as? Response.Success)?.data.orEmpty()

        when (selectedFilter) {
            "Wrapped" -> if (season != null) {
                Column(Modifier.fillMaxSize().background(Color(0xFF121212))) {
                    HomeHeaderRow(navController, selectedFilter, false, homeViewModel::setSelectedFilter,
                        homeViewModel::toggleFollowing, homeViewModel::resetFilters)
                    WrappedHub(season)
                }
            }
            "Music" -> {
                HomeMusicFeedContent(
                    navController = navController,
                    homeViewModel = homeViewModel,
                    feed = feed,
                    albumsList = albumsList,
                    artistsList = artistsList,
                    songsList = songsList,
                    followedArtists = followedArtists,
                    selectedFilter = selectedFilter,
                    isFollowingOnly = isFollowingOnly,
                    onTrackOptions = { menuSong = it },
                )
            }
            "Podcasts" -> {
                HomePodcastsFeedContent(
                    navController = navController,
                    homeViewModel = homeViewModel,
                    podcastFeedResult = podcastFeed,
                    isLoading = podcastsLoading,
                    selectedFilter = selectedFilter,
                    isFollowingOnly = isFollowingOnly,
                    onTrackOptions = { menuSong = it },
                )
            }
            "Audiobooks" -> {
                HomeAudiobooksFeedContent(
                    navController = navController,
                    homeViewModel = homeViewModel,
                    audiobooksResult = audiobooks,
                    selectedFilter = selectedFilter
                )
            }
            else -> {
                when {
                    feed != null && feed.sections.isNotEmpty() -> {
                        HomeFeedContent(
                            navController = navController,
                            feed = feed,
                            homeViewModel = homeViewModel,
                            selectedFilter = selectedFilter,
                            isFollowingOnly = isFollowingOnly
                        )
                    }
                    home is Response.Loading -> {
                        Loader()
                    }
                    albumsList.isNotEmpty() || artistsList.isNotEmpty() -> {
                        SumUpHomeScreen(
                            navController = navController,
                            albums = albumsList,
                            artists = artistsList,
                            homeViewModel = homeViewModel,
                            selectedFilter = selectedFilter,
                            isFollowingOnly = isFollowingOnly
                        )
                    }
                    else -> {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                                modifier = Modifier.padding(24.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.login_expired_title),
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 18.sp,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = stringResource(R.string.login_expired_desc),
                                    color = Color.Gray,
                                    fontSize = 13.sp,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(modifier = Modifier.height(24.dp))
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(24.dp))
                                        .background(Color(0xFF1ED760))
                                        .clickable { navController.navigate(Routes.Login.route) }
                                        .padding(horizontal = 24.dp, vertical = 12.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.login_to_spotify),
                                        color = Color.Black,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 14.sp
                                    )
                                }
                                Spacer(modifier = Modifier.height(16.dp))
                                Text(
                                    text = stringResource(R.string.go_to_downloads),
                                    color = Color.White,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 14.sp,
                                    modifier = Modifier
                                        .clickable { navController.navigate(Routes.Downloads.route) }
                                        .padding(8.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    }
}

private fun onHomeItemClick(navController: NavController, item: HomeItem) {
    when (item) {
        is HomeItem.Album -> navController.navigate(albumRoute(item.name, item.artists.ifBlank { item.subtitle }))
        is HomeItem.Artist -> navController.navigate(artistRoute(item.name, item.id))
        is HomeItem.Playlist ->
            if (item.id.isNotBlank()) navController.navigate(playlistRoute(item.id, item.name))
            else navController.navigate(albumRoute(item.name))
    }
}

@RequiresApi(Build.VERSION_CODES.O)
@Composable
fun HomeFeedContent(
    navController: NavController,
    feed: HomeFeedModel,
    homeViewModel: HomeViewModel,
    selectedFilter: String,
    isFollowingOnly: Boolean
) {
    val sections = feed.sections
    val gridSection = sections.firstOrNull()?.takeIf { it.title.isBlank() }
    val carousels = if (gridSection != null) sections.drop(1) else sections

    Column(modifier = Modifier.fillMaxSize().background(Color(AppBackground.toArgb()))) {
        HomeHeaderRow(
                navController = navController,
                selectedFilter = selectedFilter,
                isFollowingOnly = isFollowingOnly,
                onSelectFilter = { homeViewModel.setSelectedFilter(it) },
                onToggleFollowing = { homeViewModel.toggleFollowing() },
                onResetFilters = { homeViewModel.resetFilters() }
            )
        LazyColumn(modifier=Modifier.fillMaxWidth().weight(1f).background(Color(AppBackground.toArgb()))) {
        gridSection?.let { section ->
            item {
                HomeShortcutGrid(navController, section.items.take(8))
            }
        }
        items(carousels.size) { i ->
            HomeFeedSection(navController, carousels[i])
        }
        item { Spacer(modifier = Modifier.height(160.dp)) }
    }
    } // fixed Home header

}

@OptIn(ExperimentalGlideComposeApi::class)
@Composable
private fun HomeHeaderRow(
    navController: NavController,
    selectedFilter: String,
    isFollowingOnly: Boolean,
    onSelectFilter: (String) -> Unit,
    onToggleFollowing: () -> Unit,
    onResetFilters: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val homeViewModel: HomeViewModel = hiltViewModel()
    val isPodcastsLoading by homeViewModel.isPodcastsLoading.collectAsState()
    val followingArtists by homeViewModel.followedArtists.collectAsState()
    val subscriptions by com.music.spotui.data.preferences.SubscribedPodcastPref.revision.collectAsState()
    val artistFollowRevision by com.music.spotui.data.preferences.followedArtistRevision.collectAsState()
    val podcastReleases by homeViewModel.followedEpisodes.collectAsState()
    val musicReleases by homeViewModel.followedMusicReleases.collectAsState()
    val musicSeen by rememberReleaseCheck(ReleaseKind.MUSIC)
    val podcastsSeen by rememberReleaseCheck(ReleaseKind.PODCASTS)
    val musicHasNews=hasUnreadReleases(musicReleases.items.map {it.publishedAt},musicSeen)
    val podcastsHaveNews=hasUnreadReleases(podcastReleases.items.map {it.publishedAt},podcastsSeen)
    val season = LocalWrappedSeason.current
    val filterScroll = LocalHomeFilterScroll.current ?: androidx.compose.foundation.lazy.rememberLazyListState()
    val filterDensity = androidx.compose.ui.platform.LocalDensity.current
    LaunchedEffect(selectedFilter, isFollowingOnly) {
        val index = listOf("All", "Music", "Podcasts", "Audiobooks", "Wrapped").indexOf(selectedFilter).coerceAtLeast(0)
        if (selectedFilter == "All") filterScroll.animateScrollToItem(0)
        else {
            androidx.compose.runtime.withFrameNanos { }
            val layout = androidx.compose.runtime.snapshotFlow { filterScroll.layoutInfo }.first { it.viewportSize.width > 0 && it.visibleItemsInfo.isNotEmpty() }
            val item = layout.visibleItemsInfo.firstOrNull { it.index == index }
            if (item != null) {
                val centerOffset = (layout.viewportStartOffset + layout.viewportEndOffset - item.size) / 2f
                filterScroll.animateScrollBy(item.offset - centerOffset,
                    androidx.compose.animation.core.tween(440, easing = androidx.compose.animation.core.FastOutSlowInEasing))
            } else {
                val estimatedWidth = with(filterDensity) { 220.dp.roundToPx() }
                val offset = -((layout.viewportSize.width - estimatedWidth).coerceAtLeast(0) / 2)
                filterScroll.animateScrollToItem(index, offset)
            }
        }
    }
    LaunchedEffect(followingArtists,subscriptions) { homeViewModel.refreshFollowedReleases() }
    LaunchedEffect(artistFollowRevision) {
        if(artistFollowRevision>0) { kotlinx.coroutines.delay(200);homeViewModel.refreshFollowedArtists() }
    }
    val newsLifecycle=androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(newsLifecycle) {
        newsLifecycle.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while(true) {homeViewModel.refreshFollowedReleases();kotlinx.coroutines.delay(2*60_000L)}
        }
    }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        com.music.spotui.data.api.ProfileCache.ensure(context)
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(AppBackground.toArgb()))
            .padding(top = 14.dp, bottom = 10.dp),
    ) {
        val avatarUrl = com.music.spotui.data.api.ProfileCache.imageUrl
        val initial = com.music.spotui.data.api.ProfileCache.name
            ?.trim()?.firstOrNull()?.uppercase() ?: "•"
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .padding(start = 16.dp)
                .size(34.dp)
                .clip(CircleShape)
                .background(Color(0xFFE8622C))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { navController.navigate(Routes.Settings.route) },
        ) {
            if (avatarUrl != null) {
                GlideImage(
                    model = avatarUrl,
                    contentScale = ContentScale.Crop,
                    contentDescription = uiLocalized("Profile"),
                    modifier = Modifier.size(34.dp),
                )
            } else {
                Text(
                    text = initial,
                    color = Color.Black,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        if (isPodcastsLoading) {
            Box(
                modifier = Modifier
                    .padding(start = 8.dp)
                    .size(22.dp),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    color = Color(0xFF1DB954),
                    strokeWidth = 2.dp
                )
            }
        }
        LazyRow(
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp),
            state = filterScroll,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f),
        ) {
            val filters = listOf("All", "Music", "Podcasts", "Audiobooks")
            items(filters.size) { i ->
                val label = filters[i]
                when (label) {
                    "All" -> {
                        val isSel = selectedFilter == "All"
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(if (isSel) Color(0xFF64D36D) else Color(0xFF2A2A2A))
                                .clickable { onResetFilters() }
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.filter_all),
                                color = if (isSel) Color.Black else Color.White,
                                fontSize = 14.sp,
                                fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                            )
                        }
                    }
                    "Music" -> {
                        val isSel = selectedFilter == "Music"
                        if (isSel) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .zIndex(2f)
                                        .releaseNewsBorder(musicHasNews, MusicNewsColor).clip(RoundedCornerShape(50))
                                        .background(Color(0xFF64D36D))
                                        .clickable { onResetFilters() }
                                        .padding(horizontal = 16.dp, vertical = 8.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.filter_music),
                                        color = Color.Black,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .zIndex(1f)
                                        .offset(x = (-16).dp)
                                        .clip(RoundedCornerShape(topEndPercent = 50, bottomEndPercent = 50, topStartPercent = 0, bottomStartPercent = 0))
                                        .background(if (isFollowingOnly) Color(0xFF59B861) else Color(0xFF2A2A2A))
                                        .clickable { onToggleFollowing() }
                                        .padding(start = 24.dp, end = 16.dp, top = 8.dp, bottom = 8.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.following),
                                        color = if (isFollowingOnly) Color.Black else Color.White,
                                        fontSize = 14.sp,
                                        fontWeight = if (isFollowingOnly) FontWeight.Bold else FontWeight.Medium
                                    )
                                }
                            }
                        } else {
                            Box(
                                modifier = Modifier
                                    .releaseNewsBorder(musicHasNews, MusicNewsColor).clip(RoundedCornerShape(50))
                                    .background(Color(0xFF2A2A2A))
                                    .clickable { onSelectFilter("Music") }
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.filter_music),
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                    "Podcasts" -> {
                        val isSel = selectedFilter == "Podcasts"
                        if (isSel) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .zIndex(2f)
                                        .releaseNewsBorder(podcastsHaveNews, PodcastNewsColor).clip(RoundedCornerShape(50))
                                        .background(Color(0xFF64D36D))
                                        .clickable { onResetFilters() }
                                        .padding(horizontal = 16.dp, vertical = 8.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.filter_podcasts),
                                        color = Color.Black,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .zIndex(1f)
                                        .offset(x = (-16).dp)
                                        .clip(RoundedCornerShape(topEndPercent = 50, bottomEndPercent = 50, topStartPercent = 0, bottomStartPercent = 0))
                                        .background(if (isFollowingOnly) Color(0xFF59B861) else Color(0xFF2A2A2A))
                                        .clickable { onToggleFollowing() }
                                        .padding(start = 24.dp, end = 16.dp, top = 8.dp, bottom = 8.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.following),
                                        color = if (isFollowingOnly) Color.Black else Color.White,
                                        fontSize = 14.sp,
                                        fontWeight = if (isFollowingOnly) FontWeight.Bold else FontWeight.Medium
                                    )
                                }
                            }
                        } else {
                            Box(
                                modifier = Modifier
                                    .releaseNewsBorder(podcastsHaveNews, PodcastNewsColor).clip(RoundedCornerShape(50))
                                    .background(Color(0xFF2A2A2A))
                                    .clickable { onSelectFilter("Podcasts") }
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.filter_podcasts),
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                    "Audiobooks" -> {
                        val isSel = selectedFilter == "Audiobooks"
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(if (isSel) Color(0xFF64D36D) else Color(0xFF2A2A2A))
                                .clickable {
                                    if (isSel) onResetFilters() else onSelectFilter("Audiobooks")
                                }
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.filter_audiobooks),
                                color = if (isSel) Color.Black else Color.White,
                                fontSize = 14.sp,
                                fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                            )
                        }
                    }
                }
            }
            if (season != null) item(key = "annual_wrapped") {
                val selected = selectedFilter == "Wrapped"
                Box(Modifier.releaseNewsBorder(!selected, Color(0xFF469DFF), wrapped = true)
                    .clip(RoundedCornerShape(50))
                    .then(if (selected) Modifier.background(Brush.linearGradient(listOf(
                        Color(0xFF9372FF), Color(0xFFFFDC84), Color(0xFFBFA6FF), Color(0xFF83E6EF)
                    ))) else Modifier)
                    .clickable { if (selected) onResetFilters() else onSelectFilter("Wrapped") }
                    .padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text("Wrapped", color = if (selected) Color.Black else Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@OptIn(ExperimentalGlideComposeApi::class)
@Composable
private fun HomeMusicFeedContent(
    navController: NavController,
    homeViewModel: HomeViewModel,
    feed: HomeFeedModel?,
    albumsList: List<AlbumsModel>,
    artistsList: List<ArtistsModel>,
    songsList: List<SongsModel>,
    followedArtists: List<ArtistsModel>,
    selectedFilter: String,
    isFollowingOnly: Boolean,
    onTrackOptions: (SongsModel) -> Unit = {},
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val playerViewModel: PlayerViewModel = hiltViewModel()

    val followedNames = remember(followedArtists) { followedArtists.map { it.name.lowercase().trim() }.toSet() }
    val followingMusic by homeViewModel.followedMusicReleases.collectAsState()
    val followingAlbums=followingMusic.items.map {it.album}
    LaunchedEffect(isFollowingOnly) {
        if(isFollowingOnly && !homeViewModel.followedMusicReleases.value.loading)
            homeViewModel.refreshFollowedReleases(force=true,kind=ReleaseKind.MUSIC)
    }
    LaunchedEffect(isFollowingOnly, followingMusic.items) {
        if (isFollowingOnly && followingMusic.items.isNotEmpty())
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.music.spotui.data.preferences.markReleasesChecked(context, ReleaseKind.MUSIC,
                    followingMusic.items.maxOf { it.publishedAt })
            }
    }

    val filteredAlbums = remember(albumsList, isFollowingOnly, followedNames) {
        if (!isFollowingOnly || followedNames.isEmpty()) albumsList
        else albumsList.filter { album ->
            followedNames.any { fName -> album.artists.lowercase().contains(fName) }
        }
    }

    val filteredArtists = remember(artistsList, followedArtists, isFollowingOnly) {
        if (!isFollowingOnly) artistsList
        else followedArtists
    }

    val filteredSongs = remember(songsList, isFollowingOnly, followedNames) {
        if (!isFollowingOnly || followedNames.isEmpty()) songsList
        else songsList.filter { song ->
            followedNames.any { fName -> song.singer.lowercase().contains(fName) }
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(Color(AppBackground.toArgb()))) {
        HomeHeaderRow(
                navController = navController,
                selectedFilter = selectedFilter,
                isFollowingOnly = isFollowingOnly,
                onSelectFilter = { homeViewModel.setSelectedFilter(it) },
                onToggleFollowing = { homeViewModel.toggleFollowing() },
                onResetFilters = { homeViewModel.resetFilters() }
            )
        FollowingRefreshContainer(enabled=isFollowingOnly,refreshing=followingMusic.loading,
            onRefresh={homeViewModel.refreshFollowedReleases(force=true,kind=ReleaseKind.MUSIC)},
            modifier=Modifier.fillMaxWidth().weight(1f)) {
        LazyColumn(modifier=Modifier.fillMaxSize().background(Color(AppBackground.toArgb()))) {
        if (isFollowingOnly) {
            // ── Spotify "Latest releases" Feed ──
            item {
                Text(
                    text = uiLocalized("Latest updates"),
                    color = Color.White,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(16.dp, 16.dp, 16.dp, 12.dp)
                )
            }

            item {
                followingMusic.error?.let {Text(uiLocalized(it),color=Color.Gray,modifier=Modifier.padding(16.dp))}
                if(!followingMusic.loading && followingAlbums.isEmpty())Text(uiLocalized("No recent releases from followed artists."),
                    color=Color.Gray,modifier=Modifier.padding(16.dp))
            }
            if (followingAlbums.isNotEmpty()) {
                items(followingAlbums.size) { i ->
                    val album = followingAlbums[i]
                    LatestReleaseCard(
                        album = album,
                        navController = navController,
                        homeViewModel = homeViewModel,
                        playerViewModel = playerViewModel
                    )
                }
            }

            if (filteredArtists.isNotEmpty()) {
                item {
                    HomeArtists(artists = filteredArtists, navController = navController)
                }
            }
        } else {
            // ── Standard Music Feed ──
            val gridItems = feed?.sections?.firstOrNull()?.items.orEmpty().take(8)
            if (gridItems.isNotEmpty()) {
                item {
                    HomeShortcutGrid(navController, gridItems)
                }
            }
            if (filteredSongs.isNotEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.top_songs),
                        color = Color.White,
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(16.dp, 16.dp, 16.dp, 8.dp)
                    )
                }
                val topList = filteredSongs.take(10)
                items(topList.size) { i ->
                    val song = topList[i]
                    HomeSongRow(
                        song = song,
                        onPlay = {
                            playerViewModel.updateQueue(topList, startSongId = song.id, sourceName = context.getString(R.string.top_songs))
                            playerViewModel.updateSongState(song.coverUri, song.title, song.singer,
                                true, song.id, 0, song.album)
                            SongPlayer.playSong(song.url, context, "song/${song.id}")
                        },
                        onLongClick = {
                            onTrackOptions(song)
                        },
                    )
                }
            }

            if (filteredAlbums.isNotEmpty()) {
                item {
                    HomeAlbums(album = filteredAlbums, navController = navController)
                }
            }

            if (filteredArtists.isNotEmpty()) {
                item {
                    HomeArtists(artists = filteredArtists, navController = navController)
                }
            }
        }

        item { Spacer(modifier = Modifier.height(160.dp)) }
    }
    }
    } // fixed Home header

}

@OptIn(ExperimentalGlideComposeApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun LatestReleaseCard(
    album: AlbumsModel,
    navController: NavController,
    homeViewModel: HomeViewModel,
    playerViewModel: PlayerViewModel
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var isSaved by remember(album.spotifyAlbumId) { mutableStateOf(com.music.spotui.data.api.AlbumLibrary.cached(context,album.spotifyAlbumId,album.id)) }
    var showBottomSheet by remember { mutableStateOf(false) }
    var isPlayingLoading by remember { mutableStateOf(false) }

    val toggleSave = {
        scope.launch {
        val next=!isSaved
        if(com.music.spotui.data.api.AlbumLibrary.setSaved(context,album.spotifyAlbumId,album.id,next)) {
        isSaved=next
        if (next) {
            OfflineCollectionsPref.saveCollection(
                context = context,
                id = "album:${album.name}|${album.artists}",
                name = album.name,
                coverUri = album.coverUri,
                artists = album.artists,
                isPlaylist = false,
                songs = emptyList()
            )
            Toast.makeText(context, "Added to Your Library", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, "Removed from Your Library", Toast.LENGTH_SHORT).show()
        }
        }
        }
    }

    val playRelease = {
        if (!isPlayingLoading) {
            isPlayingLoading = true
            scope.launch {
                try {
                    var played = false
                    homeViewModel.getAlbumSongs(album.name, album.artists).collect { res ->
                        if (!played && res is Response.Success && !res.data.isNullOrEmpty()) {
                            played = true
                            val songs = res.data
                            val song = songs[0]
                            playerViewModel.updateQueue(songs)
                            playerViewModel.updateSongState(
                                song.coverUri,
                                song.title,
                                song.singer,
                                true,
                                song.id,
                                0,
                                album.name
                            )
                            SongPlayer.playSong(song.url, context, "song/${song.id}")
                        }
                    }
                    if (!played) {
                        navController.navigate(albumRoute(album.name, album.artists))
                    }
                } finally {
                    isPlayingLoading = false
                }
            }
        }
    }

    FollowingMusicReleaseCard(album=album,saved=isSaved,loading=isPlayingLoading,
        onOpen={navController.navigate(albumRoute(album.name,album.artists))},
        onMore={showBottomSheet=true},onSave={toggleSave()},onPlay={playRelease()})
    val artistList = remember(album.artists) {
        album.artists.split(",").map { it.trim() }.filter { it.isNotBlank() }
    }
    var showArtistSheet by remember { mutableStateOf(false) }
    if (showArtistSheet) {
        ArtistsSheet(
            artistNames = artistList,
            context = context,
            onDismiss = { showArtistSheet = false },
            navController = navController,
        )
    }

    if (showBottomSheet) {
        ModalBottomSheet(
            onDismissRequest = { showBottomSheet = false },
            containerColor = Color(0xFF1E1E1E),
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
            ) {
                Text(
                    text = album.name,
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = album.artists,
                    color = Color(0xFFB3B3B3),
                    fontSize = 14.sp,
                    modifier = Modifier.padding(bottom = 16.dp)
                )

                // Option 1: Go to album
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            showBottomSheet = false
                            navController.navigate(albumRoute(album.name, album.artists))
                        }
                        .padding(vertical = 12.dp, horizontal = 8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = uiLocalized("Go to album"),
                        tint = Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Text(text = stringResource(R.string.go_to_album), color = Color.White, fontSize = 15.sp)
                }

                // Option 2: Go to artist
                if (album.artists.isNotBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                showBottomSheet = false
                                if (artistList.size == 1) {
                                    navController.navigate(artistRoute(artistList[0]))
                                } else if (artistList.size > 1) {
                                    showArtistSheet = true
                                }
                            }
                            .padding(vertical = 12.dp, horizontal = 8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Person,
                            contentDescription = uiLocalized("Go to artist"),
                            tint = Color.White,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(14.dp))
                        Text(text = stringResource(R.string.go_to_artist), color = Color.White, fontSize = 15.sp)
                    }
                }

                // Option 3: Save to library
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            showBottomSheet = false
                            toggleSave()
                        }
                        .padding(vertical = 12.dp, horizontal = 8.dp)
                ) {
                    Icon(
                        imageVector = if (isSaved) Icons.Default.CheckCircle else Icons.Default.AddCircleOutline,
                        contentDescription = uiLocalized("Save album"),
                        tint = if (isSaved) Color(0xFF64D36D) else Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Text(
                        text = if (isSaved) stringResource(R.string.remove_from_library) else stringResource(R.string.save_to_library),
                        color = Color.White,
                        fontSize = 15.sp
                    )
                }

                // Option 4: Share
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            showBottomSheet = false
                            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                putExtra(Intent.EXTRA_TEXT, "Check out ${album.name} by ${album.artists} on Spotidroid!")
                                type = "text/plain"
                            }
                            context.startActivity(Intent.createChooser(sendIntent, "Share Release"))
                        }
                        .padding(vertical = 12.dp, horizontal = 8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Share,
                        contentDescription = uiLocalized("Share"),
                        tint = Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Text(text = stringResource(R.string.share_release), color = Color.White, fontSize = 15.sp)
                }

                Spacer(modifier = Modifier.height(20.dp))
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalGlideComposeApi::class)
@Composable
private fun HomeSongRow(
    song: SongsModel,
    onPlay: () -> Unit,
    onLongClick: () -> Unit = {},
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 5.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF181818))
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onLongClick = onLongClick,
                onClick = onPlay,
            )
            .padding(8.dp)
    ) {
        GlideImage(
            model = com.music.spotui.ui.components.rememberSongArtwork(song),
            contentDescription = song.title,
            contentScale = ContentScale.Crop,
            loading = placeholder(R.drawable.placeholder),
            failure = placeholder(R.drawable.placeholder),
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(4.dp))
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = song.title,
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
            Spacer(modifier = Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                com.music.spotui.ui.components.DownloadedSongIndicator(song.id)
                com.music.spotui.ui.components.SongExplicitBadge(song)
                Text(
                    text = song.singer,
                    color = Color(0xFFB3B3B3),
                    fontSize = 12.sp,
                    maxLines = 1
                )
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(Color(0xFF1ED760))
        ) {
            Icon(
                imageVector = Icons.Default.PlayArrow,
                contentDescription = uiLocalized("Play"),
                tint = Color.Black,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@OptIn(ExperimentalGlideComposeApi::class)
@Composable
private fun HomePodcastsFeedContent(
    navController: NavController,
    homeViewModel: HomeViewModel,
    podcastFeedResult: Response<com.music.spotui.data.entity.PodcastFeedModel>,
    isLoading: Boolean,
    selectedFilter: String,
    isFollowingOnly: Boolean,
    onTrackOptions: (SongsModel) -> Unit = {},
) {
    if(isFollowingOnly) {
        FollowingPodcastEpisodesContent(homeViewModel,navController) {
            HomeHeaderRow(navController,selectedFilter,isFollowingOnly,
                onSelectFilter={homeViewModel.setSelectedFilter(it)},onToggleFollowing={homeViewModel.toggleFollowing()},
                onResetFilters={homeViewModel.resetFilters()})
        }
        return
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    val resumePlayer: PlayerViewModel = hiltViewModel()

    val feed = (podcastFeedResult as? Response.Success)?.data
    val sections = remember(feed) { feed?.sections.orEmpty().map { section ->
        section.copy(shows=section.shows.filter {it.id.isNotBlank() && it.name.isNotBlank()}.distinctBy {it.id},
            episodes=section.episodes.filter {it.url.isNotBlank()}.distinctBy {com.music.spotui.data.preferences.PodcastResumeStore.episodeKey(it.url)})
    }.filter { it.shows.isNotEmpty() || it.episodes.isNotEmpty() } }
    val podcastListState = androidx.compose.foundation.lazy.rememberLazyListState()
    val previewAllowed by remember {
        androidx.compose.runtime.derivedStateOf {
            !podcastListState.isScrollInProgress && podcastListState.layoutInfo.let {layout->
                layout.visibleItemsInfo.any {item->
                    item.key=="podcasts_continue_listening" &&
                        (minOf(item.offset+item.size,layout.viewportEndOffset)-maxOf(item.offset,layout.viewportStartOffset))>=
                        minOf(item.size,layout.viewportEndOffset-layout.viewportStartOffset)*0.65f
                }
            }
        }
    }

    val followRevision by com.music.spotui.data.preferences.SubscribedPodcastPref.revision.collectAsState()
    val subscribedPodcasts = remember(isFollowingOnly, followRevision) {
        if (isFollowingOnly) com.music.spotui.data.preferences.SubscribedPodcastPref.getSubscribedPodcasts(context)
        else emptyList()
    }

    // If a followed podcast has no durable cover, query the original YouTube show
    // again (off the UI thread). Updates to preferences automatically redraw this list.
    // Each lookup is time-limited and the repository bounds concurrency/backoff.
    LaunchedEffect(isFollowingOnly, subscribedPodcasts.map { it.id }) {
        if (isFollowingOnly) {
            subscribedPodcasts.forEach { podcast ->
                launch(kotlinx.coroutines.Dispatchers.IO) {
                    com.music.spotui.data.preferences.SubscribedPodcastPref.recoverMissingCover(
                        context.applicationContext, podcast
                    )
                }
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(Color(AppBackground.toArgb()))) {
        HomeHeaderRow(
                navController = navController,
                selectedFilter = selectedFilter,
                isFollowingOnly = isFollowingOnly,
                onSelectFilter = { homeViewModel.setSelectedFilter(it) },
                onToggleFollowing = { homeViewModel.toggleFollowing() },
                onResetFilters = { homeViewModel.resetFilters() }
            )
        LazyColumn(
        state = podcastListState,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 140.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
            .background(Color(AppBackground.toArgb()))
    ) {

        item {
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp, 16.dp, 16.dp, 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = if (isFollowingOnly) uiLocalized("Podcasts que sigues") else uiLocalized("Podcasts y categorías"),
                    color = Color.White,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                if (!isFollowingOnly && !isLoading) {
                    Text(
                        text = uiLocalized("Actualizar"),
                        color = Color(0xFF1ED760),
                        fontSize = 13.sp,
                        modifier = Modifier.clickable { homeViewModel.retryPodcasts() }.padding(6.dp)
                    )
                }
            }
        }

        // This is collected inside its own composable so one-second progress ticks
        // never recompose the entire remote podcast feed or reset its scroll state.
        if (!isFollowingOnly) {
            item(key = "podcasts_continue_listening") {
                ContinueListeningCarousel(
                    navController = navController,
                    resumePlayer = resumePlayer,
                    onTrackOptions = onTrackOptions,
                    previewAllowed = previewAllowed,
                )
            }
        }

        if (isFollowingOnly) {
            if (subscribedPodcasts.isEmpty()) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 32.dp, vertical = 40.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = uiLocalized("No sigues ningún podcast aún"),
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = uiLocalized("Busca tus programas favoritos y entra a su pantalla para pulsar 'Seguir'."),
                            color = Color.Gray,
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            } else {
                item {
                    Text(
                        text = uiLocalized("Siguiendo"),
                        color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(16.dp, 12.dp, 16.dp, 8.dp)
                    )
                    LazyRow(
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(subscribedPodcasts.size, key = { index -> subscribedPodcasts[index].id }) { i ->
                            val show = subscribedPodcasts[i]
                            var imageRevision by remember(show.id) { mutableStateOf(0) }
                            LaunchedEffect(show.id, show.coverUri) {
                                if (!com.music.spotui.ui.notification.PodcastCover.hasSavedShowCover(context, show.id) &&
                                    show.coverUri.isNotBlank()
                                ) {
                                    com.music.spotui.ui.notification.PlaybackArtwork.ensure(
                                        context.applicationContext,
                                        com.music.spotui.ui.notification.PodcastCover.showArtworkKey(show.id),
                                        show.coverUri
                                    ) { imageRevision++ }
                                }
                            }
                            val imageUri = remember(show.id, show.coverUri, imageRevision) {
                                com.music.spotui.ui.notification.PodcastCover.preferredShowUri(
                                    context, show.id, show.coverUri
                                )
                            }
                            PodcastCatalogueCard(show = show.copy(coverUri = imageUri),
                                onClick = { navController.navigate(showRoute(show.id, show.name)) })
                        }
                    }
                }
            }
        } else {
            // Never show permanent skeletons for unresolved or invalid search results.
            val displaySections = sections
            if (displaySections.isEmpty()) {
                item {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 42.dp, horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        if (isLoading) {
                            CircularProgressIndicator(color = Color(0xFF1ED760), modifier = Modifier.size(28.dp))
                            Spacer(Modifier.height(14.dp))
                            Text(uiLocalized("Cargando podcast…"), color = Color(0xFFB3B3B3), fontSize = 14.sp)
                        } else {
                            Text(uiLocalized("No se han encontrado podcasts disponibles"), color = Color.White, fontSize = 15.sp)
                            Spacer(Modifier.height(8.dp))
                            Text(uiLocalized("Comprueba tu conexión y vuelve a intentarlo."), color = Color.Gray, fontSize = 12.sp)
                            Spacer(Modifier.height(14.dp))
                            Text(
                                uiLocalized("Reintentar"),
                                color = Color(0xFF1ED760),
                                modifier = Modifier.clickable { homeViewModel.retryPodcasts() }.padding(10.dp)
                            )
                        }
                    }
                }
            }

            items(displaySections.size, key = { idx -> "podcast:${displaySections[idx].title}:"+displaySections.take(idx).count {it.title==displaySections[idx].title} }, contentType={"podcast_section"}) { idx ->
                val sec = displaySections[idx]
                Column(modifier = Modifier.padding(bottom = 24.dp)) {
                    Text(
                        text = sec.title,
                        color = Color.White,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(16.dp, 8.dp, 16.dp, 10.dp)
                    )

                    if (sec.shows.isNotEmpty()) {
                        LazyRow(
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            items(sec.shows.size, key = { i -> sec.shows[i].id }) { i ->
                                val show = sec.shows[i]
                                PodcastCatalogueCard(show = show,
                                    onClick = { navController.navigate(showRoute(show.id, show.name)) })
                            }
                        }
                    } else {
                        LazyRow(contentPadding=PaddingValues(horizontal=16.dp),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                            items(sec.episodes.size,key={sec.episodes[it].url},contentType={"podcast_episode"}) {episodeIndex->
                                val episode=sec.episodes[episodeIndex]
                                Column(Modifier.width(232.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xFF181818))
                                    .clickable {
                                        resumePlayer.updateQueue(sec.episodes,startSongId=episode.id,sourceName=sec.title)
                                        val selected=resumePlayer.queue.value.indexOfFirst {it.url==episode.url}.coerceAtLeast(0)
                                        resumePlayer.updateSongState(episode.coverUri,episode.title,episode.singer,true,episode.id,selected,episode.album)
                                        SongPlayer.playSong(episode.url,context,"song/${episode.id}")
                                    }.padding(12.dp)) {
                                    com.music.spotui.ui.components.EpisodeArtwork(episode,Modifier.fillMaxWidth().aspectRatio(16f/9f))
                                    Spacer(Modifier.height(10.dp))
                                    Text(episode.title,color=Color.White,fontSize=14.sp,fontWeight=FontWeight.SemiBold,maxLines=2,minLines=2,overflow=TextOverflow.Ellipsis)
                                    Text(episode.album.ifBlank {episode.singer},color=Color(0xFFB3B3B3),fontSize=12.sp,maxLines=1)
                                }
                            }
                        }
                    }
                }
            }
        }


    }
    } // fixed Home header

}

/** Independent state collection: remote cards/rows do not re-render on each progress tick. */
@Composable
private fun ContinueListeningCarousel(
    navController: NavController,
    resumePlayer: PlayerViewModel,
    onTrackOptions: (SongsModel) -> Unit,
    previewAllowed: Boolean = true,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val foregroundBusy = resumePlayer.isResolving.value || resumePlayer.isBuffering.value
    val rowState = androidx.compose.foundation.lazy.rememberLazyListState()
    val activePreviewIndex by remember {
        androidx.compose.runtime.derivedStateOf {
            if (rowState.isScrollInProgress) -1 else {
                val layout = rowState.layoutInfo
                val middle = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
                layout.visibleItemsInfo.minByOrNull { kotlin.math.abs(it.offset + it.size / 2 - middle) }?.index ?: -1
            }
        }
    }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.music.spotui.data.preferences.PodcastResumeStore.ensureLoaded(context)
        }
    }
    var settled by remember {mutableStateOf(false)}
    LaunchedEffect(previewAllowed,rowState.isScrollInProgress) {
        settled=false
        if(previewAllowed && !rowState.isScrollInProgress) {kotlinx.coroutines.delay(300);settled=true}
    }
    val pendingKeys by com.music.spotui.data.preferences.PodcastResumeStore.visibleKeys.collectAsState()
    Column(modifier = Modifier.padding(bottom = 24.dp)) {
        Text(
            text = uiLocalized("Seguir escuchando"), color = Color.White,
            fontSize = 21.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp)
        )
        if (pendingKeys.isEmpty()) {
            Text(
                text = uiLocalized("Los episodios que dejes a medias aparecerán aquí."),
                color = Color(0xFFB3B3B3), fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
            )
        } else {
            LazyRow(
                state = rowState,
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                items(pendingKeys.size, key = { index -> pendingKeys[index] }) { index ->
                    val key = pendingKeys[index]
                    val entryFlow=remember(key) {com.music.spotui.data.preferences.PodcastResumeStore.observeEpisode(key)}
                    val observed=entryFlow.collectAsState()
                    val episode by remember(key) {derivedStateOf {observed.value?.episode}}
                    if(episode==null)return@items
                    val currentEntry=remember(episode) {entryFlow.value}?:return@items
                    ContinuePodcastCard(
                        entry = currentEntry,
                        autoPreview = settled && !foregroundBusy && index == activePreviewIndex,
                        previewAllowed = previewAllowed && !rowState.isScrollInProgress && !foregroundBusy,
                        onPlay = play@{
                            val latest=entryFlow.value?:return@play
                            val episode = latest.episode
                            val knownShow = com.music.spotui.providers.PodcastProvider.knownShowForEpisode(episode.url)
                            val showId = knownShow?.first.orEmpty()
                            val showName = knownShow?.second?.ifBlank { episode.album.ifBlank { episode.singer } } ?: episode.album.ifBlank { episode.singer }

                            resumePlayer.updateQueue(listOf(episode), isManualEdit = true)
                            resumePlayer.updateSongState(episode.coverUri, episode.title, episode.singer,
                                true, episode.id, 0, episode.album)
                            com.music.spotui.ui.notification.PodcastCover.preserve(context, episode)
                            SongPlayer.setRestorePoint(episode.url, latest.positionMs)
                            SongPlayer.playSong(episode.url, context, "song/${episode.id}")
                            if (showId.isNotBlank()) scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                kotlinx.coroutines.delay(500L)
                                while (SongPlayer.isPreparingTrack()) kotlinx.coroutines.delay(200L)
                                val episodes = runCatching {
                                    com.music.spotui.providers.PodcastProvider.getShowEpisodes(showId, showName)
                                }.getOrDefault(emptyList())
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                    if (episodes.isNotEmpty() && resumePlayer.currentSongId.value == episode.id &&
                                        resumePlayer.queue.value.singleOrNull()?.url == episode.url) {
                                        resumePlayer.updateQueue((listOf(episode) + episodes).distinctBy { it.url }, isManualEdit = true)
                                    }
                                }
                            }
                        },
                        onShowClick = {
                            val episode = currentEntry.episode
                            val knownShow = com.music.spotui.providers.PodcastProvider.knownShowForEpisode(episode.url)
                            val showId = knownShow?.first.orEmpty()
                            val showName = knownShow?.second?.ifBlank { episode.album.ifBlank { episode.singer } } ?: episode.album.ifBlank { episode.singer }
                            if (showId.isNotBlank()) {
                                navController.navigate(showRoute(showId, showName))
                            }
                        },
                        onAdd = { resumePlayer.addToQueue(currentEntry.episode) },
                        onOptions = { onTrackOptions(currentEntry.episode) },
                        onMarkSeen = {
                            com.music.spotui.data.preferences.PodcastResumeStore.markAsSeen(
                                context, currentEntry.episode.url)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun ContinuePodcastCard(entry:com.music.spotui.data.preferences.PodcastResumeEntry,autoPreview:Boolean,
    previewAllowed:Boolean=true,onPlay:()->Unit,onShowClick:()->Unit,onAdd:()->Unit,onOptions:()->Unit,onMarkSeen:()->Unit) {
    com.music.spotui.ui.components.RecentPodcastCard(entry,autoPreview,previewAllowed,onPlay,onShowClick,onAdd,onOptions,onMarkSeen)
}

@OptIn(ExperimentalGlideComposeApi::class)
@Composable
private fun HomeAudiobooksFeedContent(
    navController: NavController,
    homeViewModel: HomeViewModel,
    audiobooksResult: Response<com.music.spotui.data.entity.SearchResults>,
    selectedFilter: String,
) {
    val searchResults = (audiobooksResult as? Response.Success)?.data
    val albums = searchResults?.albums.orEmpty()

    Column(modifier = Modifier.fillMaxSize().background(Color(AppBackground.toArgb()))) {
        HomeHeaderRow(
            navController = navController,
            selectedFilter = selectedFilter,
            isFollowingOnly = false,
            onSelectFilter = { homeViewModel.setSelectedFilter(it) },
            onToggleFollowing = { homeViewModel.toggleFollowing() },
            onResetFilters = { homeViewModel.resetFilters() }
        )
        LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
            .background(Color(AppBackground.toArgb()))
    ) {

        item {
            Text(
                text = stringResource(R.string.audiobooks_and_stories),
                color = Color.White,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(16.dp, 16.dp, 16.dp, 8.dp)
            )
        }

        if (albums.isNotEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.popular_audiobooks),
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(16.dp, 12.dp, 16.dp, 8.dp)
                )
                LazyRow(
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(albums.size) { i ->
                        val ab = albums[i]
                        Column(
                            modifier = Modifier
                                .width(140.dp)
                                .clickable {
                                    navController.navigate(albumRoute(ab.name, ab.artists))
                                }
                        ) {
                            GlideImage(
                                model = ab.coverUri,
                                contentDescription = ab.name,
                                contentScale = ContentScale.Crop,
                                loading = placeholder(R.drawable.placeholder),
                                failure = placeholder(R.drawable.placeholder),
                                modifier = Modifier
                                    .size(140.dp)
                                    .clip(RoundedCornerShape(8.dp))
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = ab.name,
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                            Text(
                                text = ab.artists.ifBlank { "Audiobook" },
                                color = Color(0xFFB3B3B3),
                                fontSize = 11.sp,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        if (audiobooksResult is Response.Loading && albums.isEmpty()) {
            item {
                Loader()
            }
        }

        item { Spacer(modifier = Modifier.height(160.dp)) }
    }
    } // fixed Home header

}

@OptIn(ExperimentalGlideComposeApi::class)
@Composable
private fun HomeShortcutGrid(navController: NavController, items: List<HomeItem>) {
    Column(modifier = Modifier.padding(8.dp, 4.dp)) {
        items.chunked(2).forEach { rowItems ->
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp, 4.dp),
            ) {
                rowItems.forEach { item ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color(GridBackground.toArgb()))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { onHomeItemClick(navController, item) },
                    ) {
                        GlideImage(
                            modifier = Modifier.size(48.dp),
                            contentScale = ContentScale.Crop,
                            model = item.imageUrl,
                            loading = placeholder(R.drawable.placeholder),
                            failure = placeholder(R.drawable.placeholder),
                            contentDescription = "",
                        )
                        Text(
                            text = item.name,
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            modifier = Modifier.padding(8.dp, 4.dp),
                        )
                    }
                }
                if (rowItems.size == 1) Spacer(modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun HomeFeedSection(navController: NavController, section: HomeSection) {
    val language = com.music.spotui.data.preferences.SpotidroidLanguage.current
    Text(
        text = com.music.spotui.util.localizedHomeLabel(section.title, language),
        color = Color.White,
        fontSize = 21.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(16.dp, 20.dp, 16.dp, 4.dp),
    )
    LazyRow(contentPadding = androidx.compose.foundation.layout.PaddingValues(10.dp, 0.dp)) {
        items(section.items.size) { i ->
            HomeFeedCard(section.items[i]) { onHomeItemClick(navController, section.items[i]) }
        }
    }
}

@OptIn(ExperimentalGlideComposeApi::class)
@Composable
private fun HomeFeedCard(item: HomeItem, onClick: () -> Unit) {
    val isArtist = item is HomeItem.Artist
    val subtitle = when (item) {
        is HomeItem.Album -> item.subtitle
        is HomeItem.Playlist -> item.subtitle
        is HomeItem.Artist -> "Artist"
    }
    val language = com.music.spotui.data.preferences.SpotidroidLanguage.current
    Column(
        horizontalAlignment = if (isArtist) Alignment.CenterHorizontally else Alignment.Start,
        modifier = Modifier
            .width(150.dp)
            .padding(6.dp)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onClick() },
    ) {
        GlideImage(
            modifier = Modifier
                .size(150.dp)
                .clip(if (isArtist) CircleShape else RoundedCornerShape(8.dp)),
            contentScale = ContentScale.Crop,
            model = item.imageUrl,
            loading = placeholder(R.drawable.placeholder),
            failure = placeholder(R.drawable.placeholder),
            contentDescription = "",
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = item.name,
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            textAlign = if (isArtist) TextAlign.Center else TextAlign.Start,
        )
        Text(
            text = com.music.spotui.util.localizedHomeLabel(subtitle, language),
            color = Color(0xFFB3B3B3),
            fontSize = 11.sp,
            maxLines = 2,
            textAlign = if (isArtist) TextAlign.Center else TextAlign.Start,
        )
    }
}

@RequiresApi(Build.VERSION_CODES.O)
@Composable
fun SumUpHomeScreen(
    navController: NavController,
    albums: List<AlbumsModel>,
    artists: List<ArtistsModel>,
    homeViewModel: HomeViewModel,
    selectedFilter: String,
    isFollowingOnly: Boolean
) {
    Column(modifier = Modifier.fillMaxSize().background(Color(AppBackground.toArgb()))) {
        HomeHeaderRow(
            navController = navController,
            selectedFilter = selectedFilter,
            isFollowingOnly = isFollowingOnly,
            onSelectFilter = { homeViewModel.setSelectedFilter(it) },
            onToggleFollowing = { homeViewModel.toggleFollowing() },
            onResetFilters = { homeViewModel.resetFilters() }
        )
        Column(modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())) {
        GreetingSection()

        if (albums.isNotEmpty()) {
            HomePlaylistGrid(navController, albums)
            HomeAlbums(album = albums, navController)
        }
        if (artists.isNotEmpty()) {
            HomeArtists(artists = artists, navController)
        }
        if (albums.isNotEmpty()) {
            ImageCard(navController, albums)
        }
        }
    }
}

@RequiresApi(Build.VERSION_CODES.O)
@Composable
fun GreetingSection(name : String = "User") {
    val currentHour = LocalTime.now().hour
    val greeting = when {
        currentHour < 12 -> stringResource(R.string.good_morning)
        currentHour < 17 -> stringResource(R.string.good_afternoon)
        else -> stringResource(R.string.good_evening)
    }
    Row(
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.Center) {
            Text(
                text = greeting,
                style = MaterialTheme.typography.headlineSmall,
                color = Color.White,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold
                )
            Text(
                text = stringResource(R.string.have_a_nice_day),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White,
                fontSize = 13.sp
                )
        }
//        Icon(imageVector = Icons.Outlined.Person, contentDescription = uiLocalized("Profile"), tint = Color.White)
    }
}

//@Composable
//fun ChipSection(
//    chip : List<String>
//) {
//    var selectedChip by remember {
//        mutableStateOf(0)
//    }
//    LazyRow{
//        items(chip.size){
//            Box(contentAlignment = Alignment.Center,
//                modifier = Modifier
//                    .padding(15.dp, 0.dp, 0.dp, 0.dp)
//                    .clickable {
//                        selectedChip = it
//                    }
//                    .clip(RoundedCornerShape(50.dp))
//                    .background(
//                        if (selectedChip == it) Color.Green
//                        else Color.Gray
//                    )
//                    .padding(10.dp, 5.dp)
//
//            ){
//                Text(text = chip[it], color = Color.White)
//            }
//        }
//    }
//}

@OptIn(ExperimentalGlideComposeApi::class)
@Composable
fun HomePlaylistGrid(navController: NavController, albums: List<AlbumsModel>) {
    // Use up to 8 albums, but don't assume there are at least 8 (rate-limited /
    // small feeds can return fewer) — that previously caused IndexOutOfBounds.
    val gridAlbums = albums.take(8)

    val chunkedAlbums = gridAlbums.chunked(2)
    Log.d("giveme", chunkedAlbums.toString())
    Column(
        modifier = Modifier
            .padding(0.dp, 10.dp)
    ){
        repeat(chunkedAlbums.size){
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .padding(15.dp, 5.dp, 7.dp, 0.dp)
                    .fillMaxWidth()
            )
            {
                repeat(chunkedAlbums[it].size){ album ->
                    Row(
                        horizontalArrangement = Arrangement.Start,
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .padding(2.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .background(Color(GridBackground.toArgb()))
                            .width(180.dp)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) {
                                val albumModel = chunkedAlbums[it][album]
                                Log.d("check", albumModel.name)
                                navController.navigate(albumRoute(albumModel.name, albumModel.artists))
                            }
                    ) {
                        GlideImage(modifier = Modifier
                            .size(55.dp),
                            contentScale = ContentScale.Crop,
                            model = chunkedAlbums[it][album].coverUri,
                            loading = placeholder(R.drawable.placeholder),
                            failure = placeholder(R.drawable.placeholder),
                            contentDescription = uiLocalized("Profile"))
                        Text(modifier = Modifier.padding(5.dp),
                            text = chunkedAlbums[it][album].name,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )

                    }
                }

            }
        }
    }
}


@OptIn(ExperimentalGlideComposeApi::class)
@Composable
fun HomeAlbums(
    album : List<AlbumsModel>,
    navController: NavController
) {
    val reversedAlbum = album.reversed().dropLast(1)
    Text(modifier = Modifier
        .padding(20.dp, 10.dp, 0.dp, 0.dp),
        text = "Albums",
        color = Color.White,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold)
        LazyRow(modifier = Modifier.padding(6.dp)){
            items(reversedAlbum.size){ album ->
                Box(modifier = Modifier
                    .padding(10.dp)
                    .width(150.dp)
                    .height(195.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        navController.navigate(albumRoute(reversedAlbum[album].name, reversedAlbum[album].artists))
                    }
            ){
                Column(
                    horizontalAlignment = Alignment.Start,
                    ) {

                    GlideImage(modifier = Modifier
                        .size(150.dp),
                        contentScale = ContentScale.Crop,
                        model = reversedAlbum[album].coverUri,
                        loading = placeholder(R.drawable.placeholder),
                        failure = placeholder(R.drawable.placeholder),
                        contentDescription = uiLocalized("Albums"))
                    Text(
                        fontSize = 13.sp,
                        text = reversedAlbum[album].name,
                        textAlign = TextAlign.Center,
                        color = Color.White,
                        fontWeight = FontWeight.Bold)
                    Text(
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center,
                        text = reversedAlbum[album].artists,
                        color = Color.LightGray)
                }

            }
        }
    }
}

@Composable
fun HomeRecentlyPlayed(
    navController: NavController,
    albums : List<String>
) {
    Text(modifier = Modifier
        .padding(20.dp, 10.dp, 0.dp, 0.dp),
        text = "Recently Played",
        color = Color.White,
        fontSize = 23.sp,
        fontWeight = FontWeight.Bold)
    LazyRow(modifier = Modifier.padding(6.dp)){
        items(albums.size){
            Box(modifier = Modifier
                .padding(10.dp)
                .width(130.dp)
                .height(140.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    navController.navigate(Routes.Player.route)
                }
            ){
                Column(horizontalAlignment = Alignment.Start) {
                    Image(modifier = Modifier
                        .size(120.dp)
                        .background(Color.Green),
                        contentScale = ContentScale.Crop,
                        painter = painterResource(id = R.drawable.album),
                        contentDescription = uiLocalized("Albums"))
                    Text(modifier = Modifier.padding(2.dp),
                        text = "Album name",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp)
                }

            }
        }
    }
}

@OptIn(ExperimentalGlideComposeApi::class)
@Composable
fun HomeArtists(
    artists : List<ArtistsModel>,
    navController: NavController
) {
    Text(modifier = Modifier
        .padding(20.dp, 10.dp, 0.dp, 0.dp),
        text = "Best of Artists",
        color = Color.White,
        fontSize = 23.sp,
        fontWeight = FontWeight.Bold)
    LazyRow(modifier = Modifier.padding(6.dp)){
        items(artists.size){artist ->
            Box(modifier = Modifier
                .padding(10.dp)
                .width(150.dp)
                .height(200.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    Log.d("check", artists[artist].name)
                    navController.navigate(artistRoute(artists[artist].name, artists[artist].id))
                }
            ){
                Column(horizontalAlignment = Alignment.Start) {



                    GlideImage(modifier = Modifier
                        .size(150.dp),
                        contentScale = ContentScale.Crop,
                        model = artists[artist].coverUri,
                        loading = placeholder(R.drawable.placeholder),
                        failure = placeholder(R.drawable.placeholder),
                        contentDescription = uiLocalized("Albums"))
                    Text(modifier = Modifier.padding(2.dp),
                        text = "This is ${artists[artist].name}",
                        color = Color.LightGray,
                        fontSize = 11.sp)
                }

            }
        }
    }
}


@OptIn(ExperimentalGlideComposeApi::class)
@Composable
fun ImageCard(
    navController: NavController,
    allAlbums: List<AlbumsModel>,
    modifier: Modifier = Modifier
) {

    val albums = allAlbums.takeLast(3)
    Text(modifier = Modifier
        .padding(20.dp, 10.dp, 0.dp, 0.dp),
        text = "Discover",
        color = Color.White,
        fontSize = 22.sp,
        fontWeight = FontWeight.Bold)
    Column(
        modifier = Modifier.padding(0.dp, 10.dp, 0.dp, 50.dp)
    ) {
        repeat(albums.size) { album ->
            Card(
                shape = RoundedCornerShape(15.dp),
                elevation = CardDefaults.cardElevation(
                    defaultElevation = 5.dp
                ),
                modifier = Modifier
                    .padding(15.dp)
                    .fillMaxWidth()
                    .height(380.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                       navController.navigate(albumRoute(albums[album].name, albums[album].artists))
                    }
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                ) {
                    GlideImage(
                        modifier = Modifier.fillMaxSize(),
                        model = albums[album].coverUri,
                        contentDescription = uiLocalized("artists"),
                        loading = placeholder(R.drawable.placeholder),
                        failure = placeholder(R.drawable.placeholder),
                        contentScale = ContentScale.Crop
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        Color.Transparent,
                                        Color(AppBackground.toArgb())
                                    ),
                                    startY = 150f
                                )
                            )
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(0.dp, 0.dp, 0.dp, 30.dp),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                        Text(
                            text = "Album : ${albums[album].name}",
                            style = TextStyle(color = Color.White, fontSize = 20.sp),
                            textAlign = TextAlign.Center
                        )

                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(160.dp))
    }
}

private fun formatReleaseDate(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isBlank()) return ""

    if (trimmed.contains("ago", ignoreCase = true) || trimmed.matches(Regex("^[A-Z][a-z]{2}\\s+\\d{1,2}$"))) {
        return trimmed
    }

    val parsedDate: java.util.Date? = runCatching {
        val format = when {
            trimmed.contains("T") -> java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
            trimmed.length == 10 && trimmed.contains("-") -> java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            trimmed.length == 4 -> java.text.SimpleDateFormat("yyyy", java.util.Locale.US)
            else -> null
        }
        format?.parse(trimmed)
    }.getOrNull()

    if (parsedDate != null) {
        val diffMs = System.currentTimeMillis() - parsedDate.time
        val diffDays = (diffMs / (1000 * 60 * 60 * 24)).toInt().coerceAtLeast(0)
        return when {
            diffDays == 0 -> "Today"
            diffDays == 1 -> "1 day ago"
            diffDays in 2..6 -> "$diffDays days ago"
            diffDays in 7..13 -> "1 week ago"
            diffDays in 14..27 -> "${diffDays / 7} weeks ago"
            else -> {
                val sdf = java.text.SimpleDateFormat("MMM d", java.util.Locale.US)
                sdf.format(parsedDate)
            }
        }
    }

    return trimmed
}






















@OptIn(ExperimentalGlideComposeApi::class)
@Composable
internal fun PodcastCatalogueCard(show: com.music.spotui.data.entity.PodcastModel, onClick: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    Column(Modifier.width(164.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xFF181818))
        .clickable(onClick = onClick).padding(10.dp)) {
        GlideImage(model = com.music.spotui.ui.notification.PodcastCover.preferredShowUri(context, show.id, show.coverUri),
            contentDescription = show.name, contentScale = ContentScale.Crop,
            loading = placeholder(R.drawable.placeholder), failure = placeholder(R.drawable.placeholder),
            modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(8.dp)))
        Spacer(Modifier.height(10.dp))
        Text(show.name, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis)
        Text(show.publisher.ifBlank { "Podcast" }, color = Color(0xFFB3B3B3), fontSize = 12.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
    }
}

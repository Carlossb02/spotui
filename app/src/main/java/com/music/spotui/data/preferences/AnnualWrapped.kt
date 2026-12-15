package com.music.spotui.data.preferences

import com.music.spotui.data.entity.SongsModel
import java.time.Instant
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

internal fun wrappedYear(date: LocalDate): Int? = date.year.takeIf { date.month == Month.DECEMBER }

internal data class WrappedArtist(val name: String, val genres: List<String>, val image: String)
internal data class WrappedMix(val name: String, val tracks: List<SongsModel>)
internal data class WrappedRow(val title: String, val detail: String, val image: String = "")
internal data class WrappedStory(
    val title: String, val headline: String, val caption: String,
    val image: String = "", val rows: List<WrappedRow> = emptyList(),
    val topSongs: List<String> = emptyList(), val topArtists: List<String> = emptyList(),
    val audio: SongsModel? = null, val trend: List<Int> = emptyList()
)

internal class AnnualWrapped(entries: List<HistoryEntry>, val year: Int, private val zone: ZoneId = ZoneId.systemDefault()) {
    private fun month(entry: HistoryEntry) = Instant.ofEpochMilli(entry.ts).atZone(zone).month
    private val stats = ListeningHistoryStats(entries.filter {
        it.playCount > 0 && Instant.ofEpochMilli(it.ts).atZone(zone).year == year
    })
    private val music = stats.music
    private val songs = music.groupBy { it.recordingKey() }.values
        .map { HistoryRanking(it.maxBy { entry -> entry.ts }.title, it) }
        .sortedWith(compareByDescending<HistoryRanking> { it.plays }.thenBy { it.name })
    val queue = songs.mapNotNull { song ->
        song.entries.filter { it.url.isNotBlank() }.maxByOrNull { it.ts }?.asSong()
    }.take(100)
    private val artists = music.groupBy { it.singer.substringBefore(',').trim().lowercase(Locale.ROOT) }
        .filterKeys { it.isNotBlank() }.map { (_, rows) -> HistoryRanking(rows.first().singer.substringBefore(',').trim(), rows) }
        .sortedWith(compareByDescending<HistoryRanking> { it.plays }.thenBy { it.name })
    private val months = music.groupBy(::month).mapValues { (_, rows) -> rows.sumOf { it.playCount } }
    private fun Month.label() = getDisplayName(TextStyle.FULL, Locale.forLanguageTag("es")).replaceFirstChar { it.uppercase() }
    private fun times(count: Int) = if (count == 1) "1 vez" else "$count veces"

    private fun artistName(entry: HistoryEntry) = entry.singer.substringBefore(',').trim().lowercase(Locale.ROOT)
    private fun HistoryRanking.playable() = entries.filter { it.url.isNotBlank() }.maxByOrNull { it.ts }?.asSong()

    fun mixes(profiles: List<WrappedArtist>): List<WrappedMix> = buildList<WrappedMix> {
        fun mix(name: String, source: List<HistoryRanking>) {
            val tracks = source.asSequence().mapNotNull { it.playable() }.distinctBy { it.url }.take(100).toList()
            if (tracks.isEmpty()) return
            if (isNotEmpty()) {
                if (tracks.size < 5) return
                val ids = tracks.mapTo(hashSetOf()) { it.url }
                if (any { other ->
                    val shared = other.tracks.count { it.url in ids }
                    shared * 5 >= 4 * (ids.size + other.tracks.size - shared)
                }) return
            }
            add(WrappedMix(name, tracks))
        }
        if (queue.isEmpty()) return@buildList
        mix("Tus canciones más escuchadas en $year", songs)
        artists.firstOrNull()?.let { artist ->
            mix("Tu año con ${artist.name}", songs.filter { artistName(it.latest) == artist.name.lowercase(Locale.ROOT) })
        }
        val byArtist = profiles.associateBy { it.name.trim().lowercase(Locale.ROOT) }
        val tagged = songs.associateWith { track ->
            byArtist[artistName(track.latest)]?.genres.orEmpty().map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotBlank() }.distinct()
        }
        val genre = tagged.flatMap { (track, tags) -> tags.map { it to track.plays } }
            .groupBy { it.first }.maxByOrNull { it.value.sumOf { pair -> pair.second } }?.key
        if (genre != null) mix("Tu año en $genre", songs.filter { genre in tagged.getValue(it) })
        val timeline = songs.flatMap { song ->
            song.entries.groupBy(::month).map { (m, rows) -> Triple(m, song, rows.sumOf { it.playCount }) }
        }.groupBy { it.first }.toSortedMap()
        // Reserve room for every active month, then fill vacant slots with its next best songs.
        val seen = hashSetOf<String>()
        val ranked = timeline.mapValues { (_, rows) -> rows.sortedByDescending { it.third }.iterator() }
        val picks = mutableListOf<Triple<Month, HistoryRanking, Int>>()
        val target = (songs.size * 2 / 3).coerceIn(5, 60)
        while (picks.size < target) {
            val before = picks.size
            for (bucket in ranked.values) {
                while (bucket.hasNext()) {
                    val item = bucket.next()
                    val url = item.second.playable()?.url ?: continue
                    if (seen.add(url)) { picks.add(item); break }
                }
                if (picks.size == target) break
            }
            if (before == picks.size) break
        }
        mix("El $year en música", picks.sortedBy { it.first }.map { it.second })
        mix("Descubrimientos de $year", songs.filter { it.plays == 1 }.sortedByDescending { it.latest.ts })
        mix("Las que más tiempo sonaron", songs.filter { it.latest.durationMs > 0 }.sortedByDescending { it.latest.durationMs * it.plays })
        mix("Tus artistas de $year", songs.distinctBy { artistName(it.latest) })
        val peak = months.maxBy { it.value }.key
        mix("Así sonó ${peak.label().lowercase()}", songs.filter { song -> song.entries.any { month(it) == peak } }
            .sortedByDescending { track -> track.entries.filter { month(it) == peak }.sumOf { it.playCount } })
        mix("Siempre volviste a ellas", songs.filter { it.entries.map(::month).distinct().size > 1 }
            .sortedByDescending { it.entries.map(::month).distinct().size })
    }
    fun stories(profiles: List<WrappedArtist>): List<WrappedStory> = buildList {
        val first = songs.firstOrNull() ?: return@buildList
        val byName = profiles.groupBy { it.name.trim().lowercase(Locale.ROOT) }.mapValues { it.value.singleOrNull() }
        fun profile(artist: HistoryRanking) = byName[artist.name.lowercase(Locale.ROOT)]
        fun genreOf(song: HistoryRanking) = byName[artistName(song.latest)]?.genres.orEmpty()
            .filter { it.isNotBlank() }.take(2).joinToString(" · ")
        val genres = mutableMapOf<String, Int>()
        for (artist in artists) {
            profile(artist)?.genres.orEmpty().map { it.trim().lowercase(Locale.ROOT) }.distinct()
                .filter { it.isNotBlank() }.forEach { genres[it] = (genres[it] ?: 0) + artist.plays }
        }
        val ordered = genres.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        add(WrappedStory("TU AÑO EN MÚSICA", "Wrapped\n$year", "Toca los lados para avanzar o volver. Mantén pulsado para pausar.", audio = first.playable()))
        if (stats.musicMinutes > 0) add(WrappedStory("TIEMPO DE ESCUCHA", "%,d".format(Locale.forLanguageTag("es-ES"), stats.musicMinutes),
            "Minutos estimados a partir de las reproducciones con duración conocida.", audio = songs.maxByOrNull { it.latest.durationMs * it.plays }?.playable()))
        val peak = months.maxBy { it.value }
        add(WrappedStory("TU MES MÁS MUSICAL", peak.key.label(),
            "${peak.value} de tus ${stats.musicPlays} reproducciones fueron en ${peak.key.label().lowercase()}.",
            audio = songs.maxByOrNull { track -> track.entries.filter { month(it) == peak.key }.sumOf { it.playCount } }?.playable(),
            trend = Month.values().map { months[it] ?: 0 },
            rows = months.entries.sortedByDescending { it.value }.take(3).map { WrappedRow(it.key.label(), times(it.value)) }))
        add(WrappedStory("TU CANCIÓN N.º 1", first.name,
            "${first.latest.singer} · La escuchaste ${times(first.plays)}." +
                genreOf(first).let { if (it.isBlank()) "" else "\nGéneros del artista · $it" },
            first.latest.image, audio = first.playable()))
        val journey = first.entries.groupBy(::month).mapValues { (_, rows) -> rows.sumOf { it.playCount } }
        if (journey.size > 1) {
            val peakSong = journey.maxBy { it.value }
            add(WrappedStory("TU N.º 1 MES A MES", first.name,
                "Sonó en ${journey.size} meses. En ${peakSong.key.label().lowercase()} la escuchaste ${times(peakSong.value)}.",
                audio = first.playable(), trend = Month.values().map { journey[it] ?: 0 },
                rows = journey.entries.sortedByDescending { it.value }.take(4).map { WrappedRow(it.key.label(), times(it.value)) }))
        }
        add(WrappedStory("TUS CANCIONES", "${songs.size} ${if (songs.size == 1) "canción" else "canciones"}",
            "Estas fueron las que más repetiste.", audio = first.playable(), rows = songs.take(5).map {
                WrappedRow(it.name, listOf(it.latest.singer, times(it.plays), genreOf(it)).filter(String::isNotBlank).joinToString(" · "), it.latest.image)
            }))
        artists.firstOrNull()?.let { artist ->
            val favorite = artist.entries.groupBy { it.recordingKey() }.values.maxBy { rows -> rows.sumOf { it.playCount } }.first()
            add(WrappedStory("TU ARTISTA N.º 1", artist.name,
                "${artist.plays} reproducciones como artista principal. Tu tema favorito fue «${favorite.title}».", profile(artist)?.image.orEmpty(), audio = favorite.asSong()))
            add(WrappedStory("TUS ARTISTAS", "${artists.size} ${if (artists.size == 1) "artista" else "artistas"}",
                "Por reproducciones como artista principal.", audio = favorite.asSong(), rows = artists.take(5).map {
                    WrappedRow(it.name, times(it.plays), profile(it)?.image.orEmpty())
                }))
        }
        if (ordered.isNotEmpty()) add(WrappedStory("TUS GÉNEROS", ordered.first().key.replaceFirstChar { it.uppercase() },
            "Estimación según los géneros de tus artistas identificados en Spotify. Un tema puede contar en varios géneros.",
            audio = songs.firstOrNull { track -> byName[artistName(track.latest)]?.genres.orEmpty()
                .any { it.trim().equals(ordered.first().key, true) } }?.playable(),
            rows = ordered.take(5).map { WrappedRow(it.key, times(it.value)) }))
        val repeats = songs.count { it.plays > 1 }
        if (repeats > 0) add(WrappedStory("EN BUCLE", "$repeats de ${songs.size}",
            "Canciones que repetiste. Tus tres favoritas sumaron ${songs.take(3).sumOf { it.plays }} reproducciones.",
            audio = first.playable(), rows = songs.take(3).map { track ->
                val best = track.entries.groupBy(::month).maxBy { (_, entries) -> entries.sumOf { it.playCount } }
                WrappedRow(track.name, "Su mejor mes · ${best.key.label()} · ${times(best.value.sumOf { it.playCount })}", track.latest.image)
            }))
        val albums = music.filter { it.album.isNotBlank() }.groupBy { it.album to it.singer.substringBefore(',').trim() }
            .values.filter { rows -> rows.distinctBy { it.recordingKey() }.size >= 2 }.sortedByDescending { rows -> rows.sumOf { it.playCount } }
        if (albums.isNotEmpty()) add(WrappedStory("TUS DISCOS", "Tus más escuchados", "Discos de los que escuchaste al menos dos canciones.",
            audio = songs.firstOrNull { it.latest in albums.first() }?.playable(), rows = albums.take(5).map { rows -> WrappedRow(rows.first().album, rows.first().singer.substringBefore(',') + " · " +
                times(rows.sumOf { it.playCount }), rows.first().image) }))
        add(WrappedStory("WRAPPED $year", "Tu resumen", "${stats.musicPlays} reproducciones de música.",
            image = artists.firstOrNull()?.let { profile(it)?.image }?.ifBlank { null } ?: first.latest.image,
            topSongs = songs.take(5).map { it.name }, topArtists = artists.take(5).map { it.name },
            audio = first.playable(), rows = listOfNotNull(
            if (stats.musicMinutes > 0) WrappedRow("Minutos estimados", stats.musicMinutes.toString()) else null,
            WrappedRow("Canción", first.name, first.latest.image),
            artists.firstOrNull()?.let { WrappedRow("Artista", it.name, profile(it)?.image.orEmpty()) },
            ordered.firstOrNull()?.let { WrappedRow("Género", it.key) },
            WrappedRow("Mes más activo", peak.key.label())
        )))
    }
}

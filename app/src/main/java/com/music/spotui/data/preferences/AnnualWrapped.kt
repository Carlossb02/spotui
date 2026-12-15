package com.music.spotui.data.preferences

import java.time.Instant
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

internal fun wrappedYear(date: LocalDate): Int? = date.year.takeIf { date.month == Month.DECEMBER }

internal data class WrappedArtist(val name: String, val genres: List<String>, val image: String)
internal data class WrappedRow(val title: String, val detail: String, val image: String = "")
internal data class WrappedStory(
    val title: String, val headline: String, val caption: String,
    val image: String = "", val rows: List<WrappedRow> = emptyList()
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

    fun stories(profiles: List<WrappedArtist>): List<WrappedStory> = buildList {
        val first = songs.firstOrNull() ?: return@buildList
        val byName = profiles.groupBy { it.name.trim().lowercase(Locale.ROOT) }.mapValues { it.value.singleOrNull() }
        fun profile(artist: HistoryRanking) = byName[artist.name.lowercase(Locale.ROOT)]
        val genres = mutableMapOf<String, Int>()
        for (artist in artists) {
            profile(artist)?.genres.orEmpty().map { it.trim().lowercase(Locale.ROOT) }.distinct()
                .filter { it.isNotBlank() }.forEach { genres[it] = (genres[it] ?: 0) + artist.plays }
        }
        val ordered = genres.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        add(WrappedStory("TU AÑO EN MÚSICA", "Wrapped\n$year", "Toca los lados para avanzar o volver. Mantén pulsado para pausar."))
        if (stats.musicMinutes > 0) add(WrappedStory("TIEMPO DE ESCUCHA", "%,d".format(Locale.forLanguageTag("es-ES"), stats.musicMinutes),
            "Minutos estimados a partir de las reproducciones con duración conocida."))
        val peak = months.maxBy { it.value }
        add(WrappedStory("TU MES MÁS MUSICAL", peak.key.label(),
            "${peak.value} de tus ${stats.musicPlays} reproducciones fueron en ${peak.key.label().lowercase()}.",
            rows = months.entries.sortedByDescending { it.value }.take(3).map { WrappedRow(it.key.label(), times(it.value)) }))
        add(WrappedStory("TU CANCIÓN N.º 1", first.name,
            "${first.latest.singer} · La escuchaste ${times(first.plays)}.", first.latest.image))
        val journey = first.entries.groupBy(::month).mapValues { (_, rows) -> rows.sumOf { it.playCount } }
        if (journey.size > 1) {
            val peakSong = journey.maxBy { it.value }
            add(WrappedStory("TU N.º 1 MES A MES", first.name,
                "Sonó en ${journey.size} meses. En ${peakSong.key.label().lowercase()} la escuchaste ${times(peakSong.value)}.",
                rows = journey.entries.sortedByDescending { it.value }.take(4).map { WrappedRow(it.key.label(), times(it.value)) }))
        }
        add(WrappedStory("TUS CANCIONES", "${songs.size} ${if (songs.size == 1) "canción" else "canciones"}",
            "Estas fueron las que más repetiste.", rows = songs.take(5).map {
                WrappedRow(it.name, "${it.latest.singer} · ${times(it.plays)}", it.latest.image)
            }))
        artists.firstOrNull()?.let { artist ->
            val favorite = artist.entries.groupBy { it.recordingKey() }.values.maxBy { rows -> rows.sumOf { it.playCount } }.first()
            add(WrappedStory("TU ARTISTA N.º 1", artist.name,
                "${artist.plays} reproducciones como artista principal. Tu tema favorito fue «${favorite.title}».", profile(artist)?.image.orEmpty()))
            add(WrappedStory("TUS ARTISTAS", "${artists.size} ${if (artists.size == 1) "artista" else "artistas"}",
                "Por reproducciones como artista principal.", rows = artists.take(5).map {
                    WrappedRow(it.name, times(it.plays), profile(it)?.image.orEmpty())
                }))
        }
        if (ordered.isNotEmpty()) add(WrappedStory("TUS GÉNEROS", ordered.first().key.replaceFirstChar { it.uppercase() },
            "Estimación según los géneros de tus artistas identificados en Spotify. Un tema puede contar en varios géneros.",
            rows = ordered.take(5).map { WrappedRow(it.key, times(it.value)) }))
        val albums = music.filter { it.album.isNotBlank() }.groupBy { it.album to it.singer.substringBefore(',').trim() }
            .values.filter { rows -> rows.distinctBy { it.recordingKey() }.size >= 2 }.sortedByDescending { rows -> rows.sumOf { it.playCount } }
        if (albums.isNotEmpty()) add(WrappedStory("TUS DISCOS", "Tus más escuchados", "Discos de los que escuchaste al menos dos canciones.",
            rows = albums.take(5).map { rows -> WrappedRow(rows.first().album, rows.first().singer.substringBefore(',') + " · " +
                times(rows.sumOf { it.playCount }), rows.first().image) }))
        add(WrappedStory("WRAPPED $year", "Tu resumen", "${stats.musicPlays} reproducciones de música.", rows = listOfNotNull(
            WrappedRow("Canción", first.name, first.latest.image),
            artists.firstOrNull()?.let { WrappedRow("Artista", it.name, profile(it)?.image.orEmpty()) },
            ordered.firstOrNull()?.let { WrappedRow("Género", it.key) },
            WrappedRow("Mes más activo", peak.key.label())
        )))
    }
}

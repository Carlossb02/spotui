# Pódcasts en Spotidroid

## Qué entra en el catálogo

La búsqueda combina el catálogo español existente con dos consultas paralelas a YouTube Music. Un resultado puede incorporarse como programa si tiene una ficha de pódcast tipada por YouTube Music o un identificador de programa MPSP. Un episodio debe enlazar a su programa MPSP y tener un identificador de vídeo válido. Así también se descubre un programa a partir de sus episodios. El nombre del canal y las palabras del título son insuficientes para clasificar el contenido.

Inicio conserva las recomendaciones españolas y añade una fila dinámica con resultados de la consulta «podcasts en español». Se guarda en memoria durante seis horas y se actualiza al refrescar. La fila es una muestra. Para encontrar un programa nuevo se puede buscar directamente por su nombre sin esperar al refresco de Inicio.

Los enlaces manuales de SpanishPodcastChart siguen sirviendo para programas que publican vídeos sin etiquetarlos como pódcast. No se generaliza esa excepción a canales desconocidos. Un programa mal etiquetado por el editor podría aparecer, y uno sin etiquetar podría quedar fuera.

## Límites y ampliaciones

- Los filtros del cliente de YouTube Music se contrastaron con [ytmusicapi](https://github.com/sigma67/ytmusicapi/blob/main/ytmusicapi/parsers/search.py). Pueden cambiar. Para validar una lista introducida a mano en una integración futura, [YouTube Data API](https://developers.google.com/youtube/data/reference/rest/v3/playlists) expone el campo status.podcastStatus. Solo el valor enabled acredita que el editor marcó la lista como pódcast. Esa consulta requiere acceso a la API y consume cuota. Esta versión evita una petición adicional por resultado.
- [Podimo](https://support.podimo.com/hc/es-es/articles/31874584127377-C%C3%B3mo-encontrar-y-escuchar-podcasts) distingue los programas distribuidos por RSS abierto de los exclusivos. La coincidencia de título con un vídeo de YouTube no demuestra que sea el mismo episodio. Esta versión no conecta con el catálogo privado de Podimo.
- Para ampliar la cobertura pública conviene integrar un directorio con URL de RSS y validar cada fuente antes de mostrarla. Exigir un canal con título y al menos un episodio con adjunto de audio reproducible. Usar la URL canónica del feed y el GUID de cada episodio como identidad. Mantener separadas las distintas ediciones y los títulos homónimos. Solo enlazar ediciones de distintas plataformas mediante enlaces oficiales del editor. La reproducción RSS requeriría su propio origen de audio, soporte de reanudación, descargas y pruebas de sincronización.

## Reproducción y comprobación manual

PodcastPlayback resuelve el vídeo exacto del episodio, agrupa solicitudes por vídeo y calidad y conserva temporalmente la respuesta en memoria. Las descargas locales tienen prioridad. Los episodios de Spotify conservan su reproductor web. La sesión de Android, el foco de audio, la cola y la infraestructura de red y decodificación siguen siendo comunes.

1. Buscar un programa fuera de la selección española y otro con «música» en el título. Comprobar la ficha y que sus episodios pertenecen al programa.
2. Buscar el nombre de una lista musical y de un canal que contenga «podcast». Comprobar que esos objetos no aparecen como programas.
3. Alternar entre música, episodio, historia y otra canción. Comprobar que se conserva el punto de reanudación del episodio y que no se genera un enlace de canción en Drive.
4. Reproducir un episodio descargado sin conexión. Tras reconectar, alternar entre audio y vídeo y verificar que se mantiene el mismo identificador.

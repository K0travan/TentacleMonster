package eu.kanade.tachiyomi.extension.en.allmanga

import android.net.Uri
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.jsonInstance
import keiyoushi.utils.parseAs
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jsoup.Jsoup
import java.util.Calendar
import java.util.TimeZone

@Serializable
internal class GraphQLResult<T>(
    val data: T? = null,
    val errors: List<GraphQLErrorDto>? = null,
)

@Serializable
internal class GraphQLErrorDto(
    val message: String = "",
    val extensions: ErrorExtensionsDto? = null,
) {
    @Serializable
    class ErrorExtensionsDto(
        val code: String? = null,
    )

    fun errorCode(): String? = extensions?.code?.takeIf { it.isNotBlank() } ?: message.takeIf { it.isNotBlank() }
}

@Serializable
internal class MangasDataDto(
    val mangas: MangasConnectionDto? = null,
)

@Serializable
internal class MangasConnectionDto(
    val pageInfo: PageInfoDto? = null,
    val edges: List<MangaCardDto> = emptyList(),
)

@Serializable
internal class PageInfoDto(
    val total: Int? = null,
)

@Serializable
internal class MangaCardDto(
    @SerialName("_id") val id: String,
    val name: String? = null,
    val englishName: String? = null,
    val thumbnail: String? = null,
) {
    fun toSManga(preferEnglish: Boolean): SManga {
        val chosenTitle = if (preferEnglish) {
            englishName?.takeIf { it.isNotBlank() } ?: name
        } else {
            name?.takeIf { it.isNotBlank() } ?: englishName
        }.orEmpty()

        return SManga(
            url = "/manga/$id",
            title = chosenTitle,
            thumbnailUrl = resolveImageUrl(thumbnail),
        )
    }
}

@Serializable
internal class MangaDataDto(
    val manga: MangaDetailDto? = null,
)

@Serializable
internal class MangaDetailDto(
    @SerialName("_id") val id: String,
    val name: String? = null,
    val englishName: String? = null,
    val nativeName: String? = null,
    val altNames: List<String>? = null,
    val description: String? = null,
    val thumbnail: String? = null,
    val banner: String? = null,
    val authors: List<String>? = null,
    val genres: List<String>? = null,
    val tags: List<String>? = null,
    val status: String? = null,
    val score: Double? = null,
    val averageScore: Double? = null,
    val malId: String? = null,
    val aniListId: String? = null,
    val rating: String? = null,
    val type: String? = null,
    val countryOfOrigin: String? = null,
    val isAdult: Boolean? = null,
    val availableChaptersDetail: JsonObject? = null,
    val lastChapterDate: JsonObject? = null,
    val lastChapterInfo: JsonObject? = null,
) {
    fun toSManga(preferEnglish: Boolean): SManga {
        val chosenTitle = if (preferEnglish) {
            englishName?.takeIf { it.isNotBlank() } ?: name
        } else {
            name?.takeIf { it.isNotBlank() } ?: englishName
        }.orEmpty()

        val otherTitles = buildList {
            listOfNotNull(name, englishName, nativeName)
                .map { it.trim() }
                .filter { it.isNotBlank() && !it.equals(chosenTitle, ignoreCase = true) }
                .forEach { add(it) }
            altNames.orEmpty()
                .map { it.trim() }
                .filter { it.isNotBlank() && !it.equals(chosenTitle, ignoreCase = true) }
                .forEach { add(it) }
        }.distinct()

        val ratingValue = score?.takeIf { it > 0.0 }
            ?: averageScore?.takeIf { it > 0.0 }?.div(10.0)

        val cleanedDescription = description
            ?.trim()
            ?.takeIf { it.isNotBlank() && !it.startsWith("No synopsis information", ignoreCase = true) }
            ?.removeSuffix("(read more)")
            ?.let { Jsoup.parseBodyFragment(it).body() }

        return SManga(
            url = "/manga/$id",
            title = chosenTitle,
            thumbnailUrl = resolveImageUrl(thumbnail),
            banner = resolveImageUrl(banner),
            author = authors?.filter { it.isNotBlank() }?.distinct()?.joinToString()?.takeIf { it.isNotBlank() },
            status = when (status?.trim()?.lowercase()) {
                "releasing", "not yet released" -> SManga.Status.ONGOING
                "finished" -> SManga.Status.COMPLETED
                "cancelled" -> SManga.Status.CANCELLED
                else -> SManga.Status.UNKNOWN
            },
            contentRating = when {
                isAdult == true || rating?.contains("Rx", ignoreCase = true) == true -> SManga.ContentRating.Adults
                genres.orEmpty().any { it.equals("Ecchi", ignoreCase = true) || it.equals("Smut", ignoreCase = true) } ->
                    SManga.ContentRating.Mature
                else -> null
            },
            description = MarkdownDescription.Builder()
                .rating(ratingValue)
                .info(type?.takeIf { it.isNotBlank() }, countryOfOrigin?.takeIf { it.isNotBlank() })
                .separator()
                .description(cleanedDescription)
                .altTitles(otherTitles)
                .build(),
            genres = buildList {
                type?.takeIf { it.isNotBlank() }?.let { add(it) }
                genres.orEmpty().forEach { if (it.isNotBlank()) add(it.trim()) }
                tags.orEmpty().forEach { if (it.isNotBlank()) add(it.trim()) }
            }.distinct(),
            trackers = SManga.Trackers(
                aniList = aniListId?.takeIf { it.isNotBlank() },
                myAnimeList = malId?.takeIf { it.isNotBlank() },
            ),
            initialized = true,
        )
    }

    fun toSChapters(includeRaw: Boolean): List<SChapter> {
        val chapters = mutableListOf<SChapter>()
        val subList = extractChapterStrings(availableChaptersDetail?.get("sub"))
        val rawList = extractChapterStrings(availableChaptersDetail?.get("raw"))

        appendChapters(chapters, subList, "sub")
        if (includeRaw || subList.isEmpty()) {
            appendChapters(chapters, rawList, "raw")
        }
        return chapters
    }

    private fun appendChapters(
        target: MutableList<SChapter>,
        list: List<String>,
        translationType: String,
    ) {
        if (list.isEmpty()) return
        val latestTimestamp = parseDateMillis(lastChapterDate?.get(translationType))
        val latestChapterStr = parseLatestChapterString(lastChapterInfo?.get(translationType))

        list.forEachIndexed { index, ch ->
            val encoded = Uri.encode(ch)
            val date = when {
                latestTimestamp <= 0L -> 0L
                latestChapterStr != null -> if (ch == latestChapterStr) latestTimestamp else 0L
                index == 0 -> latestTimestamp
                else -> 0L
            }
            target += SChapter(
                url = "/manga/$id/chapter-$encoded-$translationType",
                name = if (translationType == "raw") "Chapter $ch (RAW)" else "Chapter $ch",
                chapterNumber = ch.toFloatOrNull() ?: -1f,
                scanlators = if (translationType == "raw") listOf("RAW") else emptyList(),
                dateUpload = date,
            )
        }
    }

    private fun extractChapterStrings(element: JsonElement?): List<String> {
        val arr = element as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            (item as? JsonPrimitive)?.content?.trim()?.takeIf {
                it.isNotEmpty() && it != "undefined" && it != "null"
            }
        }
    }

    private fun parseLatestChapterString(element: JsonElement?): String? {
        val obj = element as? JsonObject ?: return null
        return (obj["chapterString"] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun parseDateMillis(element: JsonElement?): Long {
        val obj = element as? JsonObject ?: return 0L
        val year = (obj["year"] as? JsonPrimitive)?.content?.toIntOrNull() ?: return 0L
        val month = (obj["month"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
        val day = (obj["date"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 1
        val hour = (obj["hour"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
        val minute = (obj["minute"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
        val second = (obj["second"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0

        return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(year, month, day, hour, minute, second)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }
}

@Serializable
internal class ChapterPagesEnvelopeDto(
    val tobeparsed: String? = null,
    val chapterPages: ChapterPagesConnectionDto? = null,
)

@Serializable
internal class ChapterPagesDataDto(
    val chapterPages: ChapterPagesConnectionDto? = null,
)

@Serializable
internal class ChapterPagesConnectionDto(
    val edges: List<ChapterEdgeDto> = emptyList(),
    val pageInfo: PageInfoDto? = null,
)

@Serializable
internal class ChapterEdgeDto(
    val streamerId: String? = null,
    val sourceName: String? = null,
    val pictureUrls: JsonElement? = null,
    val pictureUrlHead: String? = null,
    val priority: Double? = null,
) {
    fun resolvePageUrls(): List<String> {
        val items = parsePictureItems()
        if (items.isEmpty()) return emptyList()

        val head = pictureUrlHead?.trim()?.takeIf { it.isNotEmpty() }?.let { rawHead ->
            when {
                rawHead.startsWith("//") -> "https:$rawHead"
                rawHead.contains("//") -> rawHead
                else -> "https://$rawHead"
            }.trimEnd('/')
        }

        return items
            .sortedBy { it.num ?: it.n ?: Double.MAX_VALUE }
            .mapNotNull { item ->
                val raw = (item.url ?: item.u)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                when {
                    raw.startsWith("http://") || raw.startsWith("https://") -> raw
                    raw.startsWith("//") -> "https:$raw"
                    raw.startsWith("blob:") -> null
                    head != null -> "$head/${raw.trimStart('/')}"
                    else -> resolveImageUrl(raw)
                }
            }
    }

    private fun parsePictureItems(): List<PictureUrlItemDto> {
        val element = pictureUrls ?: return emptyList()
        return try {
            when (element) {
                is JsonArray -> element.parseAs<List<PictureUrlItemDto>>()
                is JsonPrimitive -> {
                    if (!element.isString || element.content.isBlank()) {
                        emptyList()
                    } else {
                        jsonInstance.decodeFromString<List<PictureUrlItemDto>>(element.content)
                    }
                }
                else -> emptyList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}

@Serializable
internal class PictureUrlItemDto(
    val url: String? = null,
    val u: String? = null,
    val num: Double? = null,
    val n: Double? = null,
)

private const val COVER_HOST = "https://aln.youtube-anime.com"
private const val PIC_HOST = "https://ytimgf.youtube-anime.com"
private val TBS_PREFIX_REGEX = Regex("""^(?:c|ce|w|m|ms|a|ep|cp)_tbs/""")
private val ANY_TBS_REGEX = Regex(""".*_tbs/""")
private val DUP_IMAGES_REGEX = Regex("""images.*images""")

internal fun resolveImageUrl(raw: String?): String? {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (value.startsWith("data:") || value.startsWith("blob:")) return null

    if (ANY_TBS_REGEX.containsMatchIn(value)) {
        return if (value.contains("//")) {
            val normalized = if (value.startsWith("//")) "https:$value" else value
            normalized.replace("img.youtube-anime.com", "ytimgf.youtube-anime.com")
        } else {
            val cleaned = value.trimStart('/')
            val path = if (!cleaned.startsWith("mcovers/") && TBS_PREFIX_REGEX.containsMatchIn(cleaned)) {
                "mcovers/$cleaned"
            } else {
                cleaned
            }
            "$COVER_HOST/$path"
        }
    }

    val resolved = when {
        value.startsWith("//") -> "https:$value"
        value.startsWith("http://") || value.startsWith("https://") -> value
        value.startsWith("images") -> "$PIC_HOST/$value"
        else -> "$PIC_HOST/images/$value"
    }

    return resolved
        .replace(DUP_IMAGES_REGEX, "images")
        .replace("img.youtube-anime.com", "ytimgf.youtube-anime.com")
}

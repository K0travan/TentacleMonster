package eu.kanade.tachiyomi.extension.all.nhentai

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.MarkdownDescription
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal class NHentaiPaginatedDto(
    val result: List<NHentaiListItemDto> = emptyList(),
    @SerialName("num_pages") val numPages: Int = 1,
)

@Serializable
internal class NHentaiRelatedDto(
    val result: List<NHentaiListItemDto> = emptyList(),
)

@Serializable
internal class NHentaiListItemDto(
    val id: Int,
    @SerialName("english_title") val englishTitle: String,
    @SerialName("japanese_title") val japaneseTitle: String?,
    val thumbnail: String,
) {
    fun toSManga(shortenTitle: Boolean): SManga {
        val rawTitle = englishTitle.takeIf { it.isNotBlank() } ?: japaneseTitle.orEmpty()
        return SManga(
            url = "/g/$id/",
            title = if (shortenTitle) shortenNHentaiTitle(rawTitle) else rawTitle,
            thumbnailUrl = resolveThumbCdnUrl(id, thumbnail),
        )
    }
}

@Serializable
internal class NHentaiGalleryDto(
    val id: Int,
    val title: TitleDto,
    val cover: ImageDto?,
    val thumbnail: ImageDto?,
    val scanlator: String?,
    @SerialName("upload_date") val uploadDate: Long?,
    @SerialName("num_favorites") val numFavorites: Int?,
    val tags: List<TagDto> = emptyList(),
    val pages: List<PageDto> = emptyList(),
) {
    @Serializable
    class TitleDto(
        val english: String?,
        val japanese: String?,
        val pretty: String?,
    )

    @Serializable
    class ImageDto(
        val path: String,
    )

    @Serializable
    class TagDto(
        val type: String,
        val name: String,
    )

    @Serializable
    class PageDto(
        val number: Int,
        val path: String,
    )

    fun toSManga(shortenTitle: Boolean): SManga {
        val fullTitle = title.english?.takeIf { it.isNotBlank() }
            ?: title.japanese?.takeIf { it.isNotBlank() }
            ?: title.pretty.orEmpty()
        val chosenTitle = if (shortenTitle) {
            title.pretty?.takeIf { it.isNotBlank() } ?: shortenNHentaiTitle(fullTitle)
        } else {
            fullTitle
        }

        val byType = tags.groupBy { it.type }
        val artists = byType["artist"].orEmpty().map { it.name }.distinct()
        val groups = byType["group"].orEmpty().map { it.name }.distinct()
        val parodies = byType["parody"].orEmpty().map { it.name }.distinct()
        val characters = byType["character"].orEmpty().map { it.name }.distinct()
        val languages = byType["language"].orEmpty().map { it.name }.distinct()
        val categories = byType["category"].orEmpty().map { it.name }.distinct()
        val generalTags = byType["tag"].orEmpty().map { it.name }.distinct()

        val thumbPath = cover?.path?.takeIf { it.isNotBlank() } ?: thumbnail?.path
        val favLabel = numFavorites?.takeIf { it > 0 }?.let { "$it favorites" }
        val pagesLabel = "${pages.size} pages"

        val altTitles = listOfNotNull(
            title.japanese?.takeIf { it.isNotBlank() && it != chosenTitle },
            title.english?.takeIf { it.isNotBlank() && it != chosenTitle },
        ).distinct()

        val desc = MarkdownDescription.Builder()
            .info("#$id", pagesLabel, favLabel)
            .separator()
            .field("Artists", artists.takeIf { it.isNotEmpty() }?.joinToString())
            .field("Groups", groups.takeIf { it.isNotEmpty() }?.joinToString())
            .field("Parodies", parodies.takeIf { it.isNotEmpty() }?.joinToString())
            .field("Characters", characters.takeIf { it.isNotEmpty() }?.joinToString())
            .field("Languages", languages.takeIf { it.isNotEmpty() }?.joinToString())
            .field("Categories", categories.takeIf { it.isNotEmpty() }?.joinToString())
            .altTitles(altTitles)
            .build()

        return SManga(
            url = "/g/$id/",
            title = chosenTitle,
            thumbnailUrl = thumbPath?.let { resolveThumbCdnUrl(id, it) },
            author = (artists + groups).distinct().joinToString().takeIf { it.isNotBlank() },
            status = SManga.Status.COMPLETED,
            contentRating = SManga.ContentRating.Adults,
            description = desc,
            genres = (categories + generalTags).distinct(),
            initialized = true,
        )
    }

    fun toSChapter(): SChapter {
        val cleanScanlator = scanlator?.trim()?.takeIf { it.isNotEmpty() }
            ?: tags.firstOrNull { it.type == "language" && it.name != "translated" }?.name
        return SChapter(
            url = "/g/$id/",
            name = "Chapter",
            chapterNumber = 1f,
            scanlators = listOfNotNull(cleanScanlator),
            dateUpload = (uploadDate ?: 0L) * 1000L,
        )
    }
}

private val TITLE_PREFIX_REGEX = Regex("""^(?:\[[^\]]*\]|\([^)]*\)|\{[^}]*\})\s*""")
private val TITLE_SUFFIX_REGEX = Regex("""(?:\s*(?:\[[^\]]*\]|\([^)]*\)|\{[^}]*\}))+$""")

internal fun shortenNHentaiTitle(raw: String): String {
    var result = raw.trim()
    while (TITLE_PREFIX_REGEX.containsMatchIn(result)) {
        result = result.replaceFirst(TITLE_PREFIX_REGEX, "")
    }
    result = result.replace(TITLE_SUFFIX_REGEX, "").trim()
    return result.ifEmpty { raw.trim() }
}

internal fun resolveThumbCdnUrl(id: Int, path: String): String {
    val cleanPath = path.trimStart('/')
    val mirror = (id % 4) + 1
    return "https://t$mirror.nhentai.net/$cleanPath"
}

internal fun resolveImageCdnUrl(index: Int, path: String): String {
    val cleanPath = path.trimStart('/')
    val mirror = (index % 4) + 1
    return "https://i$mirror.nhentai.net/$cleanPath"
}

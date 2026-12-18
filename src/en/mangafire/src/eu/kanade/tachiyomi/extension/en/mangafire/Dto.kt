package eu.kanade.tachiyomi.extension.en.mangafire

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.MarkdownDescription
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.jsoup.Jsoup

@Serializable
class ApiResponse<T>(
    val data: List<T> = emptyList(),
    val meta: ApiMeta? = null,
)

@Serializable
class ApiMeta(
    @SerialName("last_page") val lastPage: Int? = null,
    @SerialName("has_more") val hasMore: Boolean = false,
)

@Serializable
class TagResponse(val data: List<TagDto> = emptyList())

@Serializable
class TagDto(val id: Int, val type: String)

@Serializable
class MangaDto(
    private val id: String,
    private val slug: String? = null,
    private val title: String,
    private val poster: PosterDto? = null,
) {
    fun toSManga() = SManga.create().apply {
        url = "/title/$id${slug?.let { "-$it" } ?: ""}"
        title = this@MangaDto.title
        thumbnailUrl = poster?.large ?: poster?.medium ?: poster?.small
    }
}

@Serializable
class MangaDetailsResponse(val data: MangaDetailsDto)

@Serializable
class MangaDetailsDto(
    private val id: String,
    private val slug: String? = null,
    private val title: String,
    private val type: String? = null,
    private val status: String? = null,
    private val poster: PosterDto? = null,
    @SerialName("synopsis_html") private val synopsisHtml: String? = null,
    private val authors: List<EntityDto>? = null,
    private val artists: List<EntityDto>? = null,
    private val genres: List<EntityDto>? = null,
    private val themes: List<EntityDto>? = null,
    private val demographics: List<EntityDto>? = null,
    private val formats: List<EntityDto>? = null,
    private val year: Int? = null,
    private val rating: RatingDto? = null,
    @SerialName("alt_titles") private val altTitles: List<String>? = null,
    private val links: List<LinkDto>? = null,
) {
    fun toSManga() = SManga.create().apply {
        url = "/title/$id${slug?.let { "-$it" } ?: ""}"
        title = this@MangaDetailsDto.title
        thumbnailUrl = poster?.large ?: poster?.medium ?: poster?.small
        author = authors?.joinToString { it.name }
        artist = artists?.joinToString { it.name }
        description = MarkdownDescription.Builder()
            .rating(rating?.average?.takeIf { (rating.count ?: 0) > 0 }, votes = rating?.count)
            .info(year?.toString())
            .description(synopsisHtml?.let { Jsoup.parseBodyFragment(it).body() })
            .altTitles(this@MangaDetailsDto.altTitles.orEmpty())
            .links(links.orEmpty().mapNotNull { link -> LINK_NAMES[link.site]?.let { it to link.url } })
            .build()
        genres = buildList {
            type?.replaceFirstChar { it.uppercase() }?.let { add(it) }
            this@MangaDetailsDto.genres?.forEach { add(it.name) }
            demographics?.forEach { add(it.name) }
            themes?.forEach { add(it.name) }
            formats?.forEach { add(it.name) }
        }
        status = when (this@MangaDetailsDto.status?.lowercase()) {
            "releasing" -> SManga.Status.ONGOING
            "finished" -> SManga.Status.COMPLETED
            "on_hiatus" -> SManga.Status.ON_HIATUS
            "discontinued" -> SManga.Status.CANCELLED
            else -> SManga.Status.UNKNOWN
        }
    }

    companion object {
        private val LINK_NAMES = mapOf(
            "mal" to "MyAnimeList",
            "al" to "AniList",
            "mu" to "MangaUpdates",
            "md" to "MangaDex",
            "mb" to "MangaBaka",
        )
    }
}

@Serializable
class RatingDto(val average: Float? = null, val count: Int? = null)

@Serializable
class LinkDto(val site: String, val url: String)

@Serializable
class PosterDto(val small: String? = null, val medium: String? = null, val large: String? = null)

@Serializable
class EntityDto(val name: String)

@Serializable
class VolumeDto(
    private val id: String,
    private val number: Float,
    private val name: String? = null,
    val language: String,
) {
    fun toSChapter(mangaUrl: String): SChapter = SChapter.create().apply {
        val numberText = this@VolumeDto.number.toString().removeSuffix(".0")
        url = "$mangaUrl/volume/$id"
        chapterNumber = this@VolumeDto.number
        name = buildString {
            append("Vol. $numberText")
            if (!this@VolumeDto.name.isNullOrBlank()) {
                append(" - ")
                append(this@VolumeDto.name)
            }
        }
    }
}

@Serializable
class ChapterDto(
    private val id: String,
    private val number: Float,
    private val name: String? = null,
    @SerialName("created_at") private val createdAt: Long? = null,
    private val type: String? = null,
) {
    fun toSChapter(mangaUrl: String, langCode: String): SChapter = SChapter.create().apply {
        val numberText = this@ChapterDto.number.toString().removeSuffix(".0")
        url = "$mangaUrl/$id-chapter-$numberText-$langCode"
        chapterNumber = this@ChapterDto.number
        name = buildString {
            append("Ch. $numberText")
            if (!this@ChapterDto.name.isNullOrBlank()) {
                append(" - ")
                append(this@ChapterDto.name)
            }
        }
        scanlators = listOfNotNull(type)
        createdAt?.let { dateUpload = it * 1000 }
    }
}

@Serializable
class PagesResponse(val data: ChapterDataDto)

@Serializable
class ChapterDataDto(val pages: PagesContainerDto)

@Serializable
class PagesContainerDto(val items: List<PageDto> = emptyList())

@Serializable
class PageDto(val url: String)

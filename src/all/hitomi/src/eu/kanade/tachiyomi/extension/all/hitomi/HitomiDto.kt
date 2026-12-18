package eu.kanade.tachiyomi.extension.all.hitomi

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.MarkdownDescription
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Serializable
internal class HitomiGalleryDto(
    val id: JsonPrimitive,
    val title: String,
    @SerialName("japanese_title") val japaneseTitle: String?,
    val type: String?,
    val language: String?,
    @SerialName("language_localname") val languageLocalname: String?,
    val date: String?,
    val datepublished: String?,
    val galleryurl: String?,
    val artists: List<ArtistDto>?,
    val groups: List<GroupDto>?,
    val parodys: List<ParodyDto>?,
    val characters: List<CharacterDto>?,
    val tags: List<TagDto>?,
    val files: List<FileDto>?,
    val related: List<Int>?,
) {
    val galleryId: String
        get() = id.content.trim()

    val isPlayableGallery: Boolean
        get() = !files.isNullOrEmpty()

    fun toSManga(gg: HitomiNozomi.GgConfig): SManga {
        val coverUrl = files?.firstOrNull()?.let { gg.thumbnailUrl(it) }
        val artistNames = artists?.mapNotNull { it.artist?.trim()?.takeIf { s -> s.isNotEmpty() } }.orEmpty()
        val groupNames = groups?.mapNotNull { it.group?.trim()?.takeIf { s -> s.isNotEmpty() } }.orEmpty()
        val seriesNames = parodys?.mapNotNull { it.parody?.trim()?.takeIf { s -> s.isNotEmpty() } }.orEmpty()
        val characterNames = characters?.mapNotNull { it.character?.trim()?.takeIf { s -> s.isNotEmpty() } }.orEmpty()

        val tagList = buildList {
            type?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            tags.orEmpty().forEach { dto ->
                val rawTag = dto.tag?.trim()?.takeIf { it.isNotEmpty() } ?: return@forEach
                val prefixed = when {
                    dto.female.isFlagSet() -> "female:$rawTag"
                    dto.male.isFlagSet() -> "male:$rawTag"
                    else -> rawTag
                }
                add(prefixed)
            }
        }.distinct()

        val pageCount = files?.size ?: 0
        val typeLabel = type?.replaceFirstChar { it.uppercase() }
        val langLabel = languageLocalname?.takeIf { it.isNotBlank() } ?: language?.replaceFirstChar { it.uppercase() }
        val pageLabel = if (pageCount > 0) "$pageCount pages" else null

        val desc = MarkdownDescription.Builder()
            .info(typeLabel, langLabel, pageLabel)
            .separator()
            .field("Artists", artistNames.takeIf { it.isNotEmpty() }?.joinToString())
            .field("Groups", groupNames.takeIf { it.isNotEmpty() }?.joinToString())
            .field("Series", seriesNames.takeIf { it.isNotEmpty() }?.joinToString())
            .field("Characters", characterNames.takeIf { it.isNotEmpty() }?.joinToString())
            .altTitles(listOfNotNull(japaneseTitle?.takeIf { it.isNotBlank() }))
            .build()

        return SManga(
            url = galleryurl?.takeIf { it.isNotBlank() } ?: "/galleries/$galleryId.html",
            title = title,
            thumbnailUrl = coverUrl,
            author = (artistNames + groupNames).distinct().joinToString().takeIf { it.isNotBlank() },
            status = SManga.Status.COMPLETED,
            contentRating = SManga.ContentRating.Adults,
            description = desc,
            genres = tagList,
            memo = buildJsonObject {
                val rel = related.orEmpty()
                if (rel.isNotEmpty()) {
                    put("related", JsonArray(rel.map { JsonPrimitive(it) }))
                }
            },
            initialized = true,
        )
    }

    fun toSChapter(): SChapter = SChapter(
        url = "/reader/$galleryId.html",
        name = "Gallery",
        chapterNumber = 1f,
        scanlators = listOfNotNull(languageLocalname?.takeIf { it.isNotBlank() } ?: language),
        dateUpload = parseDateMillis(date ?: datepublished),
    )

    private fun JsonPrimitive?.isFlagSet(): Boolean {
        val content = this?.content?.trim() ?: return false
        return content == "1" || content.equals("true", ignoreCase = true)
    }
}

@Serializable
internal class ArtistDto(val artist: String?)

@Serializable
internal class GroupDto(val group: String?)

@Serializable
internal class ParodyDto(val parody: String?)

@Serializable
internal class CharacterDto(val character: String?)

@Serializable
internal class TagDto(
    val tag: String?,
    val female: JsonPrimitive?,
    val male: JsonPrimitive?,
)

@Serializable
internal class FileDto(
    val hash: String,
    val name: String?,
    val hasavif: Int?,
)

private val DATE_FORMATS = arrayOf(
    "yyyy-MM-dd HH:mm:ss.SSSX",
    "yyyy-MM-dd HH:mm:ssX",
    "yyyy-MM-dd HH:mm:ss.SSS",
    "yyyy-MM-dd HH:mm:ss",
    "yyyy-MM-dd",
)

internal fun parseDateMillis(raw: String?): Long {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return 0L
    for (pattern in DATE_FORMATS) {
        try {
            val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return sdf.parse(value)?.time ?: continue
        } catch (_: Exception) {
            // Try next format
        }
    }
    return 0L
}

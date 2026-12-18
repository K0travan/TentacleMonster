package eu.kanade.tachiyomi.extension.all.nhentai

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferences
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonElement
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.IOException

@Source
abstract class NHentai :
    KeiSource(),
    ConfigurableSource {

    private val preferences = getPreferences()

    private val baseUrlHost: String
        get() = baseUrl.toHttpUrl().host

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = apply {
        rateLimit(4) { it.host == baseUrlHost || it.host.endsWith(".nhentai.net") }
    }

    override fun Headers.Builder.configureHeaders(): Headers.Builder = apply {
        set("Accept", "application/json")
        set("Referer", "$baseUrl/")
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val searchQuery = if (defaultLanguage == "all") "pages:>0" else "language:$defaultLanguage"
        return searchApi(page = page, query = searchQuery, sort = popularSort)
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        if (defaultLanguage == "all") {
            val url = "$baseUrl/api/v2/galleries".toHttpUrl().newBuilder()
                .addQueryParameter("page", page.toString())
                .addQueryParameter("per_page", PAGE_SIZE.toString())
                .build()
            val dto = client.get(url, Fetch.XHR).parseAs<NHentaiPaginatedDto>()
            return MangasPage(
                mangas = dto.result.map { it.toSManga(shortenTitles) },
                hasNextPage = page < dto.numPages,
            )
        }
        return searchApi(page = page, query = "language:$defaultLanguage", sort = "date")
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val cleanQuery = query.trim()
        val sort = filters.firstInstanceOrNull<SortFilter>()?.selected ?: "date"
        val language = filters.firstInstanceOrNull<LanguageFilter>()?.selected ?: defaultLanguage
        val category = filters.firstInstanceOrNull<CategoryFilter>()?.selected
        val tagsText = filters.firstInstanceOrNull<TagsFilter>()?.state.orEmpty().trim()
        val pagesText = filters.firstInstanceOrNull<PagesFilter>()?.state.orEmpty().trim()
        val favoritesText = filters.firstInstanceOrNull<FavoritesFilter>()?.state.orEmpty().trim()

        val idMatch = GALLERY_CODE_REGEX.matchEntire(cleanQuery)
        if (
            idMatch != null &&
            category == null &&
            tagsText.isEmpty() &&
            pagesText.isEmpty() &&
            favoritesText.isEmpty()
        ) {
            val id = idMatch.groupValues[1]
            val gallery = runCatching { fetchGallery(id).toSManga(shortenTitles) }.getOrNull()
            return MangasPage(listOfNotNull(gallery), hasNextPage = false)
        }

        val queryParts = buildList {
            if (cleanQuery.isNotEmpty()) add(cleanQuery)
            if (language != "all" && !cleanQuery.contains("language:", ignoreCase = true)) {
                add("language:$language")
            }
            if (category != null) {
                add("category:$category")
            }
            tagsText.split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { rawTag ->
                    val neg = rawTag.startsWith("-")
                    val body = rawTag.removePrefix("-").trim().removeSurrounding("\"")
                    if (body.isNotEmpty()) {
                        val formatted = if (body.contains(':')) {
                            val ns = body.substringBefore(':').trim()
                            val valPart = body.substringAfter(':').trim()
                            val quotedVal = if (valPart.contains(' ')) "\"$valPart\"" else valPart
                            "$ns:$quotedVal"
                        } else if (body.contains(' ')) {
                            "tag:\"$body\""
                        } else {
                            "tag:$body"
                        }
                        add(if (neg) "-$formatted" else formatted)
                    }
                }
            if (pagesText.isNotEmpty()) {
                val p = if (pagesText.startsWith("pages:", ignoreCase = true)) pagesText else "pages:$pagesText"
                add(p)
            }
            favoritesText.toIntOrNull()?.let { fav ->
                if (fav > 0) add("favorites:>$fav")
            }
        }

        if (queryParts.isEmpty() && sort == "date") {
            return getLatestMangaList(page)
        }

        val finalQuery = if (queryParts.isEmpty()) "pages:>0" else queryParts.joinToString(" ")
        return searchApi(page = page, query = finalQuery, sort = sort)
    }

    private suspend fun searchApi(page: Int, query: String, sort: String): MangasPage {
        val url = "$baseUrl/api/v2/search".toHttpUrl().newBuilder()
            .addQueryParameter("query", query)
            .addQueryParameter("sort", sort)
            .addQueryParameter("page", page.toString())
            .build()

        val dto = client.get(url, Fetch.XHR).parseAs<NHentaiPaginatedDto>()
        return MangasPage(
            mangas = dto.result.map { it.toSManga(shortenTitles) },
            hasNextPage = page < dto.numPages,
        )
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrlHost) return null
        val id = extractGalleryId(url.encodedPath) ?: return null
        return fetchGallery(id).toSManga(shortenTitles)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val id = extractGalleryId(manga.url) ?: throw IOException("Invalid NHentai URL: ${manga.url}")
        val dto = fetchGallery(id)
        return SMangaUpdate(
            manga = { if (fetchDetails) dto.toSManga(shortenTitles) else manga },
            chapters = { if (fetchChapters) listOf(dto.toSChapter()) else chapters },
        )
    }

    override val supportsRelatedMangas: Boolean = true

    override suspend fun getRelatedMangaList(manga: SManga): List<SManga> {
        val id = extractGalleryId(manga.url) ?: return emptyList()
        val dto = client.get("$baseUrl/api/v2/galleries/$id/related", Fetch.XHR)
            .parseAs<NHentaiRelatedDto>()
        return dto.result.map { it.toSManga(shortenTitles) }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val id = extractGalleryId(chapter.url) ?: throw IOException("Invalid NHentai chapter URL: ${chapter.url}")
        val dto = fetchGallery(id)
        if (dto.pages.isEmpty()) {
            throw IOException("No pages found for gallery #$id")
        }
        return dto.pages
            .sortedBy { it.number }
            .mapIndexed { index, page ->
                Page(index, imageUrl = resolveImageCdnUrl(index, page.path))
            }
    }

    private suspend fun fetchGallery(id: String): NHentaiGalleryDto = client.get("$baseUrl/api/v2/galleries/$id", Fetch.XHR).parseAs<NHentaiGalleryDto>()

    private fun extractGalleryId(url: String): String? = GALLERY_PATH_REGEX.find(url)?.groupValues?.get(1)

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        SortFilter(),
        LanguageFilter("Default ($defaultLanguage)"),
        CategoryFilter(),
        Filter.Separator(),
        TagsFilter(),
        PagesFilter(),
        FavoritesFilter(),
    )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_DEFAULT_LANGUAGE
            title = "Default language"
            summary = "Used for Popular, Latest, and searches when Language filter is set to Default."
            entries = LanguageFilter.LANGUAGES.map { it.first }.toTypedArray()
            entryValues = LanguageFilter.LANGUAGES.map { it.second }.toTypedArray()
            setDefaultValue("all")
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_POPULAR_SORT
            title = "Popular timeframe"
            summary = "%s"
            entries = arrayOf("Today", "This Week", "This Month", "All Time")
            entryValues = arrayOf("popular-today", "popular-week", "popular-month", "popular")
            setDefaultValue("popular-today")
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_SHORTEN_TITLES
            title = "Shorten gallery titles"
            summary = "Strip [Author], (Event), and [Translation] tags from titles."
            setDefaultValue(false)
        }.also(screen::addPreference)
    }

    private val defaultLanguage: String
        get() = preferences.getString(PREF_DEFAULT_LANGUAGE, "all") ?: "all"

    private val popularSort: String
        get() = preferences.getString(PREF_POPULAR_SORT, "popular-today") ?: "popular-today"

    private val shortenTitles: Boolean
        get() = preferences.getBoolean(PREF_SHORTEN_TITLES, false)

    companion object {
        private const val PAGE_SIZE = 25

        private const val PREF_DEFAULT_LANGUAGE = "default_language"
        private const val PREF_POPULAR_SORT = "popular_sort"
        private const val PREF_SHORTEN_TITLES = "shorten_titles"

        private val GALLERY_CODE_REGEX = Regex("""^#?(\d+)$""")
        private val GALLERY_PATH_REGEX = Regex("""/g/(\d+)""")
    }
}

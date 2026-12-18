package eu.kanade.tachiyomi.extension.all.hitomi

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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.io.IOException

@Source
abstract class Hitomi :
    KeiSource(),
    ConfigurableSource {

    private val preferences = getPreferences()
    private val nozomi = HitomiNozomi { headers }

    private val baseUrlHost: String
        get() = baseUrl.toHttpUrl().host

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = apply {
        rateLimit(6) { it.host.endsWith(HitomiNozomi.CDN_DOMAIN) || it.host == baseUrlHost }
        addInterceptor(staleGgRetryInterceptor())
    }

    override fun Headers.Builder.configureHeaders(): Headers.Builder = apply {
        set("Referer", "$baseUrl/")
    }

    private fun staleGgRetryInterceptor(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        val response = chain.proceed(request)

        val url = request.url
        val isCdnImage = url.host.endsWith(HitomiNozomi.CDN_DOMAIN) &&
            !url.pathSegments.contains("galleries") &&
            (url.encodedPath.endsWith(".webp") || url.encodedPath.endsWith(".avif"))

        if (response.code != 404 || !isCdnImage) {
            return@Interceptor response
        }

        val currentB = nozomi.getCachedGgConfig()?.bPath
        val refreshed = runCatching {
            runBlocking { nozomi.getGgConfig(chain.proceedClientPlaceholder(), forceRefresh = true) }
        }.getOrNull()

        if (refreshed == null || refreshed.bPath == currentB) {
            return@Interceptor response
        }

        val rewrittenUrl = refreshed.rewriteImageUrl(url) ?: return@Interceptor response
        if (rewrittenUrl == url) return@Interceptor response

        response.close()
        chain.proceed(request.newBuilder().url(rewrittenUrl).build())
    }

    private fun Interceptor.Chain.proceedClientPlaceholder(): OkHttpClient = client

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val path = "popular/$popularPeriod-$defaultLanguage.nozomi"
        val nozomiPage = nozomi.fetchNozomiRange(client, path, page)
        return buildMangasPage(nozomiPage)
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val path = "index-$defaultLanguage.nozomi"
        val nozomiPage = nozomi.fetchNozomiRange(client, path, page)
        return buildMangasPage(nozomiPage)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val sortMode = filters.firstInstanceOrNull<SortFilter>()?.selected ?: HitomiNozomi.SortMode.DATE_ADDED
        val language = filters.firstInstanceOrNull<LanguageFilter>()?.selected ?: defaultLanguage
        val typeFilter = filters.firstInstanceOrNull<TypeFilter>()?.selected ?: "all"
        val tagsText = filters.firstInstanceOrNull<TagsFilter>()?.state.orEmpty().trim()

        val combinedQuery = listOf(query.trim(), tagsText)
            .filter { it.isNotEmpty() }
            .joinToString(" ")

        val nozomiPage = nozomi.searchGalleries(
            client = client,
            query = combinedQuery,
            sortMode = sortMode,
            language = language,
            typeFilter = typeFilter,
            page = page,
        )
        return buildMangasPage(nozomiPage)
    }

    private suspend fun buildMangasPage(nozomiPage: HitomiNozomi.NozomiPage): MangasPage {
        if (nozomiPage.ids.isEmpty()) {
            return MangasPage(emptyList(), hasNextPage = false)
        }

        val gg = nozomi.getGgConfig(client)
        val mangas = coroutineScope {
            nozomiPage.ids.map { id ->
                async {
                    runCatching { fetchGalleryDto(id.toString()).toSManga(gg) }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }

        return MangasPage(mangas, nozomiPage.hasNextPage)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrlHost) return null
        val id = extractGalleryId(url.toString()) ?: return null
        val gg = nozomi.getGgConfig(client)
        return fetchGalleryDto(id).toSManga(gg)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val id = extractGalleryId(manga.url) ?: throw IOException("Invalid Hitomi gallery URL: ${manga.url}")
        val dto = fetchGalleryDto(id)
        val gg = nozomi.getGgConfig(client)

        return SMangaUpdate(
            manga = { if (fetchDetails) dto.toSManga(gg) else manga },
            chapters = {
                if (fetchChapters) {
                    if (!dto.isPlayableGallery) {
                        emptyList()
                    } else {
                        listOf(dto.toSChapter())
                    }
                } else {
                    chapters
                }
            },
        )
    }

    override val supportsRelatedMangas: Boolean = true

    override suspend fun getRelatedMangaList(manga: SManga): List<SManga> {
        val relatedArray = manga.memo["related"] as? JsonArray ?: return emptyList()
        val relatedIds = relatedArray.mapNotNull { (it as? JsonPrimitive)?.content?.toIntOrNull() }
        if (relatedIds.isEmpty()) return emptyList()

        val gg = nozomi.getGgConfig(client)
        return coroutineScope {
            relatedIds.take(10).map { id ->
                async {
                    runCatching { fetchGalleryDto(id.toString()).toSManga(gg) }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val id = extractGalleryId(chapter.url) ?: throw IOException("Invalid Hitomi chapter URL: ${chapter.url}")
        val dto = fetchGalleryDto(id)
        val files = dto.files
        if (files.isNullOrEmpty()) {
            throw IOException("No image pages found (video-only anime galleries are not supported)")
        }

        val gg = nozomi.getGgConfig(client, forceRefresh = false)
        return files.mapIndexed { index, file ->
            Page(index, imageUrl = gg.pageUrl(file, preferAvif))
        }
    }

    private suspend fun fetchGalleryDto(id: String): HitomiGalleryDto {
        val js = client.get(
            url = "${HitomiNozomi.LTN_BASE}/galleries/$id.js",
            headers = headers,
            fetch = Fetch.XHR,
        ).use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} loading gallery $id")
            }
            response.body.string()
        }

        val jsonStart = js.indexOf('{')
        val jsonEnd = js.lastIndexOf('}')
        if (jsonStart < 0 || jsonEnd < jsonStart) {
            throw IOException("Malformed galleryinfo payload for $id")
        }
        return js.substring(jsonStart, jsonEnd + 1).parseAs<HitomiGalleryDto>()
    }

    private fun extractGalleryId(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#')
        return GALLERY_ID_REGEX.find(path)?.groupValues?.get(1)
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        SortFilter(),
        LanguageFilter("Default ($defaultLanguage)"),
        TypeFilter(),
        Filter.Separator(),
        TagsFilter(),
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
            key = PREF_POPULAR_PERIOD
            title = "Popular timeframe"
            summary = "%s"
            entries = arrayOf("Today", "This Week", "This Month", "This Year")
            entryValues = arrayOf("today", "week", "month", "year")
            setDefaultValue("year")
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_PREFER_AVIF
            title = "Prefer AVIF images"
            summary = "Use smaller AVIF images instead of WebP when available (requires Android 12+ or AVIF decoder)."
            setDefaultValue(false)
        }.also(screen::addPreference)
    }

    private val defaultLanguage: String
        get() = preferences.getString(PREF_DEFAULT_LANGUAGE, "all") ?: "all"

    private val popularPeriod: String
        get() = preferences.getString(PREF_POPULAR_PERIOD, "year") ?: "year"

    private val preferAvif: Boolean
        get() = preferences.getBoolean(PREF_PREFER_AVIF, false)

    companion object {
        private const val PREF_DEFAULT_LANGUAGE = "default_language"
        private const val PREF_POPULAR_PERIOD = "popular_period"
        private const val PREF_PREFER_AVIF = "prefer_avif"

        private val GALLERY_ID_REGEX = Regex("""(\d+)\.html$""")
    }
}

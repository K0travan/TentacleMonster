package eu.kanade.tachiyomi.extension.en.allmanga

import android.net.Uri
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferences
import keiyoushi.utils.getTurnstileToken
import keiyoushi.utils.graphQLBody
import keiyoushi.utils.parseAs
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okio.ByteString.Companion.encodeUtf8
import java.io.IOException

@Source
abstract class AllManga :
    KeiSource(),
    ConfigurableSource {

    private val preferences = getPreferences()
    private val aaCrypto = AaCrypto(baseUrl)
    private val turnstileMutex = Mutex()

    private val baseUrlHost: String
        get() = baseUrl.toHttpUrl().host

    private val apiHost: String
        get() = AaCrypto.API_URL.toHttpUrl().host

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = apply {
        rateLimit(3) { it.host == apiHost || it.host == baseUrlHost }
    }

    override fun Headers.Builder.configureHeaders(): Headers.Builder = apply {
        set("Accept", "application/json")
        set("Origin", baseUrl)
        set("Referer", "$baseUrl/")
    }

    private fun apiHeaders(includeBuildId: Boolean = true): Headers = headersBuilder().apply {
        if (includeBuildId) {
            set("x-build-id", AaCrypto.BUILD_ID)
        }
    }.build()

    override suspend fun getPopularMangaList(page: Int): MangasPage = queryMangaList(
        page = page,
        sortBy = "Top",
    )

    override suspend fun getLatestMangaList(page: Int): MangasPage = queryMangaList(
        page = page,
        sortBy = null,
    )

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val sortBy = filters.firstInstanceOrNull<SortFilter>()?.selected
        val country = filters.firstInstanceOrNull<CountryOriginFilter>()?.selected ?: "ALL"
        val translation = filters.firstInstanceOrNull<TranslationFilter>()?.selected ?: "sub"
        val year = filters.firstInstanceOrNull<YearFilter>()?.state?.trim()?.toIntOrNull()
        val genreFilter = filters.firstInstanceOrNull<GenreFilter>()

        return queryMangaList(
            page = page,
            query = query.trim().takeIf { it.isNotEmpty() },
            sortBy = sortBy,
            countryOrigin = country,
            translationType = translation,
            year = year,
            includedGenres = genreFilter?.included.orEmpty(),
            excludedGenres = genreFilter?.excluded.orEmpty(),
        )
    }

    private suspend fun queryMangaList(
        page: Int,
        query: String? = null,
        sortBy: String? = null,
        countryOrigin: String = "ALL",
        translationType: String = "sub",
        year: Int? = null,
        includedGenres: List<String> = emptyList(),
        excludedGenres: List<String> = emptyList(),
    ): MangasPage {
        val searchObj = buildJsonObject {
            put("allowAdult", allowAdult)
            put("allowUnknown", allowUnknown)
            put("isManga", true)
            sortBy?.let { put("sortBy", it) }
            query?.let { put("query", it) }
            year?.let { put("year", it) }
            if (includedGenres.isNotEmpty()) {
                put("genres", buildJsonArray { includedGenres.forEach { add(JsonPrimitive(it)) } })
            }
            if (excludedGenres.isNotEmpty()) {
                put("excludeGenres", buildJsonArray { excludedGenres.forEach { add(JsonPrimitive(it)) } })
            }
        }

        val variables = buildJsonObject {
            put("search", searchObj)
            put("limit", PAGE_LIMIT)
            put("page", page)
            put("translationType", translationType)
            put("countryOrigin", countryOrigin)
        }

        val data = executeGraphQL<MangasDataDto>(
            operation = "mangas",
            query = MANGAS_QUERY,
            queryHash = MANGAS_QUERY_HASH,
            variables = variables,
            requiresSigning = false,
        )

        val connection = data.mangas
        val edges = connection?.edges.orEmpty()
        val mangas = edges.map { it.toSManga(preferEnglishTitle) }
        val total = connection?.pageInfo?.total
        val hasNextPage = if (total != null) {
            page * PAGE_LIMIT < total && edges.isNotEmpty()
        } else {
            edges.size >= PAGE_LIMIT
        }
        return MangasPage(mangas, hasNextPage)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrlHost) return null
        val segments = url.pathSegments
        if (segments.size < 2 || segments[0] != "manga") return null
        val id = segments[1].takeIf { it.isNotBlank() } ?: return null
        return fetchMangaDetailDto(id).toSManga(preferEnglishTitle)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val id = extractMangaId(manga.url)
        val dto = fetchMangaDetailDto(id)
        return SMangaUpdate(
            manga = { if (fetchDetails) dto.toSManga(preferEnglishTitle) else manga },
            chapters = { if (fetchChapters) dto.toSChapters(includeRawChapters) else chapters },
        )
    }

    private suspend fun fetchMangaDetailDto(id: String): MangaDetailDto {
        val variables = buildJsonObject {
            put("_id", id)
            put(
                "search",
                buildJsonObject {
                    put("allowAdult", allowAdult)
                    put("allowUnknown", allowUnknown)
                    put("denyEcchi", false)
                    put("forMe", false)
                },
            )
        }
        val data = executeGraphQL<MangaDataDto>(
            operation = "manga",
            query = MANGA_QUERY,
            queryHash = MANGA_QUERY_HASH,
            variables = variables,
            requiresSigning = false,
        )
        return data.manga ?: throw IOException("Manga not found: $id")
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val (mangaId, chapterString, translationType) = parseChapterParams(chapter.url)
        val collectedEdges = mutableListOf<ChapterEdgeDto>()
        var offset = 0

        while (true) {
            val connection = fetchChapterPagesConnection(
                mangaId = mangaId,
                chapterString = chapterString,
                translationType = translationType,
                offset = offset,
            )

            collectedEdges += connection.edges
            val urls = selectBestPageUrls(collectedEdges)
            if (urls.isNotEmpty()) {
                return urls.mapIndexed { index, url -> Page(index, imageUrl = url) }
            }

            val total = connection.pageInfo?.total ?: 0
            offset += CHAPTER_EDGES_LIMIT
            if (connection.edges.isEmpty() || offset >= total) {
                break
            }
        }

        throw IOException("No readable pages found for chapter $chapterString")
    }

    private suspend fun fetchChapterPagesConnection(
        mangaId: String,
        chapterString: String,
        translationType: String,
        offset: Int,
    ): ChapterPagesConnectionDto {
        val variables = buildJsonObject {
            put("mangaId", mangaId)
            put("translationType", translationType)
            put("chapterString", chapterString)
            put("limit", CHAPTER_EDGES_LIMIT)
            put("offset", offset)
        }
        val data = executeGraphQL<ChapterPagesDataDto>(
            operation = "chapterPages",
            query = CHAPTER_PAGES_QUERY,
            queryHash = CHAPTER_PAGES_QUERY_HASH,
            variables = variables,
            requiresSigning = true,
        )
        return data.chapterPages ?: ChapterPagesConnectionDto()
    }

    private suspend inline fun <reified T> executeGraphQL(
        operation: String,
        query: String,
        queryHash: String,
        variables: JsonObject,
        requiresSigning: Boolean,
    ): T {
        var captchaToken: String? = null
        var refreshedCrypto = false
        var solvedCaptcha = false

        while (true) {
            val extensions = if (requiresSigning || captchaToken != null) {
                aaCrypto.buildExtensions(
                    client = client,
                    queryHash = queryHash,
                    requiresSigning = requiresSigning,
                    captchaToken = captchaToken,
                )
            } else {
                null
            }
            val body = graphQLBody(
                query = query,
                variables = variables,
                extensions = extensions,
            )
            val result = client.post(AaCrypto.API_URL, apiHeaders(), Fetch.XHR, body)
                .parseAs<GraphQLResult<JsonObject>>()

            val errors = result.errors.orEmpty()
            val errorCodes = errors.flatMap { it.errorCodes() }

            if (requiresSigning && !refreshedCrypto && errorCodes.any { it in AaCrypto.RETRYABLE_CRYPTO_ERRORS }) {
                refreshedCrypto = true
                aaCrypto.invalidate()
                continue
            }

            if (!solvedCaptcha && errorCodes.any { it.contains("NEED_CAPTCHA", ignoreCase = true) }) {
                solvedCaptcha = true
                captchaToken = turnstileMutex.withLock {
                    getTurnstileToken(
                        url = "$baseUrl/",
                        siteKey = AaCrypto.TURNSTILE_SITE_KEY,
                    )
                }
                continue
            }

            val dataObj = result.data
                ?: throw IOException("[$operation] " + errors.joinToString { it.message }.ifBlank { "Empty GraphQL response" })

            val encrypted = (dataObj["tobeparsed"] as? JsonPrimitive)
                ?.takeIf { it.isString && it.content.isNotBlank() }
                ?.content
            if (encrypted != null) {
                val decryptedJson = aaCrypto.decryptToBeParsed(client, encrypted)
                return decryptedJson.parseAs<T>()
            }

            if (errors.isNotEmpty() && dataObj.values.all { it is JsonNull }) {
                val msg = errors.joinToString { it.message }
                if (solvedCaptcha && msg.contains("NEED_CAPTCHA", ignoreCase = true)) {
                    throw IOException("[$operation] NEED_CAPTCHA after Turnstile verification. Open AllManga in WebView to verify.")
                }
                throw IOException("[$operation] $msg")
            }

            return dataObj.parseAs<T>()
        }
    }

    private fun selectBestPageUrls(edges: List<ChapterEdgeDto>): List<String> {
        if (edges.isEmpty()) return emptyList()

        val preferred = edges
            .filter { edge ->
                val name = edge.sourceName
                !name.isNullOrBlank() && name != "unkonw" && !name.contains("Wp-")
            }
            .groupBy { "${it.streamerId.orEmpty()}|${it.sourceName.orEmpty()}" }
            .values
            .mapNotNull { group -> group.maxByOrNull { it.priority ?: 0.0 } }
            .sortedByDescending { it.priority ?: 0.0 }

        for (edge in preferred) {
            val urls = edge.resolvePageUrls()
            if (urls.isNotEmpty()) return urls
        }

        for (edge in edges.sortedByDescending { it.priority ?: 0.0 }) {
            val urls = edge.resolvePageUrls()
            if (urls.isNotEmpty()) return urls
        }

        return emptyList()
    }

    private fun extractMangaId(url: String): String {
        val path = url.substringBefore('?').substringBefore('#')
        val afterManga = path.substringAfter("/manga/", missingDelimiterValue = "")
        if (afterManga.isNotEmpty()) {
            return afterManga.substringBefore('/').trim()
        }
        return path.trim('/').substringBefore('/')
    }

    private fun parseChapterParams(url: String): Triple<String, String, String> {
        val clean = url.substringBefore('?').substringBefore('#').trim('/')
        val segments = clean.split('/')
        if (segments.size < 3 || segments[0] != "manga") {
            throw IOException("Invalid chapter URL: $url")
        }
        val mangaId = segments[1]
        val slug = segments[2].removePrefix("chapter-")
        val translationType = slug.substringAfterLast('-', "sub")
        val chapterString = Uri.decode(slug.substringBeforeLast('-'))
        return Triple(mangaId, chapterString, translationType)
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        SortFilter(),
        CountryOriginFilter(),
        TranslationFilter(),
        YearFilter(),
        Filter.Separator(),
        GenreFilter(),
    )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_PREFER_ENGLISH
            title = "Prefer English titles"
            summary = "Use English titles instead of romaji titles when available."
            setDefaultValue(true)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_ALLOW_ADULT
            title = "Show 18+ / Adult titles"
            summary = "Include adult titles in Popular, Latest, and Search results."
            setDefaultValue(false)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_ALLOW_UNKNOWN
            title = "Show titles without chapters"
            summary = "Include entries that have 0 indexed chapters."
            setDefaultValue(false)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_INCLUDE_RAW
            title = "Include RAW chapters"
            summary = "Show untranslated RAW chapters alongside English/Sub chapters when available."
            setDefaultValue(false)
        }.also(screen::addPreference)
    }

    private val preferEnglishTitle: Boolean
        get() = preferences.getBoolean(PREF_PREFER_ENGLISH, true)

    private val allowAdult: Boolean
        get() = preferences.getBoolean(PREF_ALLOW_ADULT, false)

    private val allowUnknown: Boolean
        get() = preferences.getBoolean(PREF_ALLOW_UNKNOWN, false)

    private val includeRawChapters: Boolean
        get() = preferences.getBoolean(PREF_INCLUDE_RAW, false)

    companion object {
        private const val PAGE_LIMIT = 26
        private const val CHAPTER_EDGES_LIMIT = 10

        private const val PREF_PREFER_ENGLISH = "prefer_english_title"
        private const val PREF_ALLOW_ADULT = "allow_adult"
        private const val PREF_ALLOW_UNKNOWN = "allow_unknown"
        private const val PREF_INCLUDE_RAW = "include_raw"

        private const val MANGAS_QUERY = """
query(
  ${'$'}search: SearchInput
  ${'$'}limit: Int
  ${'$'}page: Int
  ${'$'}translationType: VaildTranslationTypeMangaEnumType
  ${'$'}countryOrigin: VaildCountryOriginEnumType
) {
  mangas(
    search: ${'$'}search
    limit: ${'$'}limit
    page: ${'$'}page
    translationType: ${'$'}translationType
    countryOrigin: ${'$'}countryOrigin
  ) {
    pageInfo {
      total
    }
    edges {
      _id
      name
      englishName
      thumbnail
    }
  }
}
"""

        private const val MANGA_QUERY = """
query(
  ${'$'}_id: String!
  ${'$'}search: SearchInput
) {
  manga(
    _id: ${'$'}_id
    search: ${'$'}search
  ) {
    _id
    name
    englishName
    nativeName
    altNames
    description
    thumbnail
    banner
    authors
    genres
    tags
    status
    score
    averageScore
    malId
    aniListId
    rating
    type
    countryOfOrigin
    isAdult
    availableChaptersDetail
    lastChapterDate
    lastChapterInfo
  }
}
"""

        private const val CHAPTER_PAGES_QUERY = """
query(
  ${'$'}mangaId: String!
  ${'$'}translationType: VaildTranslationTypeMangaEnumType!
  ${'$'}chapterString: String!
  ${'$'}limit: Int!
  ${'$'}offset: Int
) {
  chapterPages(
    mangaId: ${'$'}mangaId
    translationType: ${'$'}translationType
    chapterString: ${'$'}chapterString
    limit: ${'$'}limit
    offset: ${'$'}offset
  ) {
    edges {
      streamerId
      sourceName
      pictureUrls
      pictureUrlHead
      priority
    }
    pageInfo {
      total
    }
    manga {
      _id
      name
      countryOfOrigin
    }
  }
}
"""

        private val MANGAS_QUERY_HASH = MANGAS_QUERY.encodeUtf8().sha256().hex()
        private val MANGA_QUERY_HASH = MANGA_QUERY.encodeUtf8().sha256().hex()
        private val CHAPTER_PAGES_QUERY_HASH = CHAPTER_PAGES_QUERY.encodeUtf8().sha256().hex()
    }
}

package eu.kanade.tachiyomi.extension.all.ehentai

import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.addCookie
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.attrOrNull
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferences
import keiyoushi.utils.tryParseDateTime
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonElement
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

@Source
abstract class EHentai :
    KeiSource(),
    ConfigurableSource {

    private val preferences = getPreferences()
    private val pageCursors = ConcurrentHashMap<String, String>()

    private val baseUrlHost: String
        get() = baseUrl.toHttpUrl().host

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = apply {
        rateLimit(3) { it.host == baseUrlHost }
        addCookie("nw" to "1")
    }

    override fun Headers.Builder.configureHeaders(): Headers.Builder = apply {
        set("Referer", "$baseUrl/")
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val doc = fetchDocument("$baseUrl/popular".toHttpUrl())
        val mangas = parseGalleryList(doc)
        return MangasPage(mangas = mangas, hasNextPage = false)
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage = fetchGalleryListing(page = page, initialUrl = baseUrl.toHttpUrl(), cacheKey = "latest")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val cleanQuery = query.trim()
        val sort = filters.firstInstanceOrNull<SortFilter>()?.selectedValue ?: "latest"
        val disabledCats = filters.firstInstanceOrNull<CategoryGroup>()?.disabledMask() ?: 0
        val minRating = filters.firstInstanceOrNull<RatingFilter>()?.selectedValue ?: "0"
        val minPages = filters.firstInstanceOrNull<MinPagesFilter>()?.state?.trim().orEmpty()
        val maxPages = filters.firstInstanceOrNull<MaxPagesFilter>()?.state?.trim().orEmpty()
        val advOptions = filters.firstInstanceOrNull<AdvancedGroup>()?.state.orEmpty().filter { it.state }

        val directMatch = GALLERY_ID_TOKEN_REGEX.find(cleanQuery)
        if (
            directMatch != null &&
            cleanQuery.matches(DIRECT_GALLERY_INPUT_REGEX)
        ) {
            val gid = directMatch.groupValues[1]
            val token = directMatch.groupValues[2]
            val doc = fetchDocument("$baseUrl/g/$gid/$token/".toHttpUrl())
            val manga = parseGalleryDetails(doc, "/g/$gid/$token/")
            return MangasPage(listOf(manga), hasNextPage = false)
        }

        val hasAdvSearch = minRating != "0" || minPages.isNotEmpty() || maxPages.isNotEmpty() || advOptions.isNotEmpty()
        if (sort == "popular" && cleanQuery.isEmpty() && disabledCats == 0 && !hasAdvSearch) {
            return getPopularMangaList(page)
        }

        val url = baseUrl.toHttpUrl().newBuilder().apply {
            if (cleanQuery.isNotEmpty()) {
                addQueryParameter("f_search", cleanQuery)
            }
            if (disabledCats != 0) {
                addQueryParameter("f_cats", disabledCats.toString())
            }
            if (hasAdvSearch) {
                addQueryParameter("advsearch", "1")
                if (minRating != "0") {
                    addQueryParameter("f_srdd", minRating)
                }
                if (minPages.isNotEmpty()) {
                    addQueryParameter("f_spf", minPages)
                }
                if (maxPages.isNotEmpty()) {
                    addQueryParameter("f_spt", maxPages)
                }
                for (option in advOptions) {
                    addQueryParameter(option.param, "on")
                }
            }
        }.build()

        return fetchGalleryListing(page = page, initialUrl = url, cacheKey = url.toString())
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (!fetchDetails && !fetchChapters) {
            return SMangaUpdate(manga, chapters)
        }

        val galleryPath = normalizeGalleryPath(manga.url)
        val doc = fetchDocument((baseUrl + galleryPath).toHttpUrl())

        val updatedManga = if (fetchDetails) {
            parseGalleryDetails(doc, galleryPath)
        } else {
            manga
        }

        val updatedChapters = if (fetchChapters) {
            listOf(parseSingleChapter(doc, galleryPath))
        } else {
            chapters
        }

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val galleryPath = normalizeGalleryPath(chapter.url)
        val baseGalleryUrl = (baseUrl + galleryPath).toHttpUrl()
        val firstDoc = fetchDocument(baseGalleryUrl)

        val lastPageIndex = firstDoc.select("table.ptt a[href]")
            .mapNotNull { it.attr("href").toHttpUrlOrNull()?.queryParameter("p")?.toIntOrNull() }
            .maxOrNull() ?: 0

        val allPagePaths = mutableListOf<String>()
        allPagePaths += extractGalleryPagePaths(firstDoc)

        if (lastPageIndex > 0) {
            val semaphore = Semaphore(3)
            val remainingDocs = coroutineScope {
                (1..lastPageIndex).map { pageIdx ->
                    async {
                        semaphore.withPermit {
                            val pagedUrl = baseGalleryUrl.newBuilder()
                                .setQueryParameter("p", pageIdx.toString())
                                .build()
                            fetchDocument(pagedUrl)
                        }
                    }
                }.awaitAll()
            }
            for (pageDoc in remainingDocs) {
                allPagePaths += extractGalleryPagePaths(pageDoc)
            }
        }

        val uniquePaths = allPagePaths.distinct()
        if (uniquePaths.isEmpty()) {
            throw IOException("No pages found for gallery")
        }

        return uniquePaths.mapIndexed { index, path ->
            Page(index = index, url = path)
        }
    }

    override suspend fun getImageUrl(page: Page): String {
        val pageUrl = if (page.url.startsWith("http")) {
            page.url
        } else {
            baseUrl + page.url
        }
        val doc = fetchDocument(pageUrl.toHttpUrl())

        if (loadOriginalImages) {
            val fullUrl = doc.selectFirst("#i6 a[href*=\"fullimg\"], #i7 a[href*=\"fullimg\"]")
                ?.attrOrNull("abs:href")
            if (fullUrl != null) {
                return fullUrl
            }
        }

        val imgUrl = doc.selectFirst("img#img")?.attrOrNull("abs:src")
            ?: throw IOException("Failed to locate image element on page")

        if (imgUrl.contains("/509.gif", ignoreCase = true)) {
            throw IOException("E-Hentai image viewing limit reached (509)")
        }

        return imgUrl
    }

    override fun getFilterList(data: JsonElement?): FilterList = buildEHentaiFilterList()

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_JAPANESE_TITLE
            title = "Use Japanese Titles"
            summary = "Prefer Japanese gallery titles when available"
            setDefaultValue(false)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_NAMESPACE_TAGS
            title = "Include Tag Namespaces"
            summary = "Show tag prefixes such as female:, parody:, artist:"
            setDefaultValue(true)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_ORIGINAL_IMAGES
            title = "Load Original Images"
            summary = "Use original source files when signed into an E-Hentai account"
            setDefaultValue(false)
        }.also(screen::addPreference)
    }

    private suspend fun fetchGalleryListing(
        page: Int,
        initialUrl: HttpUrl,
        cacheKey: String,
    ): MangasPage {
        val targetUrl = if (page <= 1) {
            initialUrl
        } else {
            val cursor = pageCursors["$cacheKey|$page"]
                ?: return MangasPage(emptyList(), hasNextPage = false)
            cursor.toHttpUrl()
        }

        val doc = fetchDocument(targetUrl)
        val mangas = parseGalleryList(doc)
        val nextUrl = doc.selectFirst("a#unext[href], a#dnext[href]")?.attrOrNull("abs:href")
        if (nextUrl != null) {
            pageCursors["$cacheKey|${page + 1}"] = nextUrl
        } else {
            pageCursors.remove("$cacheKey|${page + 1}")
        }

        return MangasPage(
            mangas = mangas,
            hasNextPage = nextUrl != null,
        )
    }

    private suspend fun fetchDocument(url: HttpUrl): Document {
        val doc = client.get(url, Fetch.DOCUMENT).asJsoup()
        val bodyText = doc.body().text()
        if (bodyText.contains("Your IP address has been temporarily banned", ignoreCase = true)) {
            throw IOException("E-Hentai temporarily rate-limited this IP; please wait and try again")
        }

        val warningBypass = doc.selectFirst("a[href*=\"nw=session\"], a[href*=\"nw=always\"]")
            ?.attrOrNull("abs:href")
        if (warningBypass != null && doc.selectFirst("h1#gn") == null && doc.selectFirst("img#img") == null) {
            return client.get(warningBypass.toHttpUrl(), Fetch.DOCUMENT).asJsoup()
        }

        return doc
    }

    private fun parseGalleryList(doc: Document): List<SManga> {
        val cards: List<Triple<Element, Element, Element?>> = when {
            doc.selectFirst("table.itg.gltc") != null -> {
                doc.select("table.itg.gltc tr:has(td.gl3c a)").mapNotNull { row ->
                    val link = row.selectFirst("td.gl3c a[href*=\"/g/\"]") ?: return@mapNotNull null
                    val title = row.selectFirst("td.gl3c .glink") ?: link
                    val img = row.selectFirst("td.gl2c .glthumb img")
                    Triple(link, title, img)
                }
            }
            doc.selectFirst("table.itg.glte") != null -> {
                doc.select("table.itg.glte tr:has(td.gl1e a)").mapNotNull { row ->
                    val link = row.selectFirst("td.gl3e a[href*=\"/g/\"], td.gl1e a[href*=\"/g/\"]")
                        ?: return@mapNotNull null
                    val title = row.selectFirst(".glink") ?: link
                    val img = row.selectFirst("td.gl1e img")
                    Triple(link, title, img)
                }
            }
            doc.selectFirst("table.itg.gltm") != null -> {
                doc.select("table.itg.gltm tr:has(td.gl3m a)").mapNotNull { row ->
                    val link = row.selectFirst("td.gl3m a[href*=\"/g/\"]") ?: return@mapNotNull null
                    val title = row.selectFirst("td.gl3m .glink") ?: link
                    val img = row.selectFirst("td.gl2m .glthumb img")
                    Triple(link, title, img)
                }
            }
            doc.selectFirst("div.itg.gld") != null -> {
                doc.select("div.itg.gld > div.gl1t").mapNotNull { card ->
                    val link = card.selectFirst("a[href*=\"/g/\"]") ?: return@mapNotNull null
                    val title = card.selectFirst(".gl4t .glink, .glink") ?: link
                    val img = card.selectFirst(".gl3t img, img")
                    Triple(link, title, img)
                }
            }
            else -> emptyList()
        }

        return cards.mapNotNull { (link, titleEl, imgEl) ->
            val href = link.attrOrNull("abs:href") ?: return@mapNotNull null
            val path = normalizeGalleryPath(href)
            SManga(
                url = path,
                title = titleEl.text().trim(),
                thumbnailUrl = extractThumbUrl(imgEl),
            )
        }
    }

    private fun parseGalleryDetails(doc: Document, galleryPath: String): SManga {
        val enTitle = doc.selectFirst("h1#gn")?.text()?.trim().orEmpty()
        val jpTitle = doc.selectFirst("h1#gj")?.text()?.trim().orEmpty()
        val selectedTitle = when {
            preferJapaneseTitle && jpTitle.isNotEmpty() -> jpTitle
            enTitle.isNotEmpty() -> enTitle
            jpTitle.isNotEmpty() -> jpTitle
            else -> galleryPath
        }

        val category = doc.selectFirst("#gdc .cs, #gdc .cn")?.text()?.trim()
        val uploader = doc.selectFirst("#gdn a")?.text()?.trim()
        val meta = buildMap {
            for (row in doc.select("#gdd tr")) {
                val key = row.selectFirst("td.gdt1")?.text()?.trim()?.removeSuffix(":") ?: continue
                val value = row.selectFirst("td.gdt2")?.text()?.replace('\u00A0', ' ')?.trim() ?: continue
                put(key, value)
            }
        }
        val rating = doc.selectFirst("#rating_label")?.text()?.trim()

        val tagEntries = mutableListOf<Pair<String, String>>()
        for (row in doc.select("#taglist tr")) {
            val namespace = row.selectFirst("td.tc")?.text()?.trim()?.removeSuffix(":") ?: ""
            for (anchor in row.select("a")) {
                val tag = anchor.text().trim()
                if (tag.isNotEmpty()) {
                    tagEntries += namespace to tag
                }
            }
        }

        val artists = tagEntries.filter { it.first == "artist" }.map { it.second }
        val groups = tagEntries.filter { it.first == "group" }.map { it.second }
        val authorText = groups.ifEmpty { artists }.ifEmpty { listOfNotNull(uploader) }.joinToString(", ").ifEmpty { null }
        val artistText = artists.ifEmpty { listOfNotNull(uploader) }.joinToString(", ").ifEmpty { null }

        val language = meta["Language"]
            ?.removeSuffix("TR")
            ?.trim()
            ?.takeUnless { it.isEmpty() }

        val genres = buildList {
            if (!category.isNullOrEmpty()) add(category)
            if (!language.isNullOrEmpty()) add(language)
            for ((ns, tag) in tagEntries) {
                if (includeTagNamespaces && ns.isNotEmpty()) {
                    add("$ns:$tag")
                } else {
                    add(tag)
                }
            }
        }.distinct()

        val descriptionParts = buildList {
            if (preferJapaneseTitle && enTitle.isNotEmpty() && enTitle != selectedTitle) {
                add("English Title: $enTitle")
            } else if (!preferJapaneseTitle && jpTitle.isNotEmpty() && jpTitle != selectedTitle) {
                add("Japanese Title: $jpTitle")
            }
            category?.let { add("Category: $it") }
            meta["Language"]?.let { add("Language: $it") }
            meta["Length"]?.let { add("Length: $it") }
            meta["File Size"]?.let { add("File Size: $it") }
            rating?.let { add("Rating: $it") }
            meta["Favorited"]?.let { add("Favorited: $it") }
            uploader?.let { add("Uploader: $it") }

            val uploaderComment = doc.selectFirst("#comment_0")?.wholeText()?.trim()
            if (!uploaderComment.isNullOrEmpty()) {
                add("")
                add(uploaderComment)
            }
        }

        val coverStyle = doc.selectFirst("#gd1 > div")?.attrOrNull("style")
        val coverUrl = coverStyle?.let { STYLE_URL_REGEX.find(it)?.groupValues?.getOrNull(1) }

        return SManga(
            url = galleryPath,
            title = selectedTitle,
            thumbnailUrl = coverUrl,
            author = authorText,
            artist = artistText,
            description = descriptionParts.joinToString("\n"),
            genres = genres,
            status = SManga.Status.COMPLETED,
            contentRating = SManga.ContentRating.Adults,
        )
    }

    private fun parseSingleChapter(doc: Document, galleryPath: String): SChapter {
        val posted = doc.select("#gdd tr")
            .firstOrNull { it.selectFirst("td.gdt1")?.text()?.startsWith("Posted") == true }
            ?.selectFirst("td.gdt2")
            ?.text()
            ?.trim()

        val pagesText = doc.select("#gdd tr")
            .firstOrNull { it.selectFirst("td.gdt1")?.text()?.startsWith("Length") == true }
            ?.selectFirst("td.gdt2")
            ?.text()
            ?.trim()

        val uploader = doc.selectFirst("#gdn a")?.text()?.trim()

        return SChapter(
            url = galleryPath,
            name = if (!pagesText.isNullOrEmpty()) "Gallery ($pagesText)" else "Gallery",
            dateUpload = POSTED_FORMATTER.tryParseDateTime(posted, ZoneOffset.UTC),
            chapterNumber = 1f,
            scanlators = listOfNotNull(uploader),
        )
    }

    private fun extractGalleryPagePaths(doc: Document): List<String> = doc.select("#gdt a[href*=\"/s/\"]").mapNotNull { anchor ->
        val abs = anchor.attrOrNull("abs:href") ?: return@mapNotNull null
        abs.toHttpUrlOrNull()?.encodedPath ?: abs
    }

    private fun extractThumbUrl(img: Element?): String? {
        if (img == null) return null
        val dataSrc = img.attrOrNull("data-src")?.takeUnless { it.startsWith("data:") }
        if (dataSrc != null) return dataSrc
        return img.attrOrNull("src")?.takeUnless { it.startsWith("data:") }
    }

    private fun normalizeGalleryPath(rawUrl: String): String {
        val match = GALLERY_ID_TOKEN_REGEX.find(rawUrl)
        return if (match != null) {
            "/g/${match.groupValues[1]}/${match.groupValues[2]}/"
        } else {
            val path = rawUrl.toHttpUrlOrNull()?.encodedPath ?: rawUrl
            if (path.endsWith("/")) path else "$path/"
        }
    }

    private val preferJapaneseTitle: Boolean
        get() = preferences.getBoolean(PREF_JAPANESE_TITLE, false)

    private val includeTagNamespaces: Boolean
        get() = preferences.getBoolean(PREF_NAMESPACE_TAGS, true)

    private val loadOriginalImages: Boolean
        get() = preferences.getBoolean(PREF_ORIGINAL_IMAGES, false)

    companion object {
        private const val PREF_JAPANESE_TITLE = "eh_japanese_title"
        private const val PREF_NAMESPACE_TAGS = "eh_namespace_tags"
        private const val PREF_ORIGINAL_IMAGES = "eh_original_images"

        private val GALLERY_ID_TOKEN_REGEX = Regex("""(?:(?:^|/)g/)?(\d+)/([0-9a-fA-F]+)""")
        private val DIRECT_GALLERY_INPUT_REGEX = Regex("""^(?:https?://[^/]+)?(?:/g/)?\d+/[0-9a-fA-F]+/?$""")
        private val STYLE_URL_REGEX = Regex("""url\(['"]?([^'")]+)['"]?\)""")
        private val POSTED_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)
    }
}

package eu.kanade.tachiyomi.extension.all.hitomi

import keiyoushi.network.Fetch
import keiyoushi.network.call
import keiyoushi.network.fetch
import keiyoushi.network.get
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.ByteString.Companion.encodeUtf8
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Handles Hitomi's `gg.js` CDN routing, `.nozomi` ranged pagination,
 * and `galleriesindex` B-tree binary search index lookups.
 */
internal class HitomiNozomi(
    private val headersProvider: () -> Headers,
) {
    private val ggMutex = Mutex()
    private var cachedGg: GgConfig? = null

    private val indexMutex = Mutex()
    private var cachedIndexVersion: String? = null
    private var cachedIndexVersionAt: Long = 0L

    private val searchCacheLock = Any()
    private val searchCache = object : LinkedHashMap<String, List<Int>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Int>>?): Boolean = size > 10
    }

    suspend fun getGgConfig(client: OkHttpClient, forceRefresh: Boolean = false): GgConfig = ggMutex.withLock {
        val now = System.currentTimeMillis()
        val existing = cachedGg
        if (!forceRefresh && existing != null && (now - existing.fetchedAtMs) < GG_TTL_MS) {
            return@withLock existing
        }

        val js = client.get(
            url = "$LTN_BASE/gg.js",
            headers = headersProvider(),
            fetch = Fetch.SCRIPT,
            cacheControl = CacheControl.FORCE_NETWORK,
        ).use { it.body.string() }

        parseGgJs(js, now).also { cachedGg = it }
    }

    fun getCachedGgConfig(): GgConfig? = cachedGg

    suspend fun invalidateGg() {
        ggMutex.withLock {
            cachedGg = null
        }
    }

    suspend fun fetchNozomiRange(
        client: OkHttpClient,
        path: String,
        page: Int,
        pageSize: Int = PAGE_SIZE,
    ): NozomiPage {
        val url = buildLtnUrl(path)
        val startByte = (page - 1).toLong() * pageSize * 4L
        val endByte = startByte + pageSize * 4L - 1L

        val request = Request.Builder()
            .url(url)
            .headers(headersProvider())
            .header("Range", "bytes=$startByte-$endByte")
            .fetch(Fetch.XHR)
            .build()

        client.call(request, ensureSuccess = false).use { response ->
            if (response.code == 416) {
                return NozomiPage(emptyList(), hasNextPage = false)
            }
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} fetching $url")
            }

            val bytes = response.body.bytes()
            val ids = parseInt32BigEndian(bytes)
            val totalCount = response.header("Content-Range")
                ?.substringAfterLast('/')
                ?.toLongOrNull()
                ?.div(4L)
                ?: ids.size.toLong()
            val hasNext = page.toLong() * pageSize < totalCount && ids.isNotEmpty()
            return NozomiPage(ids, hasNext)
        }
    }

    suspend fun searchGalleries(
        client: OkHttpClient,
        query: String,
        sortMode: SortMode,
        language: String,
        typeFilter: String,
        page: Int,
        pageSize: Int = PAGE_SIZE,
    ): NozomiPage {
        val parsed = parseQuery(query, sortMode, language, typeFilter)

        if (parsed.positiveTerms.isEmpty() && parsed.negativeTerms.isEmpty() && parsed.orGroups.isEmpty() && !parsed.isRandom) {
            val basePath = buildNozomiPath(
                area = "all",
                tag = "index",
                language = parsed.language,
                orderby = parsed.orderby,
                orderbyKey = parsed.orderbyKey,
                compressed = false,
            )
            return fetchNozomiRange(client, basePath, page, pageSize)
        }

        if (
            parsed.positiveTerms.size == 1 &&
            parsed.negativeTerms.isEmpty() &&
            parsed.orGroups.isEmpty() &&
            !parsed.isRandom &&
            !parsed.isAscending &&
            parsed.orderby == "date" &&
            parsed.orderbyKey == "added" &&
            parsed.positiveTerms[0].contains(':')
        ) {
            val (left, right) = splitTerm(parsed.positiveTerms[0])
            val fastPath = when (left) {
                "language" -> "index-$right.nozomi"
                "female", "male" -> "tag/$left:$right-${parsed.language}.nozomi"
                else -> "$left/$right-${parsed.language}.nozomi"
            }
            return fetchNozomiRange(client, fastPath, page, pageSize)
        }

        val cacheKey = "${parsed.canonicalKey}|$pageSize"
        val fullResults = synchronized(searchCacheLock) { searchCache[cacheKey] }
            ?: executeFullSearch(client, parsed).also { computed ->
                if (!parsed.isRandom) {
                    synchronized(searchCacheLock) {
                        searchCache[cacheKey] = computed
                    }
                }
            }

        val fromIndex = (page - 1) * pageSize
        if (fromIndex >= fullResults.size) {
            return NozomiPage(emptyList(), hasNextPage = false)
        }
        val toIndex = minOf(fromIndex + pageSize, fullResults.size)
        return NozomiPage(
            ids = fullResults.subList(fromIndex, toIndex),
            hasNextPage = toIndex < fullResults.size,
        )
    }

    private suspend fun executeFullSearch(client: OkHttpClient, parsed: ParsedSearch): List<Int> = coroutineScope {
        val baseFuture = if (
            parsed.positiveTerms.isEmpty() ||
            (!parsed.positiveTerms[0].contains(':') && parsed.orderbyKey != "added")
        ) {
            async {
                val path = buildNozomiPath(
                    area = "all",
                    tag = "index",
                    language = parsed.language,
                    orderby = parsed.orderby,
                    orderbyKey = parsed.orderbyKey,
                    compressed = true,
                )
                fetchFullNozomi(client, path).toMutableList()
            }
        } else {
            val firstTerm = parsed.positiveTerms[0]
            async {
                resolveTermIds(client, firstTerm, parsed).toMutableList()
            }
        }

        val remainingPositiveStart = if (
            parsed.positiveTerms.isNotEmpty() &&
            (parsed.positiveTerms[0].contains(':') || parsed.orderbyKey == "added")
        ) {
            1
        } else {
            0
        }

        val remainingPositivesDeferred = parsed.positiveTerms
            .drop(remainingPositiveStart)
            .map { term -> async { resolveTermIds(client, term, parsed).toHashSet() } }

        val orDeferred = parsed.orGroups.map { group ->
            async {
                val sets = group.map { term -> async { resolveTermIds(client, term, parsed) } }.awaitAll()
                sets.flatten().toHashSet()
            }
        }

        val negativesDeferred = parsed.negativeTerms.map { term ->
            async { resolveTermIds(client, term, parsed).toHashSet() }
        }

        val base = baseFuture.await()
        val positiveSets = remainingPositivesDeferred.awaitAll()
        val orSets = orDeferred.awaitAll()
        val negativeSets = negativesDeferred.awaitAll()

        var working = base
        for (posSet in positiveSets) {
            working = working.filterTo(mutableListOf()) { it in posSet }
        }
        for (orSet in orSets) {
            working = working.filterTo(mutableListOf()) { it in orSet }
        }
        for (negSet in negativeSets) {
            working = working.filterTo(mutableListOf()) { it !in negSet }
        }

        if (parsed.isAscending) {
            working.reverse()
        } else if (parsed.isRandom) {
            working.shuffle()
        }
        working
    }

    private suspend fun resolveTermIds(
        client: OkHttpClient,
        rawTerm: String,
        parsed: ParsedSearch,
    ): List<Int> {
        val term = rawTerm.replace('_', ' ')
        if (term.contains(':')) {
            val (left, right) = splitTerm(term)
            val area = when (left) {
                "female", "male" -> "tag"
                "language" -> "all"
                else -> left
            }
            val tag = when (left) {
                "female", "male" -> term
                "language" -> "index"
                else -> right
            }
            val lang = if (left == "language") right else parsed.language
            val path = buildNozomiPath(
                area = area,
                tag = tag,
                language = lang,
                orderby = parsed.orderby,
                orderbyKey = parsed.orderbyKey,
                compressed = true,
            )
            return fetchFullNozomi(client, path)
        }

        val version = getGalleriesIndexVersion(client)
        val key = term.encodeUtf8().sha256().toByteArray().copyOfRange(0, 4)
        val dataPointer = bTreeSearch(client, version, key) ?: return emptyList()
        return fetchDataGalleryIds(client, version, dataPointer.first, dataPointer.second)
    }

    private suspend fun getGalleriesIndexVersion(client: OkHttpClient): String = indexMutex.withLock {
        val now = System.currentTimeMillis()
        val existing = cachedIndexVersion
        if (existing != null && (now - cachedIndexVersionAt) < INDEX_VERSION_TTL_MS) {
            return@withLock existing
        }

        val version = client.get(
            url = "$LTN_BASE/galleriesindex/version",
            headers = headersProvider(),
            fetch = Fetch.XHR,
            cacheControl = CacheControl.FORCE_NETWORK,
        ).use { it.body.string().trim() }

        if (version.isEmpty()) throw IOException("Empty galleriesindex version")
        cachedIndexVersion = version
        cachedIndexVersionAt = now
        version
    }

    private suspend fun bTreeSearch(
        client: OkHttpClient,
        version: String,
        targetKey: ByteArray,
    ): Pair<Long, Int>? {
        val indexUrl = "$LTN_BASE/galleriesindex/galleries.$version.index"
        var address = 0L

        while (true) {
            val request = Request.Builder()
                .url(indexUrl)
                .headers(headersProvider())
                .header("Range", "bytes=$address-${address + MAX_NODE_SIZE - 1}")
                .fetch(Fetch.XHR)
                .build()

            val bytes = client.call(request).use { it.body.bytes() }
            val node = decodeBTreeNode(bytes)
            if (node.keys.isEmpty()) return null

            var idx = 0
            var cmp = -1
            while (idx < node.keys.size) {
                cmp = compareUnsignedBytes(targetKey, node.keys[idx])
                if (cmp <= 0) break
                idx++
            }

            if (cmp == 0) {
                return node.datas[idx]
            }
            if (node.subnodeAddresses.all { it == 0L }) {
                return null
            }
            val nextAddr = node.subnodeAddresses.getOrNull(idx) ?: return null
            if (nextAddr == 0L) return null
            address = nextAddr
        }
    }

    private suspend fun fetchDataGalleryIds(
        client: OkHttpClient,
        version: String,
        offset: Long,
        length: Int,
    ): List<Int> {
        if (length <= 0 || length > 100_000_000) return emptyList()
        val dataUrl = "$LTN_BASE/galleriesindex/galleries.$version.data"
        val request = Request.Builder()
            .url(dataUrl)
            .headers(headersProvider())
            .header("Range", "bytes=$offset-${offset + length - 1}")
            .fetch(Fetch.XHR)
            .build()

        val bytes = client.call(request).use { it.body.bytes() }
        if (bytes.size < 4) return emptyList()

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val count = buf.getInt()
        if (count <= 0 || count > 10_000_000 || bytes.size != 4 + count * 4) {
            return emptyList()
        }
        return List(count) { buf.getInt() }
    }

    private suspend fun fetchFullNozomi(client: OkHttpClient, path: String): List<Int> {
        val url = buildLtnUrl(path)
        val request = Request.Builder()
            .url(url)
            .headers(headersProvider())
            .fetch(Fetch.XHR)
            .build()

        return client.call(request, ensureSuccess = false).use { response ->
            if (response.code == 404) return@use emptyList()
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} fetching $url")
            parseInt32BigEndian(response.body.bytes())
        }
    }

    private fun decodeBTreeNode(bytes: ByteArray): BTreeNode {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val numKeys = buf.getInt()
        val keys = ArrayList<ByteArray>(numKeys)
        repeat(numKeys) {
            val keySize = buf.getInt()
            if (keySize <= 0 || keySize > 32) return BTreeNode(emptyList(), emptyList(), emptyList())
            val key = ByteArray(keySize)
            buf.get(key)
            keys += key
        }

        val numDatas = buf.getInt()
        val datas = ArrayList<Pair<Long, Int>>(numDatas)
        repeat(numDatas) {
            val offset = buf.getLong()
            val length = buf.getInt()
            datas += offset to length
        }

        val subnodes = ArrayList<Long>(BTREE_ORDER + 1)
        repeat(BTREE_ORDER + 1) {
            subnodes += buf.getLong()
        }
        return BTreeNode(keys, datas, subnodes)
    }

    private fun compareUnsignedBytes(a: ByteArray, b: ByteArray): Int {
        val limit = minOf(a.size, b.size)
        for (i in 0 until limit) {
            val av = a[i].toInt() and 0xFF
            val bv = b[i].toInt() and 0xFF
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }

    private fun parseInt32BigEndian(bytes: ByteArray): List<Int> {
        val count = bytes.size / 4
        if (count == 0) return emptyList()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        return List(count) { buf.getInt() }
    }

    private fun parseQuery(
        rawQuery: String,
        sortMode: SortMode,
        languageFilter: String,
        typeFilter: String,
    ): ParsedSearch {
        val tokens = rawQuery.lowercase().trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        val positiveTerms = mutableListOf<String>()
        val negativeTerms = mutableListOf<String>()
        val orGroups = mutableListOf<MutableList<String>>(mutableListOf())

        var language = languageFilter
        var orderby = sortMode.orderby
        var orderbyKey = sortMode.orderbyKey
        var isRandom = sortMode == SortMode.RANDOM
        var isAscending = false

        tokens.forEachIndexed { index, rawToken ->
            val token = rawToken.replace('_', ' ')
            when {
                ORDERBY_TOKEN_REGEX.matches(token) -> {
                    val (left, right) = splitTerm(token)
                    when {
                        left.matches(ORDERBY_KEY_REGEX) -> {
                            orderbyKey = right.replace(NON_ALNUM_REGEX, "")
                        }
                        right == "popular" || right == "popularity" -> {
                            orderby = "popular"
                        }
                        right == "date" -> {
                            orderby = "date"
                        }
                        right == "datepublished" -> {
                            orderby = "date"
                            orderbyKey = "published"
                        }
                        (left == "orderby" || left == "sortby") && (right == "random" || right == "rand") -> {
                            isRandom = true
                        }
                        left == "orderbydirection" || left == "sortbydirection" -> {
                            val dir = right.replace(NON_ALNUM_REGEX, "")
                            isAscending = dir == "asc" || dir == "ascending"
                            isRandom = dir == "rand" || dir == "random"
                        }
                    }
                }
                token == "or" -> Unit
                (index > 0 && tokens[index - 1] == "or") || (index + 1 < tokens.size && tokens[index + 1] == "or") -> {
                    orGroups.last().add(token)
                    if (index + 1 >= tokens.size || tokens[index + 1] != "or") {
                        orGroups.add(mutableListOf())
                    }
                }
                token.startsWith("-") -> {
                    val stripped = token.removePrefix("-")
                    if (stripped.isNotEmpty()) negativeTerms += stripped
                }
                else -> positiveTerms += token
            }
        }

        if (typeFilter != "all" && positiveTerms.none { it.startsWith("type:") }) {
            positiveTerms += "type:$typeFilter"
        }

        val sortedPositives = positiveTerms.sortedWith(
            compareByDescending { it.contains(':') },
        )
        val filteredOrGroups = orGroups.filter { it.isNotEmpty() }

        val resolvedKey = orderbyKey ?: if (orderby == "popular") "year" else "added"
        val canonicalKey = listOf(
            sortedPositives.joinToString("&"),
            negativeTerms.joinToString("&"),
            filteredOrGroups.joinToString("|") { it.joinToString(",") },
            language,
            orderby,
            resolvedKey,
            isAscending.toString(),
            isRandom.toString(),
        ).joinToString("::")

        return ParsedSearch(
            positiveTerms = sortedPositives,
            negativeTerms = negativeTerms,
            orGroups = filteredOrGroups,
            language = language,
            orderby = orderby,
            orderbyKey = resolvedKey,
            isAscending = isAscending,
            isRandom = isRandom,
            canonicalKey = canonicalKey,
        )
    }

    private fun splitTerm(term: String): Pair<String, String> {
        val idx = term.indexOf(':')
        return if (idx >= 0) {
            term.substring(0, idx) to term.substring(idx + 1)
        } else {
            term to ""
        }
    }

    private fun buildNozomiPath(
        area: String,
        tag: String,
        language: String,
        orderby: String,
        orderbyKey: String,
        compressed: Boolean,
    ): String {
        val prefix = if (compressed) "n/" else ""
        return if (orderby != "date" || orderbyKey == "published") {
            if (area == "all") {
                "$prefix$orderby/$orderbyKey-$language.nozomi"
            } else {
                "$prefix$area/$orderby/$orderbyKey/$tag-$language.nozomi"
            }
        } else {
            if (area == "all") {
                "$prefix$tag-$language.nozomi"
            } else {
                "$prefix$area/$tag-$language.nozomi"
            }
        }
    }

    private fun buildLtnUrl(path: String): HttpUrl {
        val builder = LTN_BASE.toHttpUrl().newBuilder()
        path.split('/').filter { it.isNotEmpty() }.forEach { segment ->
            builder.addPathSegment(segment)
        }
        return builder.build()
    }

    private fun parseGgJs(js: String, fetchedAtMs: Long): GgConfig {
        val bMatch = GG_B_REGEX.find(js)?.groupValues?.get(1)
            ?: throw IOException("Failed to parse gg.js base path")
        val bPath = if (bMatch.endsWith("/")) bMatch else "$bMatch/"

        val defaultM = GG_DEFAULT_REGEX.find(js)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val nonDefaultM = GG_BREAK_REGEX.find(js)?.groupValues?.get(1)?.toIntOrNull() ?: if (defaultM == 0) 1 else 0
        val cases = GG_CASE_REGEX.findAll(js).mapNotNull { it.groupValues[1].toIntOrNull() }.toHashSet()

        return GgConfig(
            bPath = bPath,
            defaultM = defaultM,
            nonDefaultM = nonDefaultM,
            caseKeys = cases,
            fetchedAtMs = fetchedAtMs,
        )
    }

    class NozomiPage(
        val ids: List<Int>,
        val hasNextPage: Boolean,
    )

    class GgConfig(
        val bPath: String,
        private val defaultM: Int,
        private val nonDefaultM: Int,
        private val caseKeys: Set<Int>,
        val fetchedAtMs: Long,
    ) {
        fun m(g: Int): Int = if (g in caseKeys) nonDefaultM else defaultM

        fun pageUrl(file: FileDto, preferAvif: Boolean): String {
            val hash = file.hash
            val s = hashToDirNumber(hash)
            val mVal = m(s)
            val useAvif = preferAvif && file.hasavif == 1
            val prefix = if (useAvif) "a" else "w"
            val ext = if (useAvif) "avif" else "webp"
            return "https://$prefix${1 + mVal}.$CDN_DOMAIN/$bPath$s/$hash.$ext"
        }

        fun thumbnailUrl(file: FileDto): String {
            val hash = file.hash
            val mVal = m(hashToDirNumber(hash))
            val sub = "${('a'.code + mVal).toChar()}tn"
            val match = HASH_SUFFIX_REGEX.find(hash) ?: return "https://$sub.$CDN_DOMAIN/webpbigtn/$hash.webp"
            val prev2 = match.groupValues[1]
            val last1 = match.groupValues[2]
            return "https://$sub.$CDN_DOMAIN/webpbigtn/$last1/$prev2/$hash.webp"
        }

        fun rewriteImageUrl(url: HttpUrl): HttpUrl? {
            val segments = url.pathSegments
            if (segments.size < 3) return null
            val filename = segments.last()
            val hash = filename.substringBefore('.')
            val ext = filename.substringAfter('.', "")
            if (hash.length < 3 || ext.isEmpty()) return null

            val s = hashToDirNumber(hash)
            val mVal = m(s)
            val newHost = when {
                segments.contains("webpbigtn") -> "${('a'.code + mVal).toChar()}tn.$CDN_DOMAIN"
                ext == "avif" -> "a${1 + mVal}.$CDN_DOMAIN"
                else -> "w${1 + mVal}.$CDN_DOMAIN"
            }

            return if (segments.contains("webpbigtn")) {
                val match = HASH_SUFFIX_REGEX.find(hash) ?: return null
                "https://$newHost/webpbigtn/${match.groupValues[2]}/${match.groupValues[1]}/$hash.$ext".toHttpUrl()
            } else {
                "https://$newHost/$bPath$s/$hash.$ext".toHttpUrl()
            }
        }

        private fun hashToDirNumber(hash: String): Int {
            val match = HASH_SUFFIX_REGEX.find(hash) ?: return 0
            return (match.groupValues[2] + match.groupValues[1]).toIntOrNull(16) ?: 0
        }
    }

    enum class SortMode(val orderby: String, val orderbyKey: String?) {
        DATE_ADDED("date", "added"),
        DATE_PUBLISHED("date", "published"),
        POPULAR_TODAY("popular", "today"),
        POPULAR_WEEK("popular", "week"),
        POPULAR_MONTH("popular", "month"),
        POPULAR_YEAR("popular", "year"),
        RANDOM("date", "added"),
    }

    private class ParsedSearch(
        val positiveTerms: List<String>,
        val negativeTerms: List<String>,
        val orGroups: List<List<String>>,
        val language: String,
        val orderby: String,
        val orderbyKey: String,
        val isAscending: Boolean,
        val isRandom: Boolean,
        val canonicalKey: String,
    )

    private class BTreeNode(
        val keys: List<ByteArray>,
        val datas: List<Pair<Long, Int>>,
        val subnodeAddresses: List<Long>,
    )

    companion object {
        const val CDN_DOMAIN = "gold-usergeneratedcontent.net"
        const val LTN_BASE = "https://ltn.$CDN_DOMAIN"
        const val PAGE_SIZE = 25

        private const val GG_TTL_MS = 10 * 60 * 1000L
        private const val INDEX_VERSION_TTL_MS = 10 * 60 * 1000L
        private const val MAX_NODE_SIZE = 464
        private const val BTREE_ORDER = 16

        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val ORDERBY_TOKEN_REGEX = Regex("""^(?:sort|order)by(?:key|direction)?:.*""")
        private val ORDERBY_KEY_REGEX = Regex("""^(?:sort|order)(?:by)?key$""")
        private val NON_ALNUM_REGEX = Regex("""[^0-9a-z]""")
        private val HASH_SUFFIX_REGEX = Regex("""(..)(.)$""")
        private val GG_B_REGEX = Regex("""\bb\s*:\s*'([^']+)'""")
        private val GG_DEFAULT_REGEX = Regex("""var\s+o\s*=\s*(\d+)\s*;""")
        private val GG_BREAK_REGEX = Regex("""o\s*=\s*(\d+)\s*;\s*break\s*;""")
        private val GG_CASE_REGEX = Regex("""case\s+(\d+)\s*:""")
    }
}

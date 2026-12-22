package eu.kanade.tachiyomi.extension.tr.mangatempest

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.ParsedHttpSource
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * MangaTempest (TR) - Tachiyomi / Keiyoushi / Tachimanga uyumlu kaynak modülü.
 *
 * NOT:
 * - Derleme için bu modül, Tachimanga'nın desteklediği extensions-source
 *   deposunun köküne `src/tr/mangatempest/` olarak yerleştirilip Gradle ile derlenmelidir.
 * - `popularMangaRequest`, `latestUpdatesRequest`, `searchMangaRequest` ve
 *   bölüm görsellerinin gerçek HTML/JSON yapısı canlı sitede doğrulanmalıdır.
 */
class MangaTempest : ParsedHttpSource() {

    override val name = "MangaTempest"
    override val baseUrl = "https://mangatempest.com"
    override val lang = "tr"
    override val supportsLatest = true

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", "$baseUrl/")

    // ===================== Popular =====================

    // TODO: Canlı sitede keşfet/popüler endpoint'ini doğrula.
    override fun popularMangaRequest(page: Int): Request {
        val url = "$baseUrl/explore".toHttpUrl().newBuilder().apply {
            if (page > 1) {
                addQueryParameter("page", page.toString())
            }
        }.build()
        return GET(url.toString(), headers)
    }

    override fun popularMangaSelector(): String = "a[href*='/manga/']"

    override fun popularMangaFromElement(element: Element): SManga = mangaFromLink(element)

    override fun popularMangaNextPageSelector(): String? = NEXT_PAGE_SELECTOR

    override fun popularMangaParse(response: Response): MangasPage =
        parseMangaPage(response, popularMangaSelector(), popularMangaNextPageSelector())

    // ===================== Latest =====================

    // TODO: Canlı sitede son güncellemeler endpoint'ini doğrula.
    override fun latestUpdatesRequest(page: Int): Request {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            if (page > 1) {
                addQueryParameter("page", page.toString())
            }
        }.build()
        return GET(url.toString(), headers)
    }

    override fun latestUpdatesSelector(): String = "a[href*='/manga/']"

    override fun latestUpdatesFromElement(element: Element): SManga = mangaFromLink(element)

    override fun latestUpdatesNextPageSelector(): String? = NEXT_PAGE_SELECTOR

    override fun latestUpdatesParse(response: Response): MangasPage =
        parseMangaPage(response, latestUpdatesSelector(), latestUpdatesNextPageSelector())

    // ===================== Search =====================

    // TODO: Canlı sitede arama endpoint'ini (ör. /?s=..., /search?q=..., API vb.) doğrula.
    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        val trimmedQuery = query.trim()
        if (trimmedQuery.isEmpty()) {
            return popularMangaRequest(page)
        }
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addQueryParameter("s", trimmedQuery)
            if (page > 1) {
                addQueryParameter("page", page.toString())
            }
        }.build()
        return GET(url.toString(), headers)
    }

    override fun searchMangaSelector(): String = "a[href*='/manga/']"

    override fun searchMangaFromElement(element: Element): SManga = mangaFromLink(element)

    override fun searchMangaNextPageSelector(): String? = NEXT_PAGE_SELECTOR

    override fun searchMangaParse(response: Response): MangasPage =
        parseMangaPage(response, searchMangaSelector(), searchMangaNextPageSelector())

    // ===================== Shared Listing Parser =====================

    private fun parseMangaPage(
        response: Response,
        selector: String,
        nextPageSelector: String?,
    ): MangasPage {
        val document = response.asJsoup()
        val pageBaseUrl = document.location().ifBlank { baseUrl }
        val currentPage = response.request.url.queryParameter("page")?.toIntOrNull() ?: 1
        val seen = linkedMapOf<String, SManga>()

        for (element in document.select(selector)) {
            val manga = mangaFromLink(element, pageBaseUrl)
            if (!isValidMangaPath(manga.url)) continue

            val existing = seen[manga.url]
            if (existing == null) {
                seen[manga.url] = manga
            } else {
                if (existing.thumbnail_url.isNullOrBlank() && !manga.thumbnail_url.isNullOrBlank()) {
                    existing.thumbnail_url = manga.thumbnail_url
                }
                if ((existing.title.isBlank() || existing.title == FALLBACK_TITLE) &&
                    manga.title.isNotBlank() &&
                    manga.title != FALLBACK_TITLE
                ) {
                    existing.title = manga.title
                }
            }
        }

        val mangas = seen.values.toList()
        val hasNextPage = mangas.isNotEmpty() && hasNextPageLink(document, nextPageSelector, currentPage, pageBaseUrl)
        return MangasPage(mangas, hasNextPage)
    }

    private fun hasNextPageLink(
        document: Document,
        nextPageSelector: String?,
        currentPage: Int,
        pageBaseUrl: String,
    ): Boolean {
        if (!nextPageSelector.isNullOrBlank() && document.selectFirst(nextPageSelector) != null) {
            return true
        }
        val expectedNext = (currentPage + 1).toString()
        return document.select("a[href*='page=']").any { anchor ->
            val resolved = resolveUrl(anchor.attr("href"), pageBaseUrl) ?: return@any false
            runCatching { resolved.toHttpUrl().queryParameter("page") }.getOrNull() == expectedNext
        }
    }

    private fun mangaFromLink(element: Element, pageBaseUrl: String = baseUrl): SManga {
        val link = if (element.tagName().equals("a", ignoreCase = true)) {
            element
        } else {
            element.selectFirst("a[href*='/manga/']")
        }
        val rawHref = link?.attr("href").orEmpty()
        val normalizedUrl = normalizeRelativeUrl(rawHref, pageBaseUrl)
        val image = element.selectFirst("img") ?: link?.selectFirst("img")

        val titleCandidate = sequenceOf(
            element.selectFirst("h1, h2, h3, h4, .title, .name, [class*=title]")?.text(),
            link?.attr("title"),
            link?.text(),
            image?.attr("alt"),
            image?.attr("title"),
        ).mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }.firstOrNull()

        return SManga.create().apply {
            title = titleCandidate ?: FALLBACK_TITLE
            url = normalizedUrl
            thumbnail_url = image?.extractImageUrl(pageBaseUrl)
        }
    }

    // ===================== Details =====================

    override fun mangaDetailsParse(document: Document): SManga {
        val pageBaseUrl = document.location().ifBlank { baseUrl }
        val metaTitle = document.selectFirst("meta[property='og:title']")
            ?.attr("content")
            ?.replace(SITE_TITLE_SUFFIX_REGEX, "")
            ?.trim()

        val authorText = extractMetadataValue(
            document,
            selectors = listOf("[itemprop=author]", "a[href*='author']", "a[href*='yazar']"),
            labels = listOf("yazar", "author"),
        )
        val artistText = extractMetadataValue(
            document,
            selectors = listOf("a[href*='artist']", "a[href*='cizer']", "a[href*='çizer']"),
            labels = listOf("çizer", "cizer", "artist"),
        )

        val genreList = document.select(
            "a[href*='genre'], a[href*='tag'], a[href*='tur'], a[href*='kategori'], .genres a, .tags a",
        )
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val descriptionText = document.selectFirst(
            ".description, .summary, .synopsis, [itemprop=description], [class*=description], [class*=synopsis], [class*=summary]",
        )?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[name=description], meta[property='og:description']")
                ?.attr("content")
                ?.trim()

        val thumbnailCandidate = resolveUrl(
            document.selectFirst("meta[property='og:image']")?.attr("content"),
            pageBaseUrl,
        ) ?: resolveUrl(
            document.selectFirst("meta[name='twitter:image']")?.attr("content"),
            pageBaseUrl,
        ) ?: document.selectFirst("main img, article img, .cover img, img")?.extractImageUrl(pageBaseUrl)

        return SManga.create().apply {
            title = document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: metaTitle?.takeIf { it.isNotBlank() }
                ?: FALLBACK_TITLE
            author = authorText
            artist = artistText
            description = descriptionText
            genre = genreList.joinToString(", ").takeIf { it.isNotBlank() }
            status = parseStatus(document)
            thumbnail_url = thumbnailCandidate
            initialized = true
        }
    }

    private fun extractMetadataValue(
        document: Document,
        selectors: List<String>,
        labels: List<String>,
    ): String? {
        val fromSelector = selectors.asSequence()
            .flatMap { document.select(it).asSequence() }
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(", ")
        if (fromSelector.isNotBlank()) return fromSelector

        for (label in labels) {
            val dtMatch = document.select("dt").firstOrNull {
                it.text().trim().lowercase(TR_LOCALE).contains(label)
            }?.nextElementSibling()?.takeIf { it.tagName().equals("dd", ignoreCase = true) }?.text()?.trim()
            if (!dtMatch.isNullOrBlank()) return dtMatch

            val rowMatch = document.select("tr").firstOrNull { row ->
                row.selectFirst("th, td")?.text()?.trim()?.lowercase(TR_LOCALE)?.contains(label) == true
            }?.select("td")?.lastOrNull()?.text()?.trim()
            if (!rowMatch.isNullOrBlank()) return rowMatch
        }
        return null
    }

    private fun parseStatus(document: Document): Int {
        // Tüm sayfa metninde aramak (sidebar/yorum/footer kaynaklı) yanlış pozitif üretir.
        val scopedCandidates = sequence {
            document.select("[data-status]").forEach { yield(it.attr("data-status")) }
            document.select("[class*=status], [class*=durum]").forEach { yield(it.text()) }
            document.select("dt").forEach { dt ->
                val label = dt.text().trim().lowercase(TR_LOCALE)
                if (label.contains("durum") || label.contains("status")) {
                    dt.nextElementSibling()?.let { yield(it.text()) }
                }
            }
            document.select("tr").forEach { row ->
                val header = row.selectFirst("th, td")?.text()?.trim()?.lowercase(TR_LOCALE).orEmpty()
                if (header.contains("durum") || header.contains("status")) {
                    row.select("td").lastOrNull()?.let { yield(it.text()) }
                }
            }
            document.select("span, p, li").forEach { el ->
                val txt = el.text().trim()
                if (txt.length <= 40) {
                    val lower = txt.lowercase(TR_LOCALE)
                    if (lower.startsWith("durum") || lower.startsWith("status")) {
                        yield(txt)
                    }
                }
            }
        }

        for (raw in scopedCandidates) {
            val status = mapStatusText(raw)
            if (status != SManga.UNKNOWN) return status
        }
        return SManga.UNKNOWN
    }

    private fun mapStatusText(raw: String): Int {
        val lower = raw.trim().lowercase(TR_LOCALE)
        val ascii = raw.trim().lowercase(Locale.ROOT)
        return when {
            lower.contains("devam") || ascii.contains("ongoing") || ascii.contains("publishing") -> SManga.ONGOING
            lower.contains("tamamland") || lower.contains("bitti") || ascii.contains("completed") -> SManga.COMPLETED
            lower.contains("ara verildi") || lower.contains("beklemede") || ascii.contains("hiatus") -> SManga.ON_HIATUS
            lower.contains("iptal") || lower.contains("durdurul") || ascii.contains("cancel") -> SManga.CANCELLED
            else -> SManga.UNKNOWN
        }
    }

    // ===================== Chapters =====================

    override fun chapterListSelector(): String = "a[href*='/read/']"

    override fun chapterListParse(response: Response): List<SChapter> {
        val document = response.asJsoup()
        val pageBaseUrl = document.location().ifBlank { baseUrl }
        val byUrl = linkedMapOf<String, SChapter>()

        for (element in document.select(chapterListSelector())) {
            val chapter = chapterFromElement(element, pageBaseUrl)
            if (!isValidChapterPath(chapter.url)) continue

            val existing = byUrl[chapter.url]
            if (existing == null) {
                byUrl[chapter.url] = chapter
            } else {
                if (isBetterChapterName(chapter.name, existing.name)) {
                    existing.name = chapter.name
                }
                if (existing.chapter_number < 0f && chapter.chapter_number >= 0f) {
                    existing.chapter_number = chapter.chapter_number
                }
                if (existing.date_upload == 0L && chapter.date_upload > 0L) {
                    existing.date_upload = chapter.date_upload
                }
            }
        }

        val chapters = byUrl.values.toList()
        return if (chapters.any { it.chapter_number >= 0f }) {
            chapters.sortedWith(
                compareByDescending<SChapter> { it.chapter_number }
                    .thenByDescending { it.date_upload },
            )
        } else {
            chapters
        }
    }

    override fun chapterFromElement(element: Element): SChapter =
        chapterFromElement(element, element.ownerDocument()?.location()?.ifBlank { baseUrl } ?: baseUrl)

    private fun chapterFromElement(element: Element, pageBaseUrl: String): SChapter {
        val normalizedUrl = normalizeRelativeUrl(element.attr("href"), pageBaseUrl)
        val rawTitle = element.selectFirst(".chapter-title, .title, [class*=title]")?.text()
            ?.takeIf { it.isNotBlank() }
            ?: element.text()
        val cleanTitle = rawTitle.replace(WHITESPACE_REGEX, " ").trim()
        val parsedNumber = extractChapterNumber(normalizedUrl, cleanTitle)
        val dateText = element.selectFirst("time")?.attr("datetime")
            ?.takeIf { it.isNotBlank() }
            ?: element.selectFirst("time, .date, [class*=date], [class*=time]")?.text()

        return SChapter.create().apply {
            url = normalizedUrl
            name = cleanTitle.ifBlank {
                if (parsedNumber >= 0f) "Bölüm ${formatChapterNumber(parsedNumber)}" else "Bölüm"
            }
            chapter_number = parsedNumber
            date_upload = parseDate(dateText)
        }
    }

    private fun extractChapterNumber(url: String, title: String): Float {
        URL_CHAPTER_NUMBER_REGEX.find(url)?.groupValues?.getOrNull(1)
            ?.replace(',', '.')
            ?.toFloatOrNull()
            ?.let { return it }

        TITLE_CHAPTER_NUMBER_REGEX.find(title)?.groupValues?.getOrNull(1)
            ?.replace(',', '.')
            ?.toFloatOrNull()
            ?.let { return it }

        return -1f
    }

    private fun formatChapterNumber(num: Float): String =
        if (num % 1f == 0f) num.toInt().toString() else num.toString()

    private fun isBetterChapterName(candidate: String, existing: String): Boolean {
        val existingGeneric = GENERIC_CHAPTER_CTA_REGEX.matches(existing.trim())
        val candidateGeneric = GENERIC_CHAPTER_CTA_REGEX.matches(candidate.trim())
        if (existingGeneric && !candidateGeneric && candidate.isNotBlank()) return true
        if (!existingGeneric && candidateGeneric) return false
        val existingHasDigit = existing.any(Char::isDigit)
        val candidateHasDigit = candidate.any(Char::isDigit)
        if (!existingHasDigit && candidateHasDigit) return true
        return existing.length < 3 && candidate.length >= 3
    }

    // ===================== Pages =====================

    // TODO: Bölüm sayfasındaki gerçek görsel kaynağını (HTML attribute, Next.js/JS payload veya JSON API) canlı sitede doğrula.
    override fun pageListParse(document: Document): List<Page> {
        val pageBaseUrl = document.location().ifBlank { baseUrl }
        val pageUrls = linkedSetOf<String>()

        // 1) Öncelik: okuyucu kapsayıcısı içindeki <img> etiketleri
        val readerImages = document.select(READER_IMAGE_SELECTOR)
        for (img in readerImages) {
            img.extractImageUrl(pageBaseUrl)?.let { url ->
                if (isLikelyPageImage(url, img)) {
                    pageUrls.add(url)
                }
            }
        }

        // 2) Lazy-load siteler için <noscript> içindeki <img> etiketleri
        if (pageUrls.isEmpty()) {
            for (noscript in document.select("noscript")) {
                val parsed = Jsoup.parseBodyFragment(noscript.data().ifBlank { noscript.html() }, pageBaseUrl)
                for (img in parsed.select("img")) {
                    img.extractImageUrl(pageBaseUrl)?.let { url ->
                        if (isLikelyPageImage(url, img)) {
                            pageUrls.add(url)
                        }
                    }
                }
            }
        }

        // 3) Genel <img> taraması (okuyucu sınıf adı farklıysa)
        if (pageUrls.isEmpty()) {
            for (img in document.select("img")) {
                img.extractImageUrl(pageBaseUrl)?.let { url ->
                    if (isLikelyPageImage(url, img)) {
                        pageUrls.add(url)
                    }
                }
            }
        }

        // 4) Next.js (__NEXT_DATA__ / __next_f) veya gömülü JSON/JS dizisi yedeği
        if (pageUrls.isEmpty()) {
            for (script in document.select("script")) {
                val scriptContent = script.data()
                if (scriptContent.isBlank()) continue
                extractImageUrlsFromScript(scriptContent, pageBaseUrl).forEach { url ->
                    pageUrls.add(url)
                }
            }
        }

        return pageUrls.mapIndexed { index, url -> Page(index, "", url) }
    }

    override fun imageUrlParse(document: Document): String {
        val pageBaseUrl = document.location().ifBlank { baseUrl }
        return resolveUrl(document.selectFirst("meta[property='og:image']")?.attr("content"), pageBaseUrl)
            ?: document.selectFirst(READER_IMAGE_SELECTOR)?.extractImageUrl(pageBaseUrl)
            .orEmpty()
    }

    override fun imageRequest(page: Page): Request {
        val imageUrl = page.imageUrl ?: return super.imageRequest(page)
        val imageHeaders = headersBuilder()
            .set("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            .build()
        return GET(imageUrl, imageHeaders)
    }

    private fun extractImageUrlsFromScript(rawScript: String, pageBaseUrl: String): List<String> {
        val unescaped = rawScript
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("\\u003D", "=", ignoreCase = true)
            .replace("\\/", "/")
            .replace("\\\"", "\"")

        return SCRIPT_IMAGE_URL_REGEX.findAll(unescaped)
            .mapNotNull { match -> resolveUrl(match.value, pageBaseUrl) }
            .filter { url -> isLikelyPageImage(url, null) }
            .distinct()
            .toList()
    }

    private fun isLikelyPageImage(url: String, element: Element?): Boolean {
        val lowerUrl = url.lowercase(Locale.ROOT)
        if (EXCLUDED_IMAGE_URL_REGEX.containsMatchIn(lowerUrl)) return false

        val hasSupportedFormat = SUPPORTED_IMAGE_URL_REGEX.containsMatchIn(lowerUrl)
        if (!hasSupportedFormat) return false

        if (element != null) {
            val meta = listOf(
                element.attr("alt"),
                element.attr("class"),
                element.attr("id"),
            ).joinToString(" ").lowercase(Locale.ROOT)
            if (EXCLUDED_IMAGE_ATTR_REGEX.containsMatchIn(meta)) return false

            val width = element.attr("width").toIntOrNull()
            val height = element.attr("height").toIntOrNull()
            if ((width != null && width in 1..150) || (height != null && height in 1..150)) {
                return false
            }
        }
        return true
    }

    // ===================== Utilities =====================

    private fun Element.extractImageUrl(pageBaseUrl: String): String? {
        for (attr in IMAGE_ATTR_KEYS) {
            resolveUrl(attr(attr), pageBaseUrl)?.let { return it }
        }
        for (attr in SRCSET_ATTR_KEYS) {
            val rawSrcset = attr(attr)
            if (rawSrcset.isBlank()) continue
            val candidate = SRCSET_URL_REGEX.find(rawSrcset)?.groupValues?.getOrNull(1)
            resolveUrl(candidate, pageBaseUrl)?.let { return it }
        }
        return null
    }

    private fun resolveUrl(raw: String?, contextUrl: String = baseUrl): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
        if (trimmed.startsWith("data:", ignoreCase = true) ||
            trimmed.startsWith("javascript:", ignoreCase = true) ||
            trimmed.startsWith("blob:", ignoreCase = true) ||
            trimmed.startsWith("#")
        ) {
            return null
        }
        val base = runCatching { contextUrl.toHttpUrl() }.getOrElse { baseUrl.toHttpUrl() }
        return base.resolve(trimmed)?.toString()
    }

    private fun normalizeRelativeUrl(rawUrl: String, contextUrl: String = baseUrl): String {
        val absolute = resolveUrl(rawUrl, contextUrl) ?: return ""
        return runCatching {
            val parsed = absolute.toHttpUrl()
            val query = parsed.encodedQuery?.let { "?$it" }.orEmpty()
            parsed.encodedPath + query
        }.getOrElse {
            ""
        }
    }

    private fun isValidMangaPath(path: String): Boolean {
        if (!path.startsWith("/manga/") || path.contains("/read/")) return false
        val slug = path.substringAfter("/manga/", "")
            .substringBefore('?')
            .substringBefore('#')
            .trim('/')
        return slug.isNotBlank()
    }

    private fun isValidChapterPath(path: String): Boolean {
        if (!path.startsWith("/read/")) return false
        val tail = path.substringAfter("/read/", "")
            .substringBefore('?')
            .substringBefore('#')
            .trim('/')
        return tail.isNotBlank()
    }

    private fun parseDate(rawDate: String?): Long {
        val value = rawDate?.trim()?.takeIf { it.isNotBlank() } ?: return 0L
        val normalizedIso = ISO_TZ_COLON_REGEX.replace(
            TRAILING_Z_REGEX.replace(value, "+0000"),
            "$1$2",
        )
        for ((pattern, locale) in DATE_FORMATS) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, locale).apply {
                    isLenient = false
                    timeZone = TimeZone.getTimeZone("Europe/Istanbul")
                }.parse(normalizedIso)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return 0L
    }

    companion object {
        private const val FALLBACK_TITLE = "MangaTempest serisi"
        private const val NEXT_PAGE_SELECTOR =
            "a[rel=next], link[rel=next], a.next, li.next a, a[aria-label*=next], a[aria-label*=Next], a[aria-label*=sonraki], a[aria-label*=Sonraki], a:containsOwn(Sonraki), a:containsOwn(İleri), a:containsOwn(Next)"
        private const val READER_IMAGE_SELECTOR =
            ".reader img, #reader img, .chapter-images img, .reading-content img, [class*=reader] img, [id*=reader] img, [class*=chapter] img, main img, article img"

        private val TR_LOCALE = Locale("tr", "TR")

        private val IMAGE_ATTR_KEYS = listOf(
            "data-src",
            "data-lazy-src",
            "data-original",
            "data-cfsrc",
            "data-full-url",
            "data-url",
            "data-echo",
            "src",
        )
        private val SRCSET_ATTR_KEYS = listOf("data-srcset", "srcset")

        private val SRCSET_URL_REGEX = Regex("""(?:^|,\s*)(https?://\S+|//\S+|/\S+)""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val SITE_TITLE_SUFFIX_REGEX = Regex("""\s*[-|•]\s*MangaTempest.*$""", RegexOption.IGNORE_CASE)
        private val URL_CHAPTER_NUMBER_REGEX = Regex("""/(\d+(?:[.,]\d+)?)/?(?:[?#].*)?$""")
        private val TITLE_CHAPTER_NUMBER_REGEX =
            Regex("""(?:bölüm|bolum|chapter|ch\.?|ep\.?|#)\s*(\d+(?:[.,]\d+)?)""", RegexOption.IGNORE_CASE)
        private val GENERIC_CHAPTER_CTA_REGEX =
            Regex("""^(?:oku|okumaya\s+başla|ilk\s+bölüm|son\s+bölüm|bölüm)$""", RegexOption.IGNORE_CASE)
        private val SUPPORTED_IMAGE_URL_REGEX =
            Regex("""(?:\.(?:jpe?g|png|webp|avif)(?:[?#]|$)|/_next/image\?|/cdn-cgi/image/)""", RegexOption.IGNORE_CASE)
        private val EXCLUDED_IMAGE_URL_REGEX =
            Regex("""(?:(?:[/_.-]|%2f)(?:logo|avatar|favicon|icon|sprite|banner|ads?|advert|badge|discord|emoji|placeholder|spinner|loader)s?\d*(?:[/_.-]|%2f|$)|\.(?:svg|gif)(?:[?#]|$))""", RegexOption.IGNORE_CASE)
        private val EXCLUDED_IMAGE_ATTR_REGEX =
            Regex("""\b(?:logo|avatar|icon|banner|emoji|spinner|loader)\b""", RegexOption.IGNORE_CASE)
        private val SCRIPT_IMAGE_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+(?:/_next/image\?[^\s"'<>\\]+|/cdn-cgi/image/[^\s"'<>\\]+)|https?://[^\s"'<>\\]+\.(?:jpe?g|png|webp|avif)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
        private val TRAILING_Z_REGEX = Regex("""Z$""")
        private val ISO_TZ_COLON_REGEX = Regex("""([+-]\d{2}):(\d{2})$""")

        private val DATE_FORMATS = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSZ" to Locale.ROOT,
            "yyyy-MM-dd'T'HH:mm:ssZ" to Locale.ROOT,
            "yyyy-MM-dd HH:mm:ss" to Locale.ROOT,
            "yyyy-MM-dd" to Locale.ROOT,
            "dd.MM.yyyy" to TR_LOCALE,
            "dd/MM/yyyy" to TR_LOCALE,
            "d MMMM yyyy" to TR_LOCALE,
        )
    }
}

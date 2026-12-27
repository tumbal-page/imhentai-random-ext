package eu.kanade.tachiyomi.extension.all.imhentairandom

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.multisrc.galleryadults.GalleryAdults
import eu.kanade.tachiyomi.multisrc.galleryadults.RandomEntryFilter
import eu.kanade.tachiyomi.multisrc.galleryadults.imgAttr
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.source.model.UpdateStrategy
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.IOException

@Source
abstract class IMHentaiRandom : GalleryAdults() {

    override val mangaLang = when (lang) {
        "en" -> LANGUAGE_ENGLISH
        "ja" -> LANGUAGE_JAPANESE
        "es" -> LANGUAGE_SPANISH
        "fr" -> LANGUAGE_FRENCH
        "ko" -> LANGUAGE_KOREAN
        "de" -> LANGUAGE_GERMAN
        "ru" -> LANGUAGE_RUSSIAN
        "all" -> LANGUAGE_MULTI
        else -> throw IllegalArgumentException("Invalid lang: $lang")
    }

    override val useIntermediateSearch: Boolean = true
    override val supportAdvancedSearch: Boolean = true
    override val supportSpeechless: Boolean = true

    override fun Element.mangaLang() = select("a:has(.thumb_flag)").attr("href")
        .removeSuffix("/").substringAfterLast("/")

    override fun OkHttpClient.Builder.configureClient() = apply {
        addInterceptor { chain ->
            val request = chain.request()
            val headers = request.headers.newBuilder()
                .removeAll("Accept-Encoding")
                .build()
            chain.proceed(request.newBuilder().headers(headers).build())
        }
        addInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (!response.headers("Content-Type").toString().contains("text/html")) return@addInterceptor response

            val responseContentType = response.body.contentType()
            val responseString = response.body.string()

            if (responseString.contains("Overload... Please use the advanced search")) {
                response.close()
                throw IOException("IMHentai search is overloaded try again later")
            }

            response.newBuilder()
                .body(responseString.toResponseBody(responseContentType))
                .build()
        }
    }

    override fun Element.mangaFullTitle(selector: String) = selectFirst(selector)?.text()?.let { Parser.unescapeEntities(it, false) }

    override fun getInfoSelector(tag: String) = "li:has(.tags_text:contains($tag:)) a.tag"

    override fun Element.getCover() = selectFirst(".left_cover img")?.imgAttr()

    override val mangaDetailInfoSelector = ".gallery_first"

    override val thumbnailSelector = ".gthumb"
    override val pageUri = "view"

    private val randomBatchSize: Int
        get() = preferences.getString(PREF_RANDOM_BATCH_SIZE, DEFAULT_RANDOM_BATCH_SIZE)
            ?.toIntOrNull()
            ?.coerceIn(1, 20)
            ?: DEFAULT_RANDOM_BATCH_SIZE.toInt()

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        if (url.pathSegments.firstOrNull()?.equals("random", ignoreCase = true) == true) {
            return client.get(randomEntryUrl, Fetch.DOCUMENT, CacheControl.FORCE_NETWORK).use { response ->
                val id = response.request.url.toString().removeSuffix("/").substringAfterLast('/')
                if (id.isBlank() || id == "random") return@use null
                parseMangaDetails(response.asJsoup()).apply {
                    this.url = "/$idPrefixUri/$id/"
                }
            }
        }
        return super.getMangaByUrl(url)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (filters.firstInstanceOrNull<RandomEntryFilter>()?.state == true) {
            return MangasPage(listOf(createRandomSlotManga(null)), false)
        }
        return super.getSearchMangaList(page, query, filters)
    }

    override suspend fun getRelatedMangaList(manga: SManga): List<SManga> {
        if (manga.url == RANDOM_SLOT_URL) return emptyList()
        return super.getRelatedMangaList(manga)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (manga.url != RANDOM_SLOT_URL) {
            return super.getMangaUpdate(manga, chapters, fetchDetails, fetchChapters)
        }

        val rolled = fetchRandomChapters(randomBatchSize)
        return SMangaUpdate(
            manga = createRandomSlotManga(rolled),
            chapters = rolled,
        )
    }

    private fun createRandomSlotManga(rolled: List<SChapter>?): SManga {
        val latest = rolled?.firstOrNull()
        return SManga(
            url = RANDOM_SLOT_URL,
            title = "Random Slot",
            status = SManga.Status.ONGOING,
            thumbnailUrl = latest?.thumbnail?.url,
            description = buildSlotDescription(rolled),
            externalLinks = buildList {
                add(SManga.ExternalLink("Open Random on Web", randomEntryUrl))
                if (latest != null) {
                    add(SManga.ExternalLink("Last Rolled Gallery", "$baseUrl${latest.url}"))
                }
            },
            updateStrategy = UpdateStrategy.ALWAYS_UPDATE,
        )
    }

    private fun buildSlotDescription(rolled: List<SChapter>?): String = buildString {
        appendLine("Tarik layar ke bawah (refresh) untuk mengacak bacaan baru (${randomBatchSize}x per refresh).")
        appendLine("Direct random web: $randomEntryUrl")
        val latest = rolled?.firstOrNull()
        if (latest != null) {
            appendLine()
            appendLine("Terakhir didapat: ${latest.name}")
            append("$baseUrl${latest.url}")
        }
    }.trim()

    private suspend fun fetchRandomChapters(batchSize: Int): List<SChapter> {
        val result = mutableListOf<SChapter>()
        val usedIds = mutableSetOf<String>()
        val now = System.currentTimeMillis()
        var attempts = 0

        while (result.size < batchSize && attempts < batchSize * 2) {
            if (attempts > 0) delay(300)
            attempts++

            val chapter = try {
                client.get(randomEntryUrl, Fetch.DOCUMENT, CacheControl.FORCE_NETWORK).use { response ->
                    val id = response.request.url.toString().removeSuffix("/").substringAfterLast('/')
                    if (id.isBlank() || id == "random" || !usedIds.add(id)) {
                        return@use null
                    }

                    val doc = response.asJsoup()
                    val detailEl = doc.selectFirst(mangaDetailInfoSelector)
                    val rawTitle = doc.mangaTitle("h1")?.trim().takeUnless { it.isNullOrBlank() } ?: "Gallery #$id"
                    val groups = detailEl?.getInfoList("Groups").orEmpty()
                    val langName = detailEl?.getInfoList("Languages")?.firstOrNull()
                    val pagesText = detailEl?.getInfoPages(doc)?.takeIf { it.isNotBlank() }?.let { "${it}p" }
                    val coverUrl = detailEl?.getCover() ?: doc.getCover()

                    val metaParts = buildList {
                        add("#$id")
                        if (!langName.isNullOrBlank()) add(langName)
                        if (pagesText != null) add(pagesText)
                    }

                    SChapter(
                        url = "/$idPrefixUri/$id/",
                        name = "[${result.size + 1}] $rawTitle",
                        number = null,
                        scanlators = listOf(metaParts.joinToString(" • ")) + groups,
                        dateUpload = now - result.size * 1000L,
                        thumbnail = coverUrl?.takeIf { it.isNotBlank() }?.let { SChapter.Thumbnail(it) },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (result.isEmpty() && attempts >= batchSize * 2) throw e
                null
            }

            if (chapter != null) {
                result.add(chapter)
            }
        }

        return result
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        super.setupPreferenceScreen(screen)
        ListPreference(screen.context).apply {
            key = PREF_RANDOM_BATCH_SIZE
            title = "Random batch size"
            entries = RANDOM_BATCH_OPTIONS
            entryValues = RANDOM_BATCH_OPTIONS
            summary = "%s gallery per refresh"
            setDefaultValue(DEFAULT_RANDOM_BATCH_SIZE)
        }.also(screen::addPreference)
    }

    companion object {
        private const val RANDOM_SLOT_URL = "/random-slot/"
        private const val PREF_RANDOM_BATCH_SIZE = "pref_random_batch_size"
        private const val DEFAULT_RANDOM_BATCH_SIZE = "5"
        private val RANDOM_BATCH_OPTIONS = arrayOf("1", "3", "5", "10")
    }
}

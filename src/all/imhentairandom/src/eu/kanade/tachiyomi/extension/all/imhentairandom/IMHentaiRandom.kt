package eu.kanade.tachiyomi.extension.all.imhentairandom

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    private data class RolledEntry(
        val id: String,
        val title: String,
        val coverUrl: String?,
        val meta: String,
        val groups: List<String>,
        val tags: List<String>,
        val rolledAt: Long,
    )

    private val rollMutex = Mutex()
    private var cachedBatch: List<RolledEntry> = emptyList()
    private var justRolledFromSearch: Boolean = false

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

    private val doubleReloadGuard: Boolean
        get() = preferences.getBoolean(PREF_DOUBLE_RELOAD_GUARD, true)

    private var lastRefreshAttemptAt: Long
        get() = preferences.getLong(KEY_LAST_REFRESH_ATTEMPT, 0L)
        set(value) {
            preferences.edit().putLong(KEY_LAST_REFRESH_ATTEMPT, value).apply()
        }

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
        val cleanQuery = query.trim().trim('"')

        if (cleanQuery.equals(TAG_ROLL_RANDOM, ignoreCase = true)) {
            val rolled = fetchRandomEntries(1, getCurrentBatch().map { it.id }.toSet()).firstOrNull()
            return MangasPage(listOfNotNull(rolled?.let(::entryToDirectManga)), false)
        }

        if (cleanQuery.equals(TAG_PREV_RANDOM, ignoreCase = true)) {
            val prev = loadEntry(KEY_PREFIX_PREV)
            return MangasPage(listOfNotNull(prev?.let(::entryToDirectManga)), false)
        }

        if (filters.firstInstanceOrNull<RandomEntryFilter>()?.state == true) {
            return rollMutex.withLock {
                val previousIds = getCurrentBatch().map { it.id }.toSet()
                val rolled = fetchRandomEntries(randomBatchSize, previousIds)
                if (rolled.isNotEmpty()) {
                    commitNewBatch(rolled)
                    justRolledFromSearch = true
                    lastRefreshAttemptAt = 0L
                }
                val current = getCurrentBatch()
                MangasPage(listOf(createRandomSlotManga(current, confirmPending = false)), false)
            }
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

        return rollMutex.withLock {
            val current = getCurrentBatch()

            if (justRolledFromSearch && current.isNotEmpty()) {
                justRolledFromSearch = false
                lastRefreshAttemptAt = 0L
                return@withLock SMangaUpdate(
                    manga = createRandomSlotManga(current, confirmPending = false),
                    chapters = toChapters(current),
                )
            }

            if (current.isEmpty()) {
                val rolled = fetchRandomEntries(randomBatchSize, emptySet())
                if (rolled.isNotEmpty()) {
                    commitNewBatch(rolled)
                }
                lastRefreshAttemptAt = 0L
                val updated = getCurrentBatch()
                return@withLock SMangaUpdate(
                    manga = createRandomSlotManga(updated, confirmPending = false),
                    chapters = toChapters(updated),
                )
            }

            if (doubleReloadGuard) {
                val now = System.currentTimeMillis()
                val elapsed = now - lastRefreshAttemptAt
                if (elapsed > CONFIRM_WINDOW_MS) {
                    lastRefreshAttemptAt = now
                    return@withLock SMangaUpdate(
                        manga = createRandomSlotManga(current, confirmPending = true),
                        chapters = toChapters(current),
                    )
                }
                lastRefreshAttemptAt = 0L
            }

            val rolled = fetchRandomEntries(randomBatchSize, current.map { it.id }.toSet())
            if (rolled.isNotEmpty()) {
                commitNewBatch(rolled)
            }
            val updated = getCurrentBatch()
            SMangaUpdate(
                manga = createRandomSlotManga(updated, confirmPending = false),
                chapters = toChapters(updated),
            )
        }
    }

    private fun entryToDirectManga(entry: RolledEntry): SManga = SManga(
        url = "/$idPrefixUri/${entry.id}/",
        title = entry.title,
        status = SManga.Status.COMPLETED,
        thumbnailUrl = entry.coverUrl,
        genres = entry.tags,
        updateStrategy = UpdateStrategy.ONLY_FETCH_ONCE,
    )

    private fun createRandomSlotManga(rolled: List<RolledEntry>, confirmPending: Boolean): SManga {
        val latest = rolled.firstOrNull()
        val previous = loadEntry(KEY_PREFIX_PREV)
        return SManga(
            url = RANDOM_SLOT_URL,
            title = if (latest != null) "[Random] ${latest.title}" else "Random Slot",
            status = if (confirmPending) SManga.Status.ON_HIATUS else SManga.Status.ONGOING,
            thumbnailUrl = latest?.coverUrl,
            description = buildSlotDescription(rolled, previous, confirmPending),
            genres = buildList {
                add(TAG_ROLL_RANDOM)
                if (previous != null) add(TAG_PREV_RANDOM)
                latest?.tags?.take(12)?.forEach { tag ->
                    if (!tag.equals(TAG_ROLL_RANDOM, ignoreCase = true) && !tag.equals(TAG_PREV_RANDOM, ignoreCase = true)) {
                        add(tag)
                    }
                }
            },
            externalLinks = buildList {
                add(SManga.ExternalLink("Open Random on Web", randomEntryUrl))
                if (latest != null) {
                    add(SManga.ExternalLink("Current Gallery", "$baseUrl/$idPrefixUri/${latest.id}/"))
                }
                if (previous != null) {
                    add(SManga.ExternalLink("Previous Gallery", "$baseUrl/$idPrefixUri/${previous.id}/"))
                }
            },
            updateStrategy = UpdateStrategy.ALWAYS_UPDATE,
        )
    }

    private fun buildSlotDescription(
        rolled: List<RolledEntry>,
        previous: RolledEntry?,
        confirmPending: Boolean,
    ): String = buildString {
        if (confirmPending) {
            appendLine("[KONFIRMASI 1/2] Tarik refresh lagi dalam ${CONFIRM_WINDOW_MS / 1000} detik untuk ganti random baru!")
            appendLine("Jika tidak ditarik lagi, refresh otomatis batal & galeri ini tetap aman.")
            appendLine()
        }

        if (doubleReloadGuard) {
            appendLine("Mode pengaman aktif: tarik refresh 2x (dalam ${CONFIRM_WINDOW_MS / 1000} detik) untuk ganti (${randomBatchSize}x per refresh).")
        } else {
            appendLine("Tarik layar ke bawah (refresh) untuk mengacak bacaan baru (${randomBatchSize}x per refresh).")
        }

        appendLine("Tag cepat: tap '$TAG_ROLL_RANDOM' buat buka 1 random baru di Search" + if (previous != null) ", atau '$TAG_PREV_RANDOM' buat sebelumnya." else ".")
        appendLine("Direct random web: $randomEntryUrl")

        val latest = rolled.firstOrNull()
        if (latest != null) {
            appendLine()
            appendLine("Saat ini: ${latest.title} (${latest.meta})")
            appendLine("$baseUrl/$idPrefixUri/${latest.id}/")
        }

        if (previous != null) {
            appendLine()
            appendLine("Sebelumnya: ${previous.title}")
            append("$baseUrl/$idPrefixUri/${previous.id}/")
        }
    }.trim()

    private fun toChapters(entries: List<RolledEntry>): List<SChapter> = entries.mapIndexed { index, entry ->
        SChapter(
            url = "/$idPrefixUri/${entry.id}/",
            name = if (entries.size == 1) entry.title else "[${index + 1}] ${entry.title}",
            number = null,
            scanlators = listOf(entry.meta) + entry.groups,
            dateUpload = entry.rolledAt - index * 1000L,
            thumbnail = entry.coverUrl?.takeIf { it.isNotBlank() }?.let { SChapter.Thumbnail(it) },
        )
    }

    private fun getCurrentBatch(): List<RolledEntry> = cachedBatch.ifEmpty {
        listOfNotNull(loadEntry(KEY_PREFIX_CUR))
    }

    private fun commitNewBatch(newBatch: List<RolledEntry>) {
        val oldFirst = getCurrentBatch().firstOrNull()
        if (oldFirst != null && oldFirst.id != newBatch.firstOrNull()?.id) {
            saveEntry(KEY_PREFIX_PREV, oldFirst)
        }
        cachedBatch = newBatch
        newBatch.firstOrNull()?.let { saveEntry(KEY_PREFIX_CUR, it) }
    }

    private fun saveEntry(prefix: String, entry: RolledEntry) {
        preferences.edit()
            .putString("${prefix}_id", entry.id)
            .putString("${prefix}_title", entry.title)
            .putString("${prefix}_cover", entry.coverUrl.orEmpty())
            .putString("${prefix}_meta", entry.meta)
            .putString("${prefix}_groups", entry.groups.joinToString(LIST_SEP))
            .putString("${prefix}_tags", entry.tags.joinToString(LIST_SEP))
            .putLong("${prefix}_time", entry.rolledAt)
            .apply()
    }

    private fun loadEntry(prefix: String): RolledEntry? {
        val id = preferences.getString("${prefix}_id", null)?.takeIf { it.isNotBlank() } ?: return null
        val title = preferences.getString("${prefix}_title", null).orEmpty().ifBlank { "Gallery #$id" }
        val coverUrl = preferences.getString("${prefix}_cover", null)?.takeIf { it.isNotBlank() }
        val meta = preferences.getString("${prefix}_meta", null).orEmpty().ifBlank { "#$id" }
        val groups = preferences.getString("${prefix}_groups", null)
            ?.split(LIST_SEP)
            ?.filter { it.isNotBlank() }
            .orEmpty()
        val tags = preferences.getString("${prefix}_tags", null)
            ?.split(LIST_SEP)
            ?.filter { it.isNotBlank() }
            .orEmpty()
        val rolledAt = preferences.getLong("${prefix}_time", System.currentTimeMillis())
        return RolledEntry(id, title, coverUrl, meta, groups, tags, rolledAt)
    }

    private suspend fun fetchRandomEntries(batchSize: Int, excludeIds: Set<String>): List<RolledEntry> {
        val result = mutableListOf<RolledEntry>()
        val usedIds = mutableSetOf<String>()
        val now = System.currentTimeMillis()
        var attempts = 0
        val maxAttempts = batchSize * 3

        while (result.size < batchSize && attempts < maxAttempts) {
            if (attempts > 0) delay(300)
            attempts++

            val entry = try {
                client.get(randomEntryUrl, Fetch.DOCUMENT, CacheControl.FORCE_NETWORK).use { response ->
                    val id = response.request.url.toString().removeSuffix("/").substringAfterLast('/')
                    if (id.isBlank() || id == "random" || !usedIds.add(id)) {
                        return@use null
                    }
                    if (id in excludeIds && attempts < maxAttempts) {
                        return@use null
                    }

                    val doc = response.asJsoup()
                    val detailEl = doc.selectFirst(mangaDetailInfoSelector)
                    val rawTitle = doc.mangaTitle("h1")?.trim().takeUnless { it.isNullOrBlank() } ?: "Gallery #$id"
                    val groups = detailEl?.getInfoList("Groups").orEmpty()
                    val tags = detailEl?.getInfoList("Tags").orEmpty()
                    val langName = detailEl?.getInfoList("Languages")?.firstOrNull()
                    val pagesText = detailEl?.getInfoPages(doc)?.takeIf { it.isNotBlank() }?.let { "${it}p" }
                    val coverUrl = detailEl?.getCover() ?: doc.getCover()

                    val metaParts = buildList {
                        add("#$id")
                        if (!langName.isNullOrBlank()) add(langName)
                        if (pagesText != null) add(pagesText)
                    }

                    RolledEntry(
                        id = id,
                        title = rawTitle,
                        coverUrl = coverUrl,
                        meta = metaParts.joinToString(" • "),
                        groups = groups,
                        tags = tags,
                        rolledAt = now,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (result.isEmpty() && attempts >= maxAttempts) throw e
                null
            }

            if (entry != null) {
                result.add(entry)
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

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_DOUBLE_RELOAD_GUARD
            title = "Confirm reload 2x"
            summaryOff = "Langsung ganti pada refresh pertama"
            summaryOn = "Perlu tarik refresh 2x dalam 10 detik untuk ganti"
            setDefaultValue(true)
        }.also(screen::addPreference)
    }

    companion object {
        private const val RANDOM_SLOT_URL = "/random-slot/"
        private const val PREF_RANDOM_BATCH_SIZE = "pref_random_batch_size"
        private const val PREF_DOUBLE_RELOAD_GUARD = "pref_double_reload_guard"
        private const val DEFAULT_RANDOM_BATCH_SIZE = "1"
        private val RANDOM_BATCH_OPTIONS = arrayOf("1", "3", "5", "10")
        private const val CONFIRM_WINDOW_MS = 10_000L
        private const val KEY_LAST_REFRESH_ATTEMPT = "key_last_refresh_attempt"
        private const val KEY_PREFIX_CUR = "cur_entry"
        private const val KEY_PREFIX_PREV = "prev_entry"
        private const val LIST_SEP = "\u001F"
        private const val TAG_ROLL_RANDOM = "roll-random"
        private const val TAG_PREV_RANDOM = "prev-random"
    }
}

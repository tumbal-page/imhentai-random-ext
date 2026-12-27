package eu.kanade.tachiyomi.extension.all.imhentairandom

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.multisrc.galleryadults.GalleryAdults
import eu.kanade.tachiyomi.multisrc.galleryadults.RandomEntryFilter
import eu.kanade.tachiyomi.multisrc.galleryadults.imgAttr
import eu.kanade.tachiyomi.source.model.Filter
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
import kotlinx.serialization.json.JsonElement
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.IOException

class RandomModeFilter : Filter.Select<String>(
    "Random",
    arrayOf("Off", "Random manga", "Random slot", "Random slot (fast)"),
)

@Source
abstract class IMHentaiRandom : GalleryAdults() {

    private data class SlotConfig(
        val isFast: Boolean,
        val defaultUrl: String,
        val titlePrefix: String,
        val emptyTitle: String,
        val prefPrefix: String,
    )

    private data class RolledEntry(
        val id: String,
        val title: String,
        val altTitle: String,
        val coverUrl: String?,
        val author: String,
        val mangaLangTag: String,
        val meta: String,
        val groups: List<String>,
        val tags: List<String>,
        val extraPairs: List<Pair<String, String>>,
        val originalDescription: String,
        val rolledAt: Long,
    )

    private data class LocalizedText(
        val confirmLine1: String,
        val confirmLine2: String,
        val guardHint: String,
        val normalHint: String,
        val warning: String,
    )

    private val rollMutex = Mutex()
    private val cachedBatches = mutableMapOf<String, List<RolledEntry>>()
    private val justRolledFromSearch = mutableMapOf<String, Boolean>()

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

    private fun resolveSlotConfig(url: String): SlotConfig? = when (url) {
        RANDOM_SLOT_SAFE_URL, RANDOM_SLOT_LEGACY_URL -> SAFE_SLOT
        RANDOM_SLOT_FAST_URL -> FAST_SLOT
        else -> null
    }

    override fun getFilterList(data: JsonElement?): FilterList {
        val filters = super.getFilterList(data).list.toMutableList()
        val randomIndex = filters.indexOfFirst { it is RandomEntryFilter }
        if (randomIndex != -1) {
            filters[randomIndex] = RandomModeFilter()
        } else {
            filters.add(RandomModeFilter())
        }
        return FilterList(filters)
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
        when (filters.firstInstanceOrNull<RandomModeFilter>()?.state) {
            RANDOM_MODE_SLOT_SAFE -> return rollFromSearch(SAFE_SLOT)
            RANDOM_MODE_SLOT_FAST -> return rollFromSearch(FAST_SLOT)
            RANDOM_MODE_MANGA -> return client.get(randomEntryUrl, Fetch.DOCUMENT, CacheControl.FORCE_NETWORK).use { response ->
                randomEntryParse(response)
            }
        }

        return super.getSearchMangaList(page, query, filters)
    }

    private suspend fun rollFromSearch(config: SlotConfig): MangasPage = rollMutex.withLock {
        val previousIds = getCurrentBatch(config).map { it.id }.toSet()
        val rolled = fetchRandomEntries(randomBatchSize, previousIds)
        if (rolled.isNotEmpty()) {
            commitNewBatch(config, rolled)
            justRolledFromSearch[config.prefPrefix] = true
            if (!config.isFast) {
                lastRefreshAttemptAt = 0L
            }
        }
        val current = getCurrentBatch(config)
        MangasPage(listOf(createRandomSlotManga(config, config.defaultUrl, current, confirmPending = false)), false)
    }

    override suspend fun getRelatedMangaList(manga: SManga): List<SManga> {
        if (resolveSlotConfig(manga.url) != null) return emptyList()
        return super.getRelatedMangaList(manga)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val config = resolveSlotConfig(manga.url)
            ?: return super.getMangaUpdate(manga, chapters, fetchDetails, fetchChapters)

        return rollMutex.withLock {
            val current = getCurrentBatch(config)

            if (justRolledFromSearch[config.prefPrefix] == true && current.isNotEmpty()) {
                justRolledFromSearch[config.prefPrefix] = false
                if (!config.isFast) {
                    lastRefreshAttemptAt = 0L
                }
                return@withLock SMangaUpdate(
                    manga = createRandomSlotManga(config, manga.url, current, confirmPending = false),
                    chapters = toChapters(current),
                )
            }

            if (current.isEmpty()) {
                val rolled = fetchRandomEntries(randomBatchSize, emptySet())
                if (rolled.isNotEmpty()) {
                    commitNewBatch(config, rolled)
                }
                if (!config.isFast) {
                    lastRefreshAttemptAt = 0L
                }
                val updated = getCurrentBatch(config)
                return@withLock SMangaUpdate(
                    manga = createRandomSlotManga(config, manga.url, updated, confirmPending = false),
                    chapters = toChapters(updated),
                )
            }

            if (!config.isFast && doubleReloadGuard) {
                val now = System.currentTimeMillis()
                val elapsed = now - lastRefreshAttemptAt
                if (elapsed > CONFIRM_WINDOW_MS) {
                    lastRefreshAttemptAt = now
                    return@withLock SMangaUpdate(
                        manga = createRandomSlotManga(config, manga.url, current, confirmPending = true),
                        chapters = toChapters(current),
                    )
                }
                lastRefreshAttemptAt = 0L
            }

            val rolled = fetchRandomEntries(randomBatchSize, current.map { it.id }.toSet())
            if (rolled.isNotEmpty()) {
                commitNewBatch(config, rolled)
            }
            val updated = getCurrentBatch(config)
            SMangaUpdate(
                manga = createRandomSlotManga(config, manga.url, updated, confirmPending = false),
                chapters = toChapters(updated),
            )
        }
    }

    private fun localizedText(): LocalizedText = when (lang) {
        "ja" -> LocalizedText(
            confirmLine1 = "[1/2] 10秒以内にもう一度更新すると変更されます。",
            confirmLine2 = "そのままにすると現在のギャラリーを保持します。",
            guardHint = "10秒以内に2回更新すると新しいギャラリーが出ます。",
            normalHint = "更新すると新しいギャラリーが出ます。",
            warning = "注意: お気に入り登録はOK。ダウンロードは更新時に消えるため非推奨です。",
        )

        "es" -> LocalizedText(
            confirmLine1 = "[1/2] Recarga otra vez en 10s para cambiar.",
            confirmLine2 = "Espera 10s para mantener esta galería.",
            guardHint = "Recarga 2 veces (en 10s) para otra galería.",
            normalHint = "Recarga para otra galería.",
            warning = "Aviso: Guardar en favoritos es seguro. No descargues: se pierde al recargar.",
        )

        "fr" -> LocalizedText(
            confirmLine1 = "[1/2] Actualisez encore dans 10s pour changer.",
            confirmLine2 = "Attendez 10s pour garder cette galerie.",
            guardHint = "Actualisez 2x (en 10s) pour une autre galerie.",
            normalHint = "Actualisez pour une autre galerie.",
            warning = "Note : Favoris OK. Ne téléchargez pas : les chapitres disparaissent au rechargement.",
        )

        "ko" -> LocalizedText(
            confirmLine1 = "[1/2] 10초 안에 다시 새로고침하면 변경됩니다.",
            confirmLine2 = "그대로 두면 현재 갤러리가 유지됩니다.",
            guardHint = "10초 안에 2번 새로고침하면 새 갤러리가 나옵니다.",
            normalHint = "새로고침하면 새 갤러리가 나옵니다.",
            warning = "주의: 즐겨찾기는 안전합니다. 다운로드한 항목은 새로고침 시 사라집니다.",
        )

        "de" -> LocalizedText(
            confirmLine1 = "[1/2] In 10s erneut aktualisieren zum Wechseln.",
            confirmLine2 = "Warte 10s, um diese Galerie zu behalten.",
            guardHint = "2x aktualisieren (in 10s) für eine neue Galerie.",
            normalHint = "Aktualisieren für eine neue Galerie.",
            warning = "Hinweis: Favoriten sind sicher. Nicht herunterladen – Downloads verschwinden beim Neuladen.",
        )

        "ru" -> LocalizedText(
            confirmLine1 = "[1/2] Обновите ещё раз за 10 сек для смены.",
            confirmLine2 = "Подождите 10 сек, чтобы оставить эту.",
            guardHint = "Обновите 2 раза (за 10 сек) для новой галереи.",
            normalHint = "Обновите для новой галереи.",
            warning = "Важно: в избранное добавлять можно. Не скачивайте — после обновления главы пропадут.",
        )

        else -> LocalizedText(
            confirmLine1 = "[1/2] Refresh again within 10s to change.",
            confirmLine2 = "Wait 10s to keep this gallery.",
            guardHint = "Refresh 2x (within 10s) for a new gallery.",
            normalHint = "Refresh for a new gallery.",
            warning = "Note: Bookmarking is safe. Do not download—saved chapters vanish on reload.",
        )
    }

    private fun createRandomSlotManga(
        config: SlotConfig,
        targetUrl: String,
        rolled: List<RolledEntry>,
        confirmPending: Boolean,
    ): SManga {
        val latest = rolled.firstOrNull()
        return SManga(
            url = targetUrl,
            title = if (latest != null) "${config.titlePrefix} ${latest.title}" else config.emptyTitle,
            altTitles = latest?.altTitle?.takeIf { it.isNotBlank() }?.let(::listOf).orEmpty(),
            thumbnailUrl = latest?.coverUrl,
            author = latest?.author?.ifBlank { null },
            status = if (confirmPending) SManga.Status.ON_HIATUS else SManga.Status.ONGOING,
            language = latest?.mangaLangTag?.ifBlank { null },
            description = buildSlotDescription(config, rolled, confirmPending),
            genres = latest?.tags.orEmpty(),
            extraInfo = emptyList(),
            externalLinks = buildList {
                add(SManga.ExternalLink("Open Random on Web", randomEntryUrl))
                if (latest != null) {
                    add(SManga.ExternalLink("Current Gallery", "$baseUrl/$idPrefixUri/${latest.id}/"))
                }
            },
            updateStrategy = UpdateStrategy.ALWAYS_UPDATE,
        )
    }

    private fun buildSlotDescription(
        config: SlotConfig,
        rolled: List<RolledEntry>,
        confirmPending: Boolean,
    ): String {
        val text = localizedText()
        return buildString {
            if (confirmPending) {
                appendLine(text.confirmLine1)
                appendLine(text.confirmLine2)
                appendLine()
            }

            appendLine(if (!config.isFast && doubleReloadGuard) text.guardHint else text.normalHint)
            append(text.warning)

            val latest = rolled.firstOrNull()
            if (latest != null) {
                appendLine()
                appendLine()
                appendLine("---")
                appendLine(latest.title)
                if (latest.altTitle.isNotBlank()) {
                    appendLine(latest.altTitle)
                }
                if (latest.author.isNotBlank()) {
                    appendLine("Artist: ${latest.author}")
                }
                latest.extraPairs.forEach { (label, value) ->
                    appendLine("$label: $value")
                }
                if (latest.originalDescription.isNotBlank()) {
                    appendLine()
                    appendLine(latest.originalDescription)
                }
                if (rolled.size > 1) {
                    appendLine("(+${rolled.size - 1})")
                }
                append("$baseUrl/$idPrefixUri/${latest.id}/")
            }
        }.trim()
    }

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

    private fun getCurrentBatch(config: SlotConfig): List<RolledEntry> = cachedBatches[config.prefPrefix]
        .orEmpty()
        .ifEmpty { listOfNotNull(loadEntry(config.prefPrefix)) }

    private fun commitNewBatch(config: SlotConfig, newBatch: List<RolledEntry>) {
        cachedBatches[config.prefPrefix] = newBatch
        newBatch.firstOrNull()?.let { saveEntry(config.prefPrefix, it) }
    }

    private fun saveEntry(prefix: String, entry: RolledEntry) {
        preferences.edit()
            .putString("${prefix}_id", entry.id)
            .putString("${prefix}_title", entry.title)
            .putString("${prefix}_alt", entry.altTitle)
            .putString("${prefix}_cover", entry.coverUrl.orEmpty())
            .putString("${prefix}_author", entry.author)
            .putString("${prefix}_lang", entry.mangaLangTag)
            .putString("${prefix}_meta", entry.meta)
            .putString("${prefix}_groups", entry.groups.joinToString(LIST_SEP))
            .putString("${prefix}_tags", entry.tags.joinToString(LIST_SEP))
            .putString("${prefix}_extras", entry.extraPairs.joinToString(LIST_SEP) { "${it.first}$PAIR_SEP${it.second}" })
            .putString("${prefix}_desc", entry.originalDescription)
            .putLong("${prefix}_time", entry.rolledAt)
            .apply()
    }

    private fun loadEntry(prefix: String): RolledEntry? {
        val id = preferences.getString("${prefix}_id", null)?.takeIf { it.isNotBlank() } ?: return null
        val title = preferences.getString("${prefix}_title", null).orEmpty().ifBlank { "Gallery #$id" }
        val altTitle = preferences.getString("${prefix}_alt", null).orEmpty()
        val coverUrl = preferences.getString("${prefix}_cover", null)?.takeIf { it.isNotBlank() }
        val author = preferences.getString("${prefix}_author", null).orEmpty()
        val mangaLangTag = preferences.getString("${prefix}_lang", null).orEmpty()
        val meta = preferences.getString("${prefix}_meta", null).orEmpty().ifBlank { "#$id" }
        val groups = preferences.getString("${prefix}_groups", null)
            ?.split(LIST_SEP)
            ?.filter { it.isNotBlank() }
            .orEmpty()
        val tags = preferences.getString("${prefix}_tags", null)
            ?.split(LIST_SEP)
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            .orEmpty()
        val extraPairs = preferences.getString("${prefix}_extras", null)
            ?.split(LIST_SEP)
            ?.mapNotNull { item ->
                val idx = item.indexOf(PAIR_SEP)
                if (idx <= 0) return@mapNotNull null
                val label = item.substring(0, idx)
                val value = item.substring(idx + 1)
                if (label.isBlank() || value.isBlank() || label.equals("Tags", ignoreCase = true)) {
                    null
                } else {
                    label to value
                }
            }
            .orEmpty()
        val originalDescription = preferences.getString("${prefix}_desc", null).orEmpty()
        val rolledAt = preferences.getLong("${prefix}_time", System.currentTimeMillis())
        return RolledEntry(
            id = id,
            title = title,
            altTitle = altTitle,
            coverUrl = coverUrl,
            author = author,
            mangaLangTag = mangaLangTag,
            meta = meta,
            groups = groups,
            tags = tags,
            extraPairs = extraPairs,
            originalDescription = originalDescription,
            rolledAt = rolledAt,
        )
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
                    val details = runCatching { parseMangaDetails(doc) }.getOrNull()
                    val detailEl = doc.selectFirst(mangaDetailInfoSelector)
                    val rawTitle = details?.title?.trim().takeUnless { it.isNullOrBlank() }
                        ?: doc.mangaTitle("h1")?.trim().takeUnless { it.isNullOrBlank() }
                        ?: "Gallery #$id"
                    val altTitle = details?.altTitles?.firstOrNull()?.trim().orEmpty()
                    val coverUrl = details?.thumbnailUrl ?: detailEl?.getCover() ?: doc.getCover()
                    val author = details?.author?.trim().orEmpty()
                    val mangaLangTag = details?.language?.trim().orEmpty()
                    val groups = detailEl?.getInfoList("Groups").orEmpty()
                    val tags = details?.genres.orEmpty()
                        .ifEmpty { detailEl?.getInfoList("Tags").orEmpty() }
                        .map { it.trim() }
                        .filter { it.isNotBlank() }
                        .distinct()
                    val langName = detailEl?.getInfoList("Languages")?.firstOrNull()
                    val pagesText = detailEl?.getInfoPages(doc)?.takeIf { it.isNotBlank() }?.let { "${it}p" }
                    val extraPairs = details?.extraInfo.orEmpty()
                        .mapNotNull { info ->
                            val label = info.label.trim()
                            val value = info.value?.trim().orEmpty()
                            if (label.isBlank() || value.isBlank() || label.equals("Tags", ignoreCase = true)) {
                                null
                            } else {
                                label to value
                            }
                        }
                    val originalDescription = details?.description?.trim().orEmpty()

                    val metaParts = buildList {
                        add("#$id")
                        if (!langName.isNullOrBlank()) add(langName)
                        if (pagesText != null) add(pagesText)
                    }

                    RolledEntry(
                        id = id,
                        title = rawTitle,
                        altTitle = altTitle,
                        coverUrl = coverUrl,
                        author = author,
                        mangaLangTag = mangaLangTag,
                        meta = metaParts.joinToString(" • "),
                        groups = groups,
                        tags = tags,
                        extraPairs = extraPairs,
                        originalDescription = originalDescription,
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
            summaryOff = "Random slot changes immediately on first refresh"
            summaryOn = "Random slot requires 2x refresh within 10s (fast slot always 1x)"
            setDefaultValue(true)
        }.also(screen::addPreference)
    }

    companion object {
        private const val RANDOM_SLOT_LEGACY_URL = "/random-slot/"
        private const val RANDOM_SLOT_SAFE_URL = "/random-slot-safe/"
        private const val RANDOM_SLOT_FAST_URL = "/random-slot-fast/"
        private const val RANDOM_MODE_MANGA = 1
        private const val RANDOM_MODE_SLOT_SAFE = 2
        private const val RANDOM_MODE_SLOT_FAST = 3
        private const val PREF_RANDOM_BATCH_SIZE = "pref_random_batch_size"
        private const val PREF_DOUBLE_RELOAD_GUARD = "pref_double_reload_guard"
        private const val DEFAULT_RANDOM_BATCH_SIZE = "1"
        private val RANDOM_BATCH_OPTIONS = arrayOf("1", "3", "5", "10")
        private const val CONFIRM_WINDOW_MS = 10_000L
        private const val KEY_LAST_REFRESH_ATTEMPT = "key_last_refresh_attempt"
        private const val KEY_PREFIX_SAFE = "cur_entry"
        private const val KEY_PREFIX_FAST = "cur_fast_entry"
        private const val LIST_SEP = "\u001F"
        private const val PAIR_SEP = "\u001E"
        private val SAFE_SLOT = SlotConfig(
            isFast = false,
            defaultUrl = RANDOM_SLOT_SAFE_URL,
            titlePrefix = "[Random]",
            emptyTitle = "Random Slot",
            prefPrefix = KEY_PREFIX_SAFE,
        )
        private val FAST_SLOT = SlotConfig(
            isFast = true,
            defaultUrl = RANDOM_SLOT_FAST_URL,
            titlePrefix = "[Fast Random]",
            emptyTitle = "Random Slot (Fast)",
            prefPrefix = KEY_PREFIX_FAST,
        )
    }
}

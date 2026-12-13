package eu.kanade.tachiyomi.extension.all.tachidesk

import android.annotation.SuppressLint
import android.app.Application
import android.content.SharedPreferences
import android.text.InputType
import android.util.Log
import android.widget.Toast
import androidx.preference.CheckBoxPreference
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import com.apollographql.apollo.ApolloClient
import com.apollographql.apollo.api.Optional
import com.apollographql.apollo.network.okHttpClient
import eu.kanade.tachiyomi.extension.all.tachidesk.apollo.FetchMangaAndChaptersMutation
import eu.kanade.tachiyomi.extension.all.tachidesk.apollo.GetCategoriesQuery
import eu.kanade.tachiyomi.extension.all.tachidesk.apollo.GetChapterIdQuery
import eu.kanade.tachiyomi.extension.all.tachidesk.apollo.GetMangaAndChaptersDataQuery
import eu.kanade.tachiyomi.extension.all.tachidesk.apollo.GetPagesMutation
import eu.kanade.tachiyomi.extension.all.tachidesk.apollo.SearchMangaQuery
import eu.kanade.tachiyomi.extension.all.tachidesk.apollo.fragment.CategoryFragment
import eu.kanade.tachiyomi.extension.all.tachidesk.apollo.fragment.ChapterFragment
import eu.kanade.tachiyomi.extension.all.tachidesk.apollo.fragment.MangaFragment
import eu.kanade.tachiyomi.extension.all.tachidesk.apollo.type.IntFilterInput
import eu.kanade.tachiyomi.extension.all.tachidesk.apollo.type.MangaFilterInput
import eu.kanade.tachiyomi.extension.all.tachidesk.apollo.type.MangaStatus
import eu.kanade.tachiyomi.extension.all.tachidesk.apollo.type.StringFilterInput
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.UnmeteredSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.Filter.Sort.Selection
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.getIntOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.TimeUnit
import kotlin.CharSequence
import kotlin.collections.any
import kotlin.math.min

@Source
class Tachidesk(
    override val lang: String = "all",
    override val id: Long = 3100117499901280806L,
) : KeiSource(),
    ConfigurableSource,
    UnmeteredSource {
    override val name = "Suwayomi"

    private val json: Json by lazy { Json { ignoreUnknownKeys = true } }

    private inner class OkAuthorizationInterceptor(private val tokenManager: Lazy<TokenManager>) : Interceptor {
        @SuppressLint("KeiCustomException")
        private inner class UnauthorizedException(err: String) : Exception(err)
        private val authMutex = Mutex()

        @SuppressLint("KeiDebugLog")
        override fun intercept(chain: Interceptor.Chain): Response {
            val oldToken = tokenManager.value.token()
            return try {
                val response = chain.proceed(with(tokenManager.value) { chain.request().newBuilder().addToken() }.build())
                if (response.isUnauthorized()) {
                    response.close()
                    runBlocking {
                        authMutex.withLock { tokenManager.value.refresh(oldToken) }
                    }
                    throw UnauthorizedException("Unauthorized")
                } else {
                    response
                }
            } catch (_: UnauthorizedException) {
                Log.i(TAG, "Was Unauthorized, re-running with new token")
                chain.proceed(with(tokenManager.value) { chain.request().newBuilder().addToken() }.build())
            }
        }

        private fun Response.isUnauthorized(): Boolean = this.code == 401 || this.isGraphQLUnauthorized()
        private fun Response.isGraphQLUnauthorized(): Boolean = try {
            val body = this.peekBody(Long.MAX_VALUE).byteStream().use { it.parseAs<Outer>(json) }
            body.errors.any { it.message.contains("suwayomi.tachidesk.server.user.UnauthorizedException") || it.message == "Unauthorized" }
        } catch (_: Exception) {
            false
        }
    }

    private inner class CustomHeadersInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val headers = customHttpHeaders
            if (headers.isEmpty()) return chain.proceed(chain.request())

            val builder = chain.request().newBuilder()
            headers.forEach { builder.header(it.key, it.value) }
            return chain.proceed(builder.build())
        }
    }

    private fun createApolloClient(serverUrl: String): ApolloClient = ApolloClient.Builder()
        .serverUrl("$serverUrl/api/graphql")
        .okHttpClient(client)
        .build()

    override val baseUrl: String
        get() = getPrefBaseUrl()

    private var cachedApolloClient: ApolloClient? = null
    private var cachedApolloBaseUrl: String? = null

    private val apolloClient: ApolloClient
        get() {
            val url = checkedBaseUrl
            cachedApolloClient?.let { if (cachedApolloBaseUrl == url) return it }
            return createApolloClient(url).also {
                cachedApolloClient = it
                cachedApolloBaseUrl = url
            }
        }

    private val customHttpHeaders: Map<String, String>
        get() = getPrefCustomHttpHeaders().lineSequence()
            .filter(String::isNotBlank)
            .map { it.split(":", limit = 2) }
            .filter { it.size == 2 }
            .associate { it[0].trim() to it[1].trim() }

    private val tokenManager = lazy {
        TokenManager(
            { getPrefBaseAuthMode() },
            { getPrefBaseLogin() },
            { getPrefBasePassword() },
            { checkedBaseUrl },
            network.client.newBuilder()
                .dns(Dns.SYSTEM) // don't use DNS over HTTPS as it breaks IP addressing
                .callTimeout(2, TimeUnit.MINUTES)
                .addInterceptor(CustomHeadersInterceptor())
                .build(),
        )
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = this.dns(Dns.SYSTEM) // don't use DNS over HTTPS as it breaks IP addressing
        .callTimeout(2, TimeUnit.MINUTES)
        .addInterceptor(OkAuthorizationInterceptor(tokenManager))
        .addInterceptor(CustomHeadersInterceptor())

    override fun Headers.Builder.configureHeaders(): Headers.Builder {
        tokenManager.value.getHeaders().forEach {
            add(it.name, it.value)
        }
        customHttpHeaders.forEach { add(it.key, it.value) }
        return this
    }

    // ------------- Popular Manga -------------

    // Route the popular manga view through search to avoid duplicate code path
    override suspend fun getPopularMangaList(page: Int): MangasPage = getSearchMangaList(page, "", FilterList())

    // ------------- Latest Manga -------------

    override suspend fun getLatestMangaList(page: Int): MangasPage = getSearchMangaList(
        page,
        "",
        FilterList(SortBy(sortByOptions).apply { state = Selection(3, false) }),
    )

    // ------------- Manga Details and Chapters -------------

    override fun getMangaUrl(manga: SManga): String = "$checkedBaseUrl/manga/${manga.url}"

    override fun getChapterUrl(chapter: SChapter): String {
        val mangaId = chapter.url.substringBefore(' ', "")
        val chapterSourceOrder = chapter.url.substringAfter(' ', "")
        return "$checkedBaseUrl/manga/$mangaId/chapter/$chapterSourceOrder"
    }

    private suspend fun getMangaAndChaptersData(
        id: Int,
        manga: SManga,
        chapters: List<SChapter>,
        getManga: Boolean,
        getChapters: Boolean,
    ): SMangaUpdate {
        val response = apolloClient
            .query(
                GetMangaAndChaptersDataQuery(id, getManga, getChapters),
            )
            .execute()
        val data = response.dataAssertNoErrors
        return SMangaUpdate(
            data.manga?.mangaFragment?.toSManga() ?: manga,
            data.chapters?.nodes?.map { it.chapterFragment.toSChapter() } ?: chapters,
        )
    }

    private suspend fun fetchMangaAndChaptersData(
        id: Int,
        manga: SManga,
        chapters: List<SChapter>,
        fetchManga: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val response = apolloClient
            .mutation(
                FetchMangaAndChaptersMutation(
                    id,
                    fetchManga = fetchManga,
                    fetchChapters = fetchChapters,
                ),
            )
            .execute()
        val data = response.dataAssertNoErrors
        return SMangaUpdate(
            data.fetchMangaAndChapters?.manga?.mangaFragment?.toSManga() ?: manga,
            data.fetchMangaAndChapters?.chapters
                ?.sortedByDescending { it.chapterFragment.sourceOrder }
                ?.map { it.chapterFragment.toSChapter() }
                ?: chapters,
        )
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = if (fetchDataFromSource()) {
        try {
            fetchMangaAndChaptersData(
                manga.url.toInt(),
                manga,
                chapters,
                fetchDetails,
                fetchChapters,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            withContext(Dispatchers.Main) {
                @SuppressLint("KeiToast")
                Toast.makeText(Injekt.get<Application>(), "Failed to fetch manga: ${e.message}", Toast.LENGTH_LONG).show()
            }
            try {
                getMangaAndChaptersData(
                    manga.url.toInt(),
                    manga,
                    chapters,
                    fetchDetails,
                    fetchChapters,
                )
            } catch (fallback: CancellationException) {
                throw fallback.apply { addSuppressed(e) }
            } catch (fallback: Exception) {
                throw e.apply { addSuppressed(fallback) }
            }
        }
    } else {
        getMangaAndChaptersData(
            manga.url.toInt(),
            manga,
            chapters,
            fetchDetails,
            fetchChapters,
        )
    }

    // ------------- Page List -------------

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterId = chapter.memo.getIntOrNull("id") ?: run {
            val mangaId = chapter.url.substringBefore(' ', "").toInt()
            val chapterSourceOrder = chapter.url.substringAfter(' ', "").toInt()

            val response = apolloClient
                .query(
                    GetChapterIdQuery(mangaId, chapterSourceOrder),
                )
                .execute()

            response.dataAssertNoErrors
                .chapters
                .nodes
                .single()
                .id
        }

        val pages = apolloClient
            .mutation(
                GetPagesMutation(chapterId),
            )
            .execute()

        return pages.dataAssertNoErrors
            .fetchChapterPages!!
            .pages
            .mapIndexed { index, url ->
                Page(
                    index + 1,
                    imageUrl = "$checkedBaseUrl$url",
                )
            }
    }

    // ------------- Filters & Search -------------

    override val supportsFilterFetching: Boolean = true

    private val resultsPerPageOptions = listOf(10, 15, 20, 25)
    private val defaultResultsPerPage = resultsPerPageOptions.first()

    private val sortByOptions = listOf(
        "Title",
        "Artist",
        "Author",
        "Date added",
        "Total chapters",
        "Latest uploaded chapter",
        "Latest fetched chapter",
        "Recently read",
        "Unread chapters",
        "Downloaded chapters",
    )
    private val defaultSortByIndex = 0

    private val allCategory = FilterListData.CategoryItem("All", -1)

    private var tagList: List<String> = emptyList()
    private val tagModeAndString = "AND"
    private val tagModeOrString = "OR"
    private val tagModes = listOf(tagModeAndString, tagModeOrString)
    private val defaultIncludeTagModeIndex = tagModes.indexOf(tagModeAndString)
    private val defaultExcludeTagModeIndex = tagModes.indexOf(tagModeOrString)
    private val tagFilterModeIncludeString = "Include"
    private val tagFilterModeExcludeString = "Exclude"

    class CategorySelect(
        val categoryList: List<FilterListData.CategoryItem>,
    ) : Filter.Select<String>("Category", categoryList.map { it.name }.toTypedArray())

    class ResultsPerPageSelect(options: List<Int>) : Filter.Select<Int>("Results per page", options.toTypedArray())

    class SortBy(options: List<String>) :
        Filter.Sort(
            "Sort by",
            options.toTypedArray(),
            Selection(0, true),
        )

    class Tag(name: String, state: Int) : Filter.TriState(name, state)

    class TagFilterMode(type: String, tagModes: List<String>, defaultIndex: Int = 0) : Filter.Select<String>(type, tagModes.toTypedArray(), defaultIndex)

    class TagSelector(tagList: List<String>) :
        Filter.Group<Tag>(
            "Tags",
            tagList.map { tag -> Tag(tag, 0) },
        )

    class TagFilterModeGroup(
        tagModes: List<String>,
        includeString: String,
        excludeString: String,
        includeDefaultIndex: Int = 0,
        excludeDefaultIndex: Int = 0,
    ) : Filter.Group<TagFilterMode>(
        "Tag Filter Modes",
        listOf(
            TagFilterMode(includeString, tagModes, includeDefaultIndex),
            TagFilterMode(excludeString, tagModes, excludeDefaultIndex),
        ),
    )

    @Serializable
    class FilterListData(
        val categories: List<CategoryItem>,
    ) {
        @Serializable
        class CategoryItem(val name: String, val id: Int, val isDefault: Boolean = id == 0)
    }

    override suspend fun fetchFilterData(): JsonElement {
        val response = apolloClient
            .query(
                GetCategoriesQuery(),
            ).execute()

        val categoryList = response.dataAssertNoErrors
                .categories
                .nodes
                .map { it.categoryFragment }

        return json.encodeToJsonElement(
            FilterListData(
                listOf(allCategory) + categoryList.map {
                    FilterListData.CategoryItem(it.name, it.id)
                },
            ),
        )
    }

    override fun getFilterList(data: JsonElement?): FilterList {
        val data = data?.parseAs<FilterListData>(json)

        return FilterList(
            Filter.Header("Press reset to refresh tag list and attempt to fetch categories."),
            Filter.Header("Tag list shows only the tags of currently displayed manga."),
            Filter.Header("\"All\" shows all manga regardless of category."),
            CategorySelect(data?.categories.orEmpty().ifEmpty { listOf(allCategory) }),
            Filter.Separator(),
            TagFilterModeGroup(
                tagModes,
                tagFilterModeIncludeString,
                tagFilterModeExcludeString,
                defaultIncludeTagModeIndex,
                defaultExcludeTagModeIndex,
            ),
            TagSelector(tagList),
            SortBy(sortByOptions),
            ResultsPerPageSelect(resultsPerPageOptions),
        )
    }

    private fun refreshTagList(mangaList: List<MangaFragment>) {
        val newTagList = mutableListOf<String>()
        mangaList.forEach { mangaDetails ->
            newTagList.addAll(mangaDetails.genre)
        }
        tagList = newTagList
            .distinctBy { tag -> tag.lowercase() }
            .sortedBy { tag -> tag.lowercase() }
            .filter { tag -> tag.trim() != "" }
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        // Embed search query and scope into URL params for processing in searchMangaParse
        var currentCategory: FilterListData.CategoryItem? = null
        var resultsPerPage = defaultResultsPerPage
        var sortByIndex = defaultSortByIndex
        var sortByAscending = true
        val tagIncludeList = mutableListOf<String>()
        val tagExcludeList = mutableListOf<String>()
        var tagFilterIncludeModeIndex = defaultIncludeTagModeIndex
        var tagFilterExcludeModeIndex = defaultExcludeTagModeIndex

        filters.forEach { filter ->
            when (filter) {
                is CategorySelect -> currentCategory = filter.categoryList.getOrNull(filter.state)
                is ResultsPerPageSelect -> resultsPerPage = resultsPerPageOptions[filter.state]
                is SortBy -> {
                    sortByIndex = filter.state?.index ?: sortByIndex
                    sortByAscending = filter.state?.ascending ?: sortByAscending
                }

                is TagFilterModeGroup -> {
                    filter.state.forEach { tagFilterMode ->
                        when (tagFilterMode.name) {
                            tagFilterModeIncludeString ->
                                tagFilterIncludeModeIndex =
                                    tagFilterMode.state

                            tagFilterModeExcludeString ->
                                tagFilterExcludeModeIndex =
                                    tagFilterMode.state
                        }
                    }
                }

                is TagSelector -> {
                    filter.state.forEach { tagFilter ->
                        when {
                            tagFilter.isIncluded() -> tagIncludeList.add(tagFilter.name)
                            tagFilter.isExcluded() -> tagExcludeList.add(tagFilter.name)
                        }
                    }
                }

                else -> {}
            }
        }
        val sortByProperty = sortByOptions[sortByIndex]
        val tagFilterIncludeMode = tagModes[tagFilterIncludeModeIndex]
        val tagFilterExcludeMode = tagModes[tagFilterExcludeModeIndex]

        val filterInput = mutableListOf<MangaFilterInput>()
        // Search specific category if selected, -1 is `all`
        if (currentCategory != null && currentCategory.id >= 0) {
            filterInput.add(
                MangaFilterInput(
                    categoryId = Optional.present(
                        if (currentCategory.isDefault) {
                            IntFilterInput(
                                isNull = Optional.present(true),
                            )
                        } else {
                            IntFilterInput(
                                equalTo = Optional.present(currentCategory.id),
                            )
                        },
                    ),
                ),
            )
        }

        val filterConfigs = mutableListOf<Triple<Boolean, String, List<String>>>()
        if (tagExcludeList.isNotEmpty()) {
            filterConfigs.add(
                Triple(
                    false,
                    tagFilterExcludeMode,
                    tagExcludeList,
                ),
            )
        }
        if (tagIncludeList.isNotEmpty()) {
            filterConfigs.add(
                Triple(
                    true,
                    tagFilterIncludeMode,
                    tagIncludeList,
                ),
            )
        }

        filterConfigs.mapNotNullTo(filterInput) { config ->
            val isInclude = config.first
            val filterMode = config.second
            val filteredTagList = config.third
            val filterTagList = filteredTagList.map {
                MangaFilterInput(
                    genre = Optional.present(
                        if (isInclude) {
                            StringFilterInput(
                                includesInsensitive = Optional.present(it),
                            )
                        } else {
                            StringFilterInput(
                                notIncludesInsensitive = Optional.present(it),
                            )
                        },
                    ),
                )
            }
            when (filterMode) {
                tagModeAndString -> MangaFilterInput(
                    and = Optional.present(filterTagList),
                )

                tagModeOrString -> MangaFilterInput(
                    or = Optional.present(filterTagList),
                )

                else -> null
            }
        }

        // Filter according to search terms.
        if (query.isNotEmpty()) {
            val queryFilters = listOf(
                MangaFilterInput(
                    title = Optional.present(
                        StringFilterInput(includesInsensitive = Optional.present(query)),
                    ),
                ),
                MangaFilterInput(
                    url = Optional.present(
                        StringFilterInput(includesInsensitive = Optional.present(query)),
                    ),
                ),
                MangaFilterInput(
                    artist = Optional.present(
                        StringFilterInput(includesInsensitive = Optional.present(query)),
                    ),
                ),
                MangaFilterInput(
                    author = Optional.present(
                        StringFilterInput(includesInsensitive = Optional.present(query)),
                    ),
                ),
                MangaFilterInput(
                    description = Optional.present(
                        StringFilterInput(includesInsensitive = Optional.present(query)),
                    ),
                ),
            )
            filterInput.add(
                MangaFilterInput(
                    or = Optional.present(queryFilters),
                ),
            )
        }

        val optionalFilterInput = if (filterInput.isNotEmpty()) {
            Optional.present(filterInput)
        } else {
            Optional.absent()
        }

        // Construct a list of all manga in the required categories by querying each one
        val response = apolloClient.query(
            SearchMangaQuery(optionalFilterInput),
        ).execute()

        val mangaList = response.dataAssertNoErrors
            .mangas
            .nodes
            .map { it.mangaFragment }
            .distinctBy { it.id }

        // Filter by tags
        var searchResults = mangaList.toList()

        // Sort results
        searchResults = when (sortByProperty) {
            "Title" -> searchResults.sortedBy { it.title }
            "Artist" -> searchResults.sortedBy { it.artist }
            "Author" -> searchResults.sortedBy { it.author }
            "Date added" -> searchResults.sortedBy { it.inLibraryAt }
            "Total chapters" -> searchResults.sortedBy { it.chapters.totalCount }
            "Latest uploaded chapter" -> searchResults.sortedBy { it.latestUploadedChapter?.uploadDate ?: 0 }
            "Latest fetched chapter" -> searchResults.sortedBy { it.latestFetchedChapter?.fetchedAt ?: 0 }
            "Recently read" -> searchResults.sortedBy { it.latestReadChapter?.lastReadAt ?: 0 }
            "Unread chapters" -> searchResults.sortedBy { it.unreadCount }
            "Downloaded chapters" -> searchResults.sortedBy { it.downloadCount }
            else -> searchResults
        }
        if (!sortByAscending) {
            searchResults = searchResults.asReversed()
        }

        // Get new list of tags from the search results
        refreshTagList(searchResults)

        // Paginate results
        val hasNextPage: Boolean
        with(paginateResults(searchResults, page, resultsPerPage)) {
            searchResults = first
            hasNextPage = second
        }

        return MangasPage(searchResults.map { mangaData -> mangaData.toSManga() }, hasNextPage)
    }

    // ------------- Settings -------------

    private val preferences: SharedPreferences by getPreferencesLazy()

    // ------------- Preferences -------------
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addPreference(screen.editTextPreference(ADDRESS_TITLE, ADDRESS_DEFAULT, baseUrl, false, "i.e. http://192.168.1.115:4567", ADDRESS_TITLE))
        screen.addPreference(screen.editListPreference(MODE_TITLE, MODE_DEFAULT, getPrefBaseAuthMode().title, AuthMode.entries.map { it.title }, AuthMode.entries.map { it.toString() }, "Must match Suwayomi's auth_mode setting", MODE_TITLE))
        screen.addPreference(screen.editTextPreference(LOGIN_TITLE, LOGIN_DEFAULT, getPrefBaseLogin(), false, "", LOGIN_KEY))
        screen.addPreference(screen.editTextPreference(PASSWORD_TITLE, PASSWORD_DEFAULT, getPrefBasePassword(), true, "", PASSWORD_KEY))
        screen.addPreference(screen.checkBoxPreference(TRACKER_DELETE_TITLE, TRACKER_DELETE_DEFAULT, "", TRACKER_DELETE_KEY))
        screen.addPreference(screen.checkBoxPreference(FETCH_DATA_FROM_SOURCE_TITLE, FETCH_DATA_FROM_SOURCE_DEFAULT, "", FETCH_DATA_FROM_SOURCE_TITLE))
        screen.addPreference(screen.checkBoxPreference(MENTION_SOURCE_IN_DESCRIPTION_TITLE, MENTION_SOURCE_IN_DESCRIPTION_DEFAULT, "", MENTION_SOURCE_IN_DESCRIPTION_KEY))
        screen.addPreference(screen.editTextPreference(CUSTOM_HTTP_HEADERS_TITLE, CUSTOM_HTTP_HEADERS_DEFAULT, "", false, "", CUSTOM_HTTP_HEADERS_TITLE, "One per line, e.g.:\nHeader1: value1\nHeader2: value2"))
    }

    /** boilerplate for [EditTextPreference] */
    @SuppressLint("KeiDebugLog", "ApplySharedPref")
    private fun PreferenceScreen.editTextPreference(title: String, default: String, value: String, isPassword: Boolean = false, placeholder: String, key: String, dialogMessage: String? = null): EditTextPreference = EditTextPreference(context).apply {
        this.key = title
        this.title = title
        summary = value.ifEmpty { placeholder }
        this.setDefaultValue(default)
        dialogTitle = title
        this.dialogMessage = dialogMessage

        if (isPassword) {
            setOnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        }

        setOnPreferenceChangeListener { _, newValue ->
            try {
                preferences.edit().putString(key, newValue as String).commit()
            } catch (e: Exception) {
                Log.e(TAG, "Exception while setting text preference", e)
                false
            }
        }
    }

    @SuppressLint("KeiDebugLog", "ApplySharedPref")
    private fun PreferenceScreen.editListPreference(title: String, default: String, value: String, entries: List<CharSequence>, entryValues: List<CharSequence>, placeholder: String, key: String): ListPreference = ListPreference(context).apply {
        this.key = title
        this.title = title
        this.entries = entries.toTypedArray()
        this.entryValues = entryValues.toTypedArray()
        summary = value.ifEmpty { placeholder }
        this.setDefaultValue(default)

        setOnPreferenceChangeListener { _, newValue ->
            try {
                preferences.edit().putString(key, newValue as String).commit()
            } catch (e: Exception) {
                Log.e(TAG, "Exception while setting text preference", e)
                false
            }
        }
    }

    @SuppressLint("KeiDebugLog", "ApplySharedPref")
    private fun PreferenceScreen.checkBoxPreference(title: String, default: Boolean, placeholder: String, key: String): CheckBoxPreference = CheckBoxPreference(context).apply {
        this.key = title
        this.title = title
        summary = placeholder
        this.setDefaultValue(default)

        setOnPreferenceChangeListener { _, newValue ->
            try {
                preferences.edit().putBoolean(key, newValue as Boolean).commit()
            } catch (e: Exception) {
                Log.e(TAG, "Exception while setting boolean preference", e)
                false
            }
        }
    }

    enum class AuthMode(val title: String) {
        NONE("None"),
        BASIC_AUTH("Basic Authentication"),
        SIMPLE_LOGIN("Simple Login"),
        UI_LOGIN("UI Login"),
    }

    private fun getPrefBaseUrl(): String = preferences.getString(ADDRESS_TITLE, ADDRESS_DEFAULT)!!
    private fun getPrefBaseAuthMode(): AuthMode {
        if (!preferences.contains(MODE_TITLE) && getPrefBasePassword().isNotEmpty() && getPrefBaseLogin().isNotEmpty()) {
            return AuthMode.BASIC_AUTH
        }
        return AuthMode.valueOf(preferences.getString(MODE_TITLE, MODE_DEFAULT)!!)
    }
    private fun getPrefBaseLogin(): String = preferences.getString(LOGIN_KEY, LOGIN_DEFAULT)!!
    private fun getPrefBasePassword(): String = preferences.getString(PASSWORD_KEY, PASSWORD_DEFAULT)!!

    @Suppress("unused") // used in the app to handle tracker
    private fun getPrefTrackerDelete(): Boolean = preferences.getBoolean(TRACKER_DELETE_KEY, TRACKER_DELETE_DEFAULT)
    private fun fetchDataFromSource(): Boolean = preferences.getBoolean(FETCH_DATA_FROM_SOURCE_TITLE, FETCH_DATA_FROM_SOURCE_DEFAULT)
    private fun getPrefMentionSourceInDescription(): Boolean = preferences.getBoolean(MENTION_SOURCE_IN_DESCRIPTION_KEY, MENTION_SOURCE_IN_DESCRIPTION_DEFAULT)
    private fun getPrefCustomHttpHeaders(): String = preferences.getString(CUSTOM_HTTP_HEADERS_TITLE, CUSTOM_HTTP_HEADERS_DEFAULT)!!

    companion object {
        private const val ADDRESS_TITLE = "Server URL Address"
        private const val ADDRESS_DEFAULT = ""
        private const val MODE_TITLE = "Login Mode"
        private const val MODE_DEFAULT = "NONE"
        private const val LOGIN_KEY = "Login (Basic Auth)"
        private const val LOGIN_TITLE = "Login"
        private const val LOGIN_DEFAULT = ""
        private const val PASSWORD_KEY = "Password (Basic Auth)"
        private const val PASSWORD_TITLE = "Password"
        private const val PASSWORD_DEFAULT = ""
        private const val TRACKER_DELETE_KEY = "Tracker Delete"
        private const val TRACKER_DELETE_TITLE = "Tracker: Delete downloaded files from Suwayomi when marking chapters as read"
        private const val TRACKER_DELETE_DEFAULT = false
        private const val FETCH_DATA_FROM_SOURCE_TITLE = "Fetch Data From Source"
        private const val FETCH_DATA_FROM_SOURCE_DEFAULT = true
        private const val MENTION_SOURCE_IN_DESCRIPTION_KEY = "Mention Source in Description"
        private const val MENTION_SOURCE_IN_DESCRIPTION_TITLE = "Append the original remote source to the end of all manga's descriptions"
        private const val MENTION_SOURCE_IN_DESCRIPTION_DEFAULT = false
        private const val CUSTOM_HTTP_HEADERS_TITLE = "Custom HTTP headers"
        private const val CUSTOM_HTTP_HEADERS_DEFAULT = ""

        private const val TAG = "Tachidesk"
    }

    // ------------- Util -------------

    private fun MangaFragment.toSManga(): SManga {
        val builder = MarkdownDescription.Builder().markdown(description)
        if (getPrefMentionSourceInDescription() && source != null) {
            val url = realUrl
            if (url != null) {
                builder.links(listOf(source.displayName to url), "Source")
            } else {
                builder.field("Source", source.displayName)
            }
        }
        return SManga(
            url = id.toString(),
            title = title,
            thumbnailUrl = thumbnailUrl?.let { url -> "$cleanUrl$url" },
            artist = artist,
            author = author,
            status = when (status) {
                MangaStatus.ONGOING -> SManga.Status.ONGOING
                MangaStatus.COMPLETED -> SManga.Status.COMPLETED
                MangaStatus.LICENSED -> SManga.Status.LICENSED
                MangaStatus.PUBLISHING_FINISHED -> SManga.Status.PUBLISHING_FINISHED
                MangaStatus.CANCELLED -> SManga.Status.CANCELLED
                MangaStatus.ON_HIATUS -> SManga.Status.ON_HIATUS
                MangaStatus.UNKNOWN, MangaStatus.UNKNOWN__ -> SManga.Status.UNKNOWN
            },
            description = builder.build(),
            genre = genre.joinToString(),
        )
    }

    private fun ChapterFragment.toSChapter() = SChapter(
        url = "$mangaId $sourceOrder",
        name = name,
        chapterNumber = chapterNumber.toString().toFloat(),
        scanlator = scanlator,
        dateUpload = uploadDate,
        memo = buildJsonObject {
            put("id", id)
        },
    )

    private val cleanUrl: String
        get(): String = baseUrl.trimEnd('/')

    private val checkedBaseUrl: String
        get(): String = cleanUrl.ifEmpty { throw RuntimeException("Set Tachidesk server url in extension settings") }

    private fun paginateResults(mangaList: List<MangaFragment>, page: Int, itemsPerPage: Int): Pair<List<MangaFragment>, Boolean> {
        var hasNextPage = false
        val pageItems = if (mangaList.isNotEmpty()) {
            val fromIndex = (page - 1) * itemsPerPage
            val toIndex = min(fromIndex + itemsPerPage, mangaList.size)
            hasNextPage = toIndex < mangaList.size
            mangaList.subList(fromIndex, toIndex)
        } else {
            mangaList
        }
        return Pair(pageItems, hasNextPage)
    }
}

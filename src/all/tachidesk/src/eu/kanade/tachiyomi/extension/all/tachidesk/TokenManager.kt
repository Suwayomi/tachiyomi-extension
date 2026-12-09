package eu.kanade.tachiyomi.extension.all.tachidesk

import android.annotation.SuppressLint
import android.util.Log
import com.apollographql.apollo.ApolloClient
import com.apollographql.apollo.api.http.HttpHeader
import com.apollographql.apollo.network.okHttpClient
import eu.kanade.tachiyomi.extension.all.tachidesk.apollo.LoginMutation
import eu.kanade.tachiyomi.extension.all.tachidesk.apollo.RefreshTokenMutation
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.post
import kotlinx.coroutines.flow.single
import okhttp3.CacheControl
import okhttp3.Credentials
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request

class TokenManager(
    private val mode: () -> Tachidesk.AuthMode,
    private val user: () -> String,
    private val pass: () -> String,
    private val baseUrl: () -> String,
    private val baseClient: OkHttpClient,
) {
    private var currentToken: String? = null
    private var refreshToken: String? = null
    private var cookies: String = ""
    private var acquiredWith: CredentialSnapshot? = null

    private data class TokenTuple(val accessToken: String?, val refreshToken: String?)

    private data class CredentialSnapshot(
        val mode: Tachidesk.AuthMode,
        val user: String,
        val pass: String,
        val baseUrl: String,
    )

    // Tokens and cookies are bound to the credentials they were acquired with; drop them when the settings changed
    private fun syncCredentials() {
        val snapshot = CredentialSnapshot(mode(), user(), pass(), baseUrl())
        if (snapshot == acquiredWith) return
        currentToken = null
        refreshToken = null
        cookies = ""
        acquiredWith = snapshot
    }

    fun getHeaders(): List<HttpHeader> {
        syncCredentials()
        val headers = mutableListOf<HttpHeader>()
        when (mode()) {
            Tachidesk.AuthMode.NONE -> { }
            Tachidesk.AuthMode.BASIC_AUTH -> {
                val credentials = Credentials.basic(user(), pass())
                headers.add(HttpHeader("Authorization", credentials))
            }
            Tachidesk.AuthMode.SIMPLE_LOGIN -> headers.add(HttpHeader("Cookie", cookies))
            Tachidesk.AuthMode.UI_LOGIN -> headers.add(HttpHeader("Authorization", "Bearer $currentToken"))
        }
        return headers.toList()
    }

    fun token(): Any? {
        syncCredentials()
        return when (mode()) {
            Tachidesk.AuthMode.SIMPLE_LOGIN -> cookies
            Tachidesk.AuthMode.UI_LOGIN -> TokenTuple(currentToken, refreshToken)
            else -> null
        }
    }

    fun Request.Builder.addToken(): Request.Builder {
        syncCredentials()
        return when (mode()) {
            Tachidesk.AuthMode.BASIC_AUTH -> {
                val credentials = Credentials.basic(user(), pass())
                this.header("Authorization", credentials)
            }
            Tachidesk.AuthMode.SIMPLE_LOGIN -> this.header("Cookie", cookies)
            Tachidesk.AuthMode.UI_LOGIN -> this.header("Authorization", "Bearer $currentToken")
            else -> this
        }
    }

    @SuppressLint("KeiDebugLog")
    suspend fun refresh(oldToken: Any?) {
        syncCredentials()
        Log.v(TAG, "Refreshing token for mode ${mode()}")
        when (mode()) {
            Tachidesk.AuthMode.SIMPLE_LOGIN -> {
                if (oldToken != cookies) {
                    Log.i(TAG, "Refusing to refresh cookie: Changed since original call, another request likely already refreshed, try again")
                    return
                }

                // Before login, fetch login HTML page for its contained csrf-token
                val loginPageHtml = baseClient.get(
                    "${baseUrl()}/login.html",
                    headers = Headers.EMPTY,
                    cacheControl = CacheControl.FORCE_NETWORK, // Bypass cache to avoid getting cached page with outdated csrf token
                    fetch = Fetch.DOCUMENT,
                ).use { it.body.string() }

                // Extract csrf-token from login form
                val csrfToken = csrfRegex.find(loginPageHtml)?.groupValues?.get(1).orEmpty()
                if (csrfToken.isEmpty()) Log.d(TAG, "No CSRF token on login page found, perhaps older server version")

                val formBody = FormBody.Builder()
                    .add("user", user()).add("pass", pass())
                    .add("csrf-token", csrfToken).build()
                baseClient.newBuilder().followRedirects(false).build().post(
                    "${baseUrl()}/login.html",
                    headers = Headers.EMPTY,
                    body = formBody,
                    fetch = Fetch.DOCUMENT,
                    ensureSuccess = false,
                ).use { result ->
                    // login.html redirects when successful
                    if (!result.isRedirect) {
                        val err = result.body.string().replace(simpleAuthErrorBody) {
                            it.groups[1]!!.value
                        }
                        Log.v(TAG, "Cookie refresh failed, server did not redirect, error: $err")
                        throw Exception("Login failed: $err")
                    }
                    cookies = result.header("Set-Cookie", "")!!
                }
                Log.v(TAG, "Cookie successfully refreshed")
            }
            Tachidesk.AuthMode.UI_LOGIN -> {
                if (oldToken != TokenTuple(currentToken, refreshToken)) {
                    Log.i(TAG, "Refusing to refresh token: Changed since original call, another request likely already refreshed, try again")
                    return
                }

                val apollo = createApolloClient()
                refreshToken?.let {
                    Log.v(TAG, "Refresh token known, asking for new access token")
                    val response = apollo.mutation(RefreshTokenMutation(it))
                        .toFlow()
                        .single()
                    if (response.hasErrors()) {
                        Log.w(TAG, "Invalid refresh token")
                        this.refreshToken = null
                    }

                    this.currentToken = response.dataAssertNoErrors.refreshToken.accessToken
                    return
                }

                Log.v(TAG, "No previous login, asking for tokens with username and password")
                val response = apollo.mutation(LoginMutation(user(), pass()))
                    .toFlow()
                    .single()
                if (response.hasErrors()) {
                    Log.w(TAG, "Invalid credentials")
                }
                currentToken = response.dataAssertNoErrors.login.accessToken
                refreshToken = response.dataAssertNoErrors.login.refreshToken
            }
            else -> {}
        }
    }

    private fun createApolloClient(): ApolloClient = ApolloClient.Builder()
        .serverUrl("${baseUrl()}/api/graphql")
        .okHttpClient(baseClient)
        .build()

    companion object {
        private const val TAG = "Tachidesk.TokenManager"

        private val csrfRegex = Regex("""name="csrf-token"\s+value="([^"]*)"""")
        private val simpleAuthErrorBody = ".*<div class=\"error\">([^<]*)</div>.*".toRegex(RegexOption.DOT_MATCHES_ALL)
    }
}

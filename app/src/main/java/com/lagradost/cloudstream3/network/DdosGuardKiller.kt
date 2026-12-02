package com.lagradost.cloudstream3.network

import androidx.annotation.AnyThread
import com.lagradost.cloudstream3.app
import com.lagradost.nicehttp.Requests.Companion.await
import com.lagradost.nicehttp.cookies
import kotlinx.coroutines.runBlocking
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.ConcurrentHashMap

/**
 * @param alwaysBypass will pre-emptively fetch ddos guard cookies if true.
 * If false it will only try to get cookies when a request returns 403
 * */
// As seen in https://github.com/anime-dl/anime-downloader/blob/master/anime_downloader/sites/erairaws.py
@AnyThread
class DdosGuardKiller(private val alwaysBypass: Boolean) : Interceptor {
    val savedCookiesMap: MutableMap<String, Map<String, String>> = ConcurrentHashMap()

    @Volatile
    private var ddosBypassPath: String? = null

    // Dedicated Dispatcher sharing app.baseClient's pool while forwarding DNS dynamically so DoH changes apply live
    private val bypassClient by lazy {
        app.baseClient.newBuilder()
            .dns(okhttp3.Dns { hostname -> app.baseClient.dns.lookup(hostname) })
            .dispatcher(Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 16
            })
            .build()
    }

    private val bypassRequests by lazy {
        com.lagradost.nicehttp.Requests(bypassClient).apply {
            defaultHeaders = app.defaultHeaders
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response = runBlocking {
        val request = chain.request()
        if (alwaysBypass) {
            val resp = bypassDdosGuard(request)
            if (resp.code == 403) {
                resp.close()
                savedCookiesMap.remove(request.url.host)
                return@runBlocking bypassDdosGuard(request)
            }
            return@runBlocking resp
        }

        val response = chain.proceed(request)
        return@runBlocking if (response.code == 403) {
            response.close()
            savedCookiesMap.remove(request.url.host)
            bypassDdosGuard(request)
        } else response
    }

    private suspend fun bypassDdosGuard(request: Request): Response {
        val existingPath = ddosBypassPath
        if (existingPath == null) {
            val jsText = bypassRequests.get("https://check.ddos-guard.net/check.js").let { resp ->
                resp.okhttpResponse.use { resp.text }
            }
            ddosBypassPath = Regex("'(.*?)'").find(jsText)?.groupValues?.getOrNull(1)?.takeIf { candidate ->
                // Prevent authority/userinfo injection (e.g. "//evil.com", "@evil.com")
                candidate.startsWith("/") && !candidate.startsWith("//") &&
                    !candidate.contains("@") && !candidate.contains("..") &&
                    candidate.none { it.isWhitespace() }
            }
        }

        val safeBypassPath = ddosBypassPath
            ?: throw java.io.IOException("Blocked unsafe or missing DDoS-Guard bypass path")

        val cookies =
            savedCookiesMap[request.url.host]
                // If no cookies are found fetch and save em.
                ?: (request.url.scheme + "://" + request.url.host + safeBypassPath).let { bypassUrl ->
                    // Use SafeDns-protected bypassRequests with isolated Dispatcher to prevent SSRF & deadlock
                    bypassRequests.get(bypassUrl).let { resp ->
                        resp.okhttpResponse.use { resp.cookies }
                    }.also { cookies ->
                        savedCookiesMap[request.url.host] = cookies
                    }
                }

        val headers = getHeaders(request.headers.toMap(), cookies + request.cookies)
        return bypassClient.newCall(
            request.newBuilder()
                .headers(headers)
                .build()
        ).await()
    }
}

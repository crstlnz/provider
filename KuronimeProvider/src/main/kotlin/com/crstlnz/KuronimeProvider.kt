package com.crstlnz

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.extractors.helper.AesHelper
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.math.BigInteger
import java.net.URI
import java.net.URLDecoder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.ArrayList
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class KuronimeProvider : MainAPI() {
    override var mainUrl = "https://kuronime.sbs"
    private var animekuUrl = "https://animeku.org"
    override var name = "Kuronime+"
    override val hasQuickSearch = true
    override val hasMainPage = true
    override var lang = "id"
    override val supportedTypes = setOf(
        TvType.Anime, TvType.AnimeMovie, TvType.OVA
    )

    companion object {
        const val KEY = "3&!Z0M,VIZ;dZW=="
        fun getType(t: String): TvType {
            return if (t.contains("OVA", true) || t.contains("Special", true)) TvType.OVA
            else if (t.contains("Movie", true)) TvType.AnimeMovie
            else TvType.Anime
        }

        fun getStatus(t: String): ShowStatus {
            return when (t) {
                "Completed" -> ShowStatus.Completed
                "Ongoing" -> ShowStatus.Ongoing
                else -> ShowStatus.Completed
            }
        }
    }

    override val mainPage = mainPageOf(
        "$mainUrl/page/" to "New Episodes",
        "$mainUrl/popular-anime/page/" to "Popular Anime",
        "$mainUrl/movies/page/" to "Movies",
//        "$mainUrl/genres/donghua/page/" to "Donghua",
//        "$mainUrl/live-action/page/" to "Live Action",
    )

    override suspend fun getMainPage(
        page: Int, request: MainPageRequest
    ): HomePageResponse {
        val req = app.get(request.data + page)
        mainUrl = getBaseUrl(req.url)
        val document = req.document
        val pageJson = document.selectFirst("script[data-page=app]")?.data()
        val pageData = parseJsonSafe(pageJson, InertiaPage::class.java)

        val items = pageData?.props?.anime ?: pageData?.props?.latest?.all ?: emptyList()
        val home = items.mapNotNull { it.toSearchResult() }
        val lastPage = pageData?.props?.pagination?.lastPage ?: pageData?.props?.latestLastPage
        val hasNext = if (lastPage != null) page < lastPage else home.isNotEmpty()

        return newHomePageResponse(request.name, home, hasNext = hasNext)
    }

    private fun getProperAnimeLink(uri: String): String {
        return if (uri.contains("/anime/")) {
            uri
        } else {
            var title = uri.substringAfter("$mainUrl/")
            title = when {
                (title.contains("-episode")) && !(title.contains("-movie")) -> Regex("nonton-(.+)-episode").find(
                    title
                )?.groupValues?.get(1).toString()

                (title.contains("-movie")) -> Regex("nonton-(.+)-movie").find(title)?.groupValues?.get(
                    1
                ).toString()

                else -> title
            }

            "$mainUrl/anime/$title"
        }
    }

    private fun InertiaAnimeItem.toSearchResult(): AnimeSearchResponse? {
        val title = this.title?.trim() ?: return null
        val href = when {
            !this.slug.isNullOrBlank() -> "$mainUrl/anime/${this.slug}"
            !this.href.isNullOrBlank() -> getProperAnimeLink(fixUrl(this.href))
            else -> return null
        }
        val epNum = this.episode ?: this.episodes?.released
        val tvType = getType(this.type ?: "TV")
        return newAnimeSearchResponse(title, href, tvType) {
            this.posterUrl = fixUrlNull(this@toSearchResult.poster)
            addSub(epNum)
        }
    }

    private fun Element.toSearchResult(): AnimeSearchResponse {
        val href = getProperAnimeLink(fixUrlNull(this.selectFirst("a")?.attr("href")).toString())
        val title = this.select(".bsuxtt, .tt > h4").text().trim()

        val posterEl = this.selectFirst("img[itemprop]")
        val posterUrl = fixUrlNull(
            posterEl?.attr("src") ?: posterEl?.attr("data-src")
        )?.substringBefore("?resize=")
        val epNum = this.select(".ep").text().replace(Regex("\\D"), "").trim().toIntOrNull()
        val tvType = getType(this.selectFirst(".bt > span")?.text().toString())
        return newAnimeSearchResponse(title, href, tvType) {
            this.posterUrl = posterUrl
            addSub(epNum)
        }

    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    override suspend fun search(query: String): List<SearchResponse>? {
        val req = app.get(
            "$mainUrl/anime",
            params = mapOf("q" to query)
        )
        mainUrl = getBaseUrl(req.url)
        val pageJson = req.document.selectFirst("script[data-page=app]")?.data()
        val pageData = parseJsonSafe(pageJson, InertiaPage::class.java)
        return pageData?.props?.anime?.mapNotNull { it.toSearchResult() }
    }

    override suspend fun load(url: String): AnimeLoadResponse {
        val document = app.get(url).document
        val pageJson = document.selectFirst("script[data-page=app]")?.data()
        val pageData = parseJsonSafe(pageJson, InertiaLoadPage::class.java)
        val anime = pageData?.props?.anime
            ?: throw ErrorLoadingException("Failed to load anime data")

        val title = anime.title?.trim().orEmpty()
        val poster = fixUrlNull(anime.poster)
        val banner = fixUrlNull(anime.banner)
        val tags = anime.genres.mapNotNull { it.label }
        val type = getType(anime.type ?: "tv")
        val trailer = anime.trailer
        val year = anime.year
        val status = getStatus(anime.status ?: "")
        val description = anime.description

        val episodes = pageData.props.episodes.mapNotNull { ep ->
            val link = fixUrlNull(ep.href) ?: return@mapNotNull null
            newEpisode(link) {
                this.episode = ep.number
                this.name = ep.title
            }
        }

        val tracker = APIHolder.getTracker(listOf(title), TrackerType.getTypes(type), year, true)
        return newAnimeLoadResponse(title, url, type) {
            engName = title
            posterUrl = tracker?.image ?: poster
            backgroundPosterUrl = tracker?.cover ?: banner
            this.year = year
            addEpisodes(DubStatus.Subbed, episodes)
            showStatus = status
            plot = description
            addTrailer(trailer)
            this.tags = tags
            addMalId(tracker?.malId)
            addAniListId(tracker?.aniId?.toIntOrNull())
        }
    }

    fun extractEncodedString(input: String): String? {
        // Pattern to match variable declaration with Base64-like string
        // Looking for: var [any_name] = "[base64_string]";
        val pattern = Regex("""var\s+\w+\s*=\s*"([A-Za-z0-9+/=]{100,})";""")
        return try {
            val match = pattern.find(input)
            match?.groups?.get(1)?.value
        } catch (e: Exception) {
            null
        }
    }


    private fun toUnsigned32(bi: BigInteger): ByteArray {
        val bytes = bi.toByteArray()
        val out = ByteArray(32)
        when {
            bytes.size == 32 -> return bytes
            bytes.size > 32 -> System.arraycopy(bytes, bytes.size - 32, out, 0, 32)
            else -> System.arraycopy(bytes, 0, out, 32 - bytes.size, bytes.size)
        }
        return out
    }

    private fun hkdfSha256(salt: ByteArray, ikm: ByteArray, info: ByteArray, length: Int = 32): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info)
        mac.update(1.toByte())
        return mac.doFinal().copyOf(length)
    }

    private val jsonMapper = jacksonObjectMapper().configure(
        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
        false
    )

    private fun <T> parseJsonSafe(json: String?, clazz: Class<T>): T? {
        if (json.isNullOrBlank()) return null
        return try {
            jsonMapper.readValue(json, clazz)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun <T> securePost(
        url: String,
        feature: String,
        keyNamespace: String,
        referer: String,
        cookies: Map<String, String>,
        xsrfToken: String,
        clazz: Class<T>,
        extraBody: Map<String, String> = emptyMap(),
    ): T? {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val pub = kp.public as ECPublicKey
        val clientPubRaw = ByteArray(65).apply {
            this[0] = 0x04
            System.arraycopy(toUnsigned32(pub.w.affineX), 0, this, 1, 32)
            System.arraycopy(toUnsigned32(pub.w.affineY), 0, this, 33, 32)
        }
        val kParam = Base64.getUrlEncoder().withoutPadding().encodeToString(clientPubRaw)

        val payload = LinkedHashMap<String, String>(extraBody.size + 1).apply {
            putAll(extraBody)
            put("k", kParam)
        }
        val jsonBody = jsonMapper.writeValueAsString(payload)
        val body = jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType())

        val respText = app.post(
            url,
            requestBody = body,
            referer = referer,
            cookies = cookies,
            headers = mapOf(
                "Accept" to "application/json",
                "Content-Type" to "application/json",
                "X-Requested-With" to "XMLHttpRequest",
                "X-XSRF-TOKEN" to xsrfToken,
            )
        ).text

        val encrypted = parseJsonSafe(respText, EncryptedPayload::class.java)
        if (encrypted?.v == 1 && encrypted.k != null && encrypted.n != null && encrypted.c != null) {
            val urlDecoder = Base64.getUrlDecoder()
            val srvPubRaw = urlDecoder.decode(encrypted.k)
            val sx = srvPubRaw.copyOfRange(1, 33)
            val sy = srvPubRaw.copyOfRange(33, 65)
            val srvSpec = ECPublicKeySpec(
                ECPoint(BigInteger(1, sx), BigInteger(1, sy)),
                pub.params
            )
            val srvPub = KeyFactory.getInstance("EC").generatePublic(srvSpec)

            val ka = KeyAgreement.getInstance("ECDH")
            ka.init(kp.private)
            ka.doPhase(srvPub, true)
            val sharedSecret = ka.generateSecret()

            val aesKey = hkdfSha256(
                clientPubRaw,
                sharedSecret,
                "$keyNamespace-response-v1:$feature".toByteArray(Charsets.UTF_8)
            )
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(aesKey, "AES"),
                GCMParameterSpec(128, urlDecoder.decode(encrypted.n))
            )
            cipher.updateAAD("v1:$feature".toByteArray(Charsets.UTF_8))
            val plainText = String(cipher.doFinal(urlDecoder.decode(encrypted.c)), Charsets.UTF_8)
            return parseJsonSafe(plainText, clazz)
        }
        return parseJsonSafe(respText, clazz)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data).document
        mainUrl = getBaseUrl(data)
        val keyNamespace = document.selectFirst("html")?.attr("data-key-namespace")
            ?.ifBlank { null } ?: "kuro"
        val pageJson = document.selectFirst("script[data-page=app]")?.data()
        val pageData = parseJsonSafe(pageJson, InertiaEpisodeLoadPage::class.java)
        val slug = pageData?.props?.episode?.slug
            ?: data.trimEnd('/').substringAfterLast('/')

        val csrfResp = app.get(
            "$mainUrl/api/v1/csrf-token",
            headers = mapOf("Accept" to "application/json")
        )
        val cookies = csrfResp.cookies
        val rawXsrf = cookies.entries.firstOrNull { it.key.endsWith("-xsrf") }?.value ?: ""
        val xsrfToken = URLDecoder.decode(rawXsrf, "UTF-8")

        val stream = securePost(
            url = "$mainUrl/api/v1/episodes/$slug/stream",
            feature = "stream",
            keyNamespace = keyNamespace,
            referer = data,
            cookies = cookies,
            xsrfToken = xsrfToken,
            clazz = StreamResponse::class.java,
        ) ?: throw ErrorLoadingException("Failed to load stream data")

        argamaps({
            val m3u8Url = stream.url ?: return@argamaps
            val links = M3u8Helper.generateM3u8(
                this.name,
                m3u8Url,
                "$mainUrl/",
                headers = mapOf("Origin" to mainUrl)
            )
            for (link in links) {
                callback(link)
            }
        }, {
            val embeds = stream.embeds.ifEmpty { pageData?.props?.episode?.servers ?: emptyList() }
            embeds.amap { embed ->
                loadFixedExtractor(
                    embed.src,
                    embed.name,
                    "$mainUrl/",
                    subtitleCallback,
                    callback
                )
            }
        }, {
            stream.mirrors.amap { mirror ->
                val host = mirror.host ?: return@amap
                mirror.sources.amap { source ->
                    val label = source.label ?: return@amap
                    val mirrorResp = securePost(
                        url = "$mainUrl/api/v1/episodes/$slug/mirror",
                        feature = "mirror",
                        keyNamespace = keyNamespace,
                        referer = data,
                        cookies = cookies,
                        xsrfToken = xsrfToken,
                        clazz = MirrorUrlResponse::class.java,
                        extraBody = mapOf(
                            "kind" to "embed",
                            "host" to host,
                            "label" to label,
                        )
                    )
                    loadFixedExtractor(
                        mirrorResp?.url,
                        label,
                        "$mainUrl/",
                        subtitleCallback,
                        callback
                    )
                }
            }
        })

        return true
    }

    private fun String.toJsonFormat(): String {
        return if (this.startsWith("\"")) this.substringAfter("\"").substringBeforeLast("\"")
            .replace("\\\"", "\"") else this
    }

    private suspend fun loadFixedExtractor(
        url: String? = null,
        quality: String? = null,
        referer: String? = null,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val targetUrl = url ?: return
        val resolvedQuality = getQualityFromName(quality)
        val collected = mutableListOf<ExtractorLink>()
        loadExtractor(targetUrl, referer, subtitleCallback) { link ->
            collected.add(link)
        }
        for (link in collected) {
            if (resolvedQuality != Qualities.Unknown.value) {
                callback.invoke(
                    newExtractorLink(
                        source = link.source,
                        name = link.name,
                        url = link.url,
                        type = link.type,
                    ) {
                        this.referer = link.referer
                        this.quality = resolvedQuality
                        this.headers = link.headers
                        this.extractorData = link.extractorData
                    }
                )
            } else {
                callback.invoke(link)
            }
        }
    }

    private fun getBaseUrl(url: String): String {
        return URI(url).let {
            "${it.scheme}://${it.host}"
        }
    }

    data class Mirrors(
        @JsonProperty("embed") val embed: Map<String, Map<String, String>> = emptyMap(),
    )

    data class Sources(
        @JsonProperty("src") var src: String? = null,
    )

    data class Servers(
        @JsonProperty("src") var src: String? = null,
        @JsonProperty("mirror") var mirror: String? = null,
    )

    data class All(
        @JsonProperty("post_image") var postImage: String? = null,
        @JsonProperty("post_image_html") var postImageHtml: String? = null,
        @JsonProperty("ID") var ID: Int? = null,
        @JsonProperty("post_title") var postTitle: String? = null,
        @JsonProperty("post_genres") var postGenres: String? = null,
        @JsonProperty("post_type") var postType: String? = null,
        @JsonProperty("post_latest") var postLatest: String? = null,
        @JsonProperty("post_sub") var postSub: String? = null,
        @JsonProperty("post_link") var postLink: String? = null
    )

    data class Anime(
        @JsonProperty("all") var all: ArrayList<All> = arrayListOf(),
    )

    data class InertiaPage(
        @JsonProperty("props") val props: InertiaProps? = null,
    )

    data class InertiaProps(
        @JsonProperty("latest") val latest: InertiaLatest? = null,
        @JsonProperty("latestLastPage") val latestLastPage: Int? = null,
        @JsonProperty("anime") val anime: List<InertiaAnimeItem>? = null,
        @JsonProperty("pagination") val pagination: InertiaPagination? = null,
    )

    data class InertiaLatest(
        @JsonProperty("all") val all: List<InertiaAnimeItem>? = null,
    )

    data class InertiaPagination(
        @JsonProperty("page") val page: Int? = null,
        @JsonProperty("lastPage") val lastPage: Int? = null,
    )

    data class InertiaEpisodes(
        @JsonProperty("released") val released: Int? = null,
        @JsonProperty("total") val total: Int? = null,
    )

    data class InertiaAnimeItem(
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("href") val href: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("episodes") val episodes: InertiaEpisodes? = null,
        @JsonProperty("episode") val episode: Int? = null,
    )

    data class InertiaLoadPage(
        @JsonProperty("props") val props: InertiaLoadProps? = null,
    )

    data class InertiaLoadProps(
        @JsonProperty("anime") val anime: InertiaAnimeDetail? = null,
        @JsonProperty("episodes") val episodes: List<InertiaEpisodeItem> = emptyList(),
    )

    data class InertiaGenre(
        @JsonProperty("label") val label: String? = null,
        @JsonProperty("href") val href: String? = null,
    )

    data class InertiaAnimeDetail(
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("banner") val banner: String? = null,
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("year") val year: Int? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("status") val status: String? = null,
        @JsonProperty("trailer") val trailer: String? = null,
        @JsonProperty("genres") val genres: List<InertiaGenre> = emptyList(),
    )

    data class InertiaEpisodeItem(
        @JsonProperty("number") val number: Int? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("href") val href: String? = null,
    )

    data class EncryptedPayload(
        @JsonProperty("v") val v: Int? = null,
        @JsonProperty("k") val k: String? = null,
        @JsonProperty("n") val n: String? = null,
        @JsonProperty("c") val c: String? = null,
    )

    data class InertiaEpisodeLoadPage(
        @JsonProperty("props") val props: InertiaEpisodeLoadProps? = null,
    )

    data class InertiaEpisodeLoadProps(
        @JsonProperty("episode") val episode: InertiaEpisodeDetail? = null,
    )

    data class InertiaEpisodeDetail(
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("servers") val servers: List<EmbedServer> = emptyList(),
    )

    data class EmbedServer(
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("src") val src: String? = null,
    )

    data class MirrorSource(
        @JsonProperty("label") val label: String? = null,
    )

    data class MirrorEntry(
        @JsonProperty("host") val host: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("sources") val sources: List<MirrorSource> = emptyList(),
    )

    data class StreamResponse(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("mirrors") val mirrors: List<MirrorEntry> = emptyList(),
        @JsonProperty("embeds") val embeds: List<EmbedServer> = emptyList(),
    )

    data class MirrorUrlResponse(
        @JsonProperty("url") val url: String? = null,
    )

    data class Search(
        @JsonProperty("anime") var anime: ArrayList<Anime> = arrayListOf()
    )

}

fun <R> argamaps(
    vararg transforms: suspend () -> R,
) = runBlocking {
    transforms.map {
        async {
            try {
                it.invoke()
            } catch (e: Exception) {
                logError(e)
            }
        }
    }.map { it.await() }
}
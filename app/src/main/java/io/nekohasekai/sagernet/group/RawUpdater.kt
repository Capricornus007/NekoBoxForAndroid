package io.nekohasekai.sagernet.group

import android.annotation.SuppressLint
import android.os.Build
import android.provider.Settings
import androidx.core.net.toUri
import androidx.room.withTransaction
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SubscriptionFilterMode
import io.nekohasekai.sagernet.database.*
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.KryoConverters
import io.nekohasekai.sagernet.fmt.amneziawg.AmneziaWGBean
import io.nekohasekai.sagernet.fmt.amneziawg.toAmneziaWGBean
import io.nekohasekai.sagernet.fmt.http.HttpBean
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria1Json
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria2Json
import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.fmt.juicity.JuicityBean
import io.nekohasekai.sagernet.fmt.openvpn.parseOpenVPNConfig
import io.nekohasekai.sagernet.fmt.parseSingBoxEndpoint
import io.nekohasekai.sagernet.fmt.parseSingBoxOutbound
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.shadowsocks.parseShadowsocks
import io.nekohasekai.sagernet.fmt.shadowsocksr.ShadowsocksRBean
import io.nekohasekai.sagernet.fmt.shadowsocksr.parseShadowsocksR
import io.nekohasekai.sagernet.fmt.snell.parseClashSnell
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.trojan_go.parseTrojanGo
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.XhttpExtraConverter
import io.nekohasekai.sagernet.fmt.v2ray.isTLS
import io.nekohasekai.sagernet.fmt.v2ray.normalizeXhttpMode
import io.nekohasekai.sagernet.fmt.v2ray.setTLS
import io.nekohasekai.sagernet.fmt.wireguard.AmneziaWireGuardImporter
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardPeerSpec
import io.nekohasekai.sagernet.fmt.wireguard.formatWireGuardPeerBlocks
import io.nekohasekai.sagernet.ktx.*
import libcore.Libcore
import moe.matsuri.nb4a.Protocols
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.utils.Util
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.YAMLException

@Suppress("EXPERIMENTAL_API_USAGE")
object RawUpdater : GroupUpdater() {
    // Deletion circuit breaker: only guards groups of at least this many nodes, and trips as
    // soon as the fetched unique node count falls below this share of what is stored.
    private const val CIRCUIT_BREAK_MIN_PROFILES = 10
    private const val CIRCUIT_BREAK_MAX_DROP_RATIO = 0.7

    internal fun subscriptionFilterActive(filterMode: Int, filterRegex: String): Boolean = filterMode != SubscriptionFilterMode.DISABLED && filterRegex.isNotBlank()

    /**
     * Apply the subscription name filter. Matching ignores case - people type "hk" for a
     * subscription that labels its nodes "Hong Kong" - and a pattern the regex engine
     * rejects is logged and skipped instead of aborting the whole update.
     */
    // isai：訂閱請求的 HWID/自訂 header 支援。
    // ANDROID_ID 是訂閱端拿來辨識裝置的既有協議，不是廣告追蹤；HardwareIds 規則屬誤報。
    @SuppressLint("HardwareIds")
    private fun buildHwidHeaders(customParams: String?): Map<String, String> {
        val params = if (customParams.isNullOrBlank()) {
            mapOf(
                "hwid" to (Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID) ?: ""),
                "os" to "Android",
                "osversion" to Build.VERSION.RELEASE.orEmpty(),
                "model" to listOf(Build.MANUFACTURER, Build.MODEL)
                    .filter { it.isNotBlank() }
                    .joinToString(" "),
            )
        } else {
            buildMap {
                customParams.split(',', '\n').forEach { pair ->
                    val trimmed = pair.trim()
                    val separator = trimmed.indexOf('=')
                    if (separator <= 0) return@forEach
                    val key = trimmed.substring(0, separator).trim().lowercase()
                    val value = trimmed.substring(separator + 1).trim()
                    if (key in allowedHwidParams && value.isValidHeaderValue()) {
                        put(key, value)
                    }
                }
            }
        }
        return buildMap {
            params["hwid"]?.takeIf { it.isNotBlank() }?.let { put("x-hwid", it) }
            params["os"]?.takeIf { it.isNotBlank() }?.let { put("x-device-os", it) }
            params["osversion"]?.takeIf { it.isNotBlank() }?.let { put("x-ver-os", it) }
            params["model"]?.takeIf { it.isNotBlank() }?.let { put("x-device-model", it) }
        }
    }

    private val allowedHwidParams = setOf("hwid", "os", "osversion", "model")

    private fun String.isValidHeaderValue(): Boolean = isNotEmpty() && length < 1000 && none { it == '\n' || it == '\r' }

    /**
     * Apply the subscription name filter. Matching ignores case - people type "hk" for a
     * subscription that labels its nodes "Hong Kong" - and a pattern the regex engine
     * rejects is logged and skipped instead of aborting the whole update.
     */
    internal fun applySubscriptionFilter(
        proxies: List<AbstractBean>,
        filterMode: Int,
        filterRegex: String,
    ): List<AbstractBean> {
        if (!subscriptionFilterActive(filterMode, filterRegex)) return proxies
        val regex = try {
            filterRegex.trim().toRegex(RegexOption.IGNORE_CASE)
        } catch (e: Exception) {
            Logs.w("Invalid subscription filter regex '$filterRegex': ${e.readableMessage}")
            return proxies
        }
        val filtered = when (filterMode) {
            SubscriptionFilterMode.INCLUDE -> proxies.filter { regex.containsMatchIn(it.displayName()) }
            SubscriptionFilterMode.EXCLUDE -> proxies.filterNot { regex.containsMatchIn(it.displayName()) }
            else -> proxies
        }
        Logs.d("After filter (mode=$filterMode): ${filtered.size}")
        return filtered
    }

    /**
     * An include/exclude filter is the user asking for a smaller group, so its result must
     * never be read as a truncated subscription response.
     */
    internal fun deletionCircuitBreak(existsSize: Int, fetchedSize: Int, filterActive: Boolean): Boolean = !filterActive && existsSize >= CIRCUIT_BREAK_MIN_PROFILES &&
        fetchedSize < existsSize * CIRCUIT_BREAK_MAX_DROP_RATIO

    internal data class ReconciliationResult(
        val contentChanged: Boolean,
        val orderChanged: Boolean,
    )

    internal fun reconcileExistingProfile(
        entity: ProxyEntity,
        bean: AbstractBean,
        userOrder: Long,
    ): ReconciliationResult {
        val existsBean = entity.requireBean()
        bean.customOutboundJson = existsBean.customOutboundJson
        bean.customConfigJson = existsBean.customConfigJson
        // isai：匯入 WG 的 useConfigRoutes 是使用者選擇，訂閱更新不得覆蓋。
        if (bean is WireGuardBean && existsBean is WireGuardBean) {
            bean.useConfigRoutes = existsBean.useConfigRoutes
        }

        val contentChanged = existsBean != bean
        val orderChanged = entity.userOrder != userOrder
        if (contentChanged || orderChanged) {
            entity.putBean(bean)
        }
        if (orderChanged) {
            entity.userOrder = userOrder
        }

        return ReconciliationResult(contentChanged, orderChanged)
    }

    @SuppressLint("Recycle")
    override suspend fun doUpdate(
        proxyGroup: ProxyGroup,
        subscription: SubscriptionBean,
        userInterface: GroupManager.Interface?,
        byUser: Boolean,
    ) {
        val groupSnapshot = KryoConverters.serialize(proxyGroup)
        val link = subscription.link
        var proxies: List<AbstractBean>
        var rawText: String? = null
        if (link.startsWith("content://")) {
            val contentText = app.contentResolver.openInputStream(link.toUri())
                ?.use { it.readTextBounded() }
            rawText = contentText

            proxies = contentText?.let { parseRaw(contentText) }
                ?: error(app.getString(R.string.no_proxies_found_in_subscription))
        } else {
            val fetch = { useProxy: Boolean ->
                Libcore.newHttpClient().apply {
                    if (useProxy) {
                        trySocks5(
                            DataStore.mixedPort,
                            DataStore.mixedInboundUser,
                            DataStore.mixedInboundPass,
                        )
                        tryH3Direct()
                    }
                    when (DataStore.appTLSVersion) {
                        "1.3" -> restrictedTLS()
                    }
                }.newRequest().apply {
                    if (DataStore.allowInsecureOnRequest) {
                        allowInsecure()
                    }
                    setURL(subscription.link)
                    setUserAgent(
                        subscription.customUserAgent.takeIf { it.isNotBlank() }
                            ?: DataStore.spoofUserAgent.takeIf { it.isNotBlank() }
                            ?: USER_AGENT,
                    )
                    // isai：訂閱附 HWID/自訂 header。
                    if (subscription.sendHwid == true) {
                        for ((key, value) in buildHwidHeaders(subscription.customHwidParams)) {
                            setHeader(key, value)
                        }
                    }
                    parseSubscriptionHeaders(subscription.customHeaders.orEmpty()).forEach { (key, value) -> setHeader(key, value) }
                }.execute()
            }
            // 訂閱流量走本地 mixed 入站，所以代理沒起來或壞掉時「更新訂閱」會整批失敗，
            // 使用者看到的是「這個訂閱壞了」而不是「代理沒起來」。開關打開時，帶代理失敗
            // 之後再直連試一次。預設關：訂閱網址自帶 token，直連會把它從本機網路發出去。
            val response = try {
                fetch(true)
            } catch (e: Exception) {
                if (!DataStore.subscriptionDirectFallback) throw e
                Logs.w("subscription via local proxy failed, retrying direct", e)
                fetch(false)
            }
            val content = Util.getStringBox(response.getContentStringLimited(10L * 1024 * 1024))
            rawText = content
            // isai：空回應/HTML 錯誤頁/壞 JSON 給出可讀的失敗原因。
            subscriptionResponseProblem(content)?.let { throw subscriptionResponseError(it) }
            proxies = parseRaw(content)?.takeIf { it.isNotEmpty() }
                ?: throw subscriptionResponseError(SubscriptionResponseProblem.UNSUPPORTED)

            var userinfo = Util.getStringBox(response.getHeader("Subscription-Userinfo"))
            if (userinfo.isBlank()) {
                findBodyHeader(content, "subscription-userinfo")?.let { userinfo = it }
            }
            subscription.subscriptionUserinfo = userinfo

            // modify the default name (broadened default-name detection, from OwnBox)
            if (isDefaultGroupName(proxyGroup.name)) {
                var remoteName = parseBodyProfileTitle(content)
                if (remoteName.isBlank()) {
                    remoteName = decodeProfileTitle(Util.getStringBox(response.getHeader("Profile-Title")))
                }
                if (remoteName.isBlank()) {
                    remoteName = Util.decodeFilename(Util.getStringBox(response.getHeader("content-disposition")))
                }
                if (remoteName.isNotBlank()) {
                    proxyGroup.name = remoteName
                    Logs.i("RawUpdater: Auto-extracted airport name for group: $remoteName")
                }
            }
        }

        val proxiesMap = LinkedHashMap<String, AbstractBean>()
        for (proxy in proxies) {
            var index = 0
            var name = proxy.displayName()
            while (proxiesMap.containsKey(name)) {
                println("Exists name: $name")
                index++
                name = name.replace(" (${index - 1})", "")
                name = "$name ($index)"
                proxy.name = name
            }
            proxiesMap[proxy.displayName()] = proxy
        }
        proxies = proxiesMap.values.toList()

        if (subscription.forceResolve) forceResolve(proxies, proxyGroup.id)

        val filterMode = subscription.filterMode ?: SubscriptionFilterMode.DISABLED
        val filterRegex = subscription.filterRegex ?: ""
        val filterActive = subscriptionFilterActive(filterMode, filterRegex)
        proxies = applySubscriptionFilter(proxies, filterMode, filterRegex)

        val duplicate = ArrayList<String>()
        val exists = SagerDatabase.proxyDao.getByGroup(proxyGroup.id)
        if (subscription.deduplication) {
            Logs.d("Before deduplication: ${proxies.size}")
            val uniqueProxies = LinkedHashSet<Protocols.Deduplication>()
            val indexOf = HashMap<Protocols.Deduplication, Int>()
            val uniqueNames = HashMap<Protocols.Deduplication, String>()
            for (_proxy in proxies) {
                val proxy = Protocols.Deduplication(_proxy)
                if (!uniqueProxies.add(proxy)) {
                    // O(1) lookup of the first-seen insertion index instead of O(n)
                    // LinkedHashSet.indexOf (which made dedup O(n^2) over the subscription).
                    // The map stores `uniqueProxies.size - 1` at first insertion, which equals
                    // the old indexOf result, so duplicate labels are byte-identical.
                    val index = indexOf.getValue(proxy)
                    if (uniqueNames.containsKey(proxy)) {
                        val name = uniqueNames[proxy]!!.replace(" ($index)", "")
                        if (name.isNotBlank()) {
                            duplicate.add("$name ($index)")
                            uniqueNames[proxy] = ""
                        }
                    }
                    duplicate.add(_proxy.displayName() + " ($index)")
                } else {
                    indexOf[proxy] = uniqueProxies.size - 1
                    uniqueNames[proxy] = _proxy.displayName()
                }
            }
            uniqueProxies.retainAll(uniqueNames.keys)
            proxies = uniqueProxies.toList().map { it.bean }
        }

        if (proxies.isEmpty()) {
            error(app.getString(R.string.no_proxies_found))
        }

        Logs.d("New profiles: ${proxies.size}")

        val nameMap = proxies.associateBy { bean ->
            bean.displayName()
        }

        Logs.d("Unique profiles: ${nameMap.size}")

        val toDelete = ArrayList<ProxyEntity>()
        val toReplace = HashMap<String, ProxyEntity>()
        for (entity in exists) {
            val name = entity.displayName()
            if (nameMap.contains(name) && !toReplace.containsKey(name)) {
                // first existing row claiming this name -> replace target
                toReplace[name] = entity
            } else {
                // name not in the new set, OR a duplicate of an already-claimed
                // name -> delete so the post-transaction count matches proxies.size
                toDelete.add(entity)
            }
        }

        // Circuit breaker (Throne b7c1b911c): when an endpoint that used to serve a full list
        // suddenly returns a heavily truncated one (partial page, server hiccup, geo-blocked
        // response), the "unmatched" rows are not really gone. Deleting them would wipe a
        // working group, so above a minimum size and past the drop ratio we keep every row
        // that the new list does not mention and only add/update what came back.
        val circuitBreak = deletionCircuitBreak(
            existsSize = exists.size,
            fetchedSize = nameMap.size,
            filterActive = filterActive,
        )
        if (circuitBreak) {
            Logs.w(
                "Subscription diff circuit breaker tripped: exists=${exists.size}, " +
                    "fetched=${nameMap.size}, skipping deletion of ${toDelete.size} profiles",
            )
        }
        val keptByCircuitBreak = if (circuitBreak) toDelete.size else 0
        if (circuitBreak) toDelete.clear()

        Logs.d("toDelete profiles: ${toDelete.size}")
        Logs.d("toReplace profiles: ${toReplace.size}")

        val toUpdate = ArrayList<ProxyEntity>()
        val toInsert = ArrayList<ProxyEntity>()
        val added = mutableListOf<String>()
        val updated = mutableMapOf<String, String>()
        val deleted = toDelete.map { it.displayName() }

        var userOrder = 1L
        var changed = toDelete.size
        for ((name, bean) in nameMap.entries) {
            if (toReplace.contains(name)) {
                val entity = toReplace[name]!!
                val reconciliation = reconcileExistingProfile(entity, bean, userOrder)
                if (reconciliation.contentChanged || reconciliation.orderChanged) {
                    toUpdate.add(entity)
                }
                if (reconciliation.contentChanged) {
                    changed++
                    updated[entity.displayName()] = name
                    Logs.d("Updated profile: $name")
                }
                if (reconciliation.orderChanged) {
                    Logs.d("Reordered profile: $name")
                }
                if (!reconciliation.contentChanged && !reconciliation.orderChanged) {
                    Logs.d("Ignored profile: $name")
                }
            } else {
                changed++
                // Accumulate for a single batch insert after the loop (one transaction)
                // instead of one insert per row. userOrder is set here, same as before, so
                // the persisted ordering is unchanged.
                toInsert.add(
                    ProxyEntity(
                        groupId = proxyGroup.id,
                        userOrder = userOrder,
                    ).apply {
                        putBean(bean)
                    },
                )
                added.add(name)
                Logs.d("Inserted profile: $name")
            }
            userOrder++
        }

        var updatedCount = 0
        var deletedCount = 0
        SagerDatabase.instance.runInTransaction {
            if (toInsert.isNotEmpty()) {
                SagerDatabase.proxyDao.insert(toInsert)
            }
            if (toUpdate.isNotEmpty()) {
                updatedCount = SagerDatabase.proxyDao.updateProxy(toUpdate)
            }
            if (toDelete.isNotEmpty()) {
                deletedCount = SagerDatabase.proxyDao.deleteProxy(toDelete)
            }

            val existCount = SagerDatabase.proxyDao.countByGroup(proxyGroup.id).toInt()
            if (existCount != proxies.size + keptByCircuitBreak) {
                val message = "Exist profiles: $existCount, new profiles: ${proxies.size}"
                Logs.e(message)
                error(message)
            }

            subscription.lastUpdated = (System.currentTimeMillis() / 1000).toInt()
            SagerDatabase.groupDao.updateGroup(proxyGroup)
        }

        importClashRouting(proxyGroup, rawText)

        Logs.d("Inserted profiles: ${toInsert.size}")
        Logs.d("Updated profiles: $updatedCount")
        Logs.d("Deleted profiles: $deletedCount")
        finishUpdate(proxyGroup)

        userInterface?.onUpdateSuccess(
            proxyGroup,
            changed,
            added,
            updated,
            deleted,
            duplicate,
            byUser,
        )
    }

    fun findBodyHeader(content: String, name: String): String? = Regex("(?m)^\\s*#$name:\\s*(.+)$", RegexOption.IGNORE_CASE)
        .find(content)?.groupValues?.get(1)?.trim()

    // isai：訂閱回應問題轉可讀錯誤。
    private fun subscriptionResponseError(problem: SubscriptionResponseProblem): SubscriptionResponseException {
        val resource = when (problem) {
            SubscriptionResponseProblem.EMPTY -> R.string.subscription_response_empty
            SubscriptionResponseProblem.HTML -> R.string.subscription_response_html
            SubscriptionResponseProblem.JSON_ERROR -> R.string.subscription_response_json_error
            SubscriptionResponseProblem.UNSUPPORTED -> R.string.subscription_response_unsupported
        }
        return SubscriptionResponseException(problem, app.getString(resource))
    }

    fun parseBodyProfileTitle(content: String): String = decodeProfileTitle(findBodyHeader(content, "profile-title") ?: "")

    fun decodeProfileTitle(raw: String): String {
        var title = raw.trim()
        if (title.startsWith("base64:")) {
            title = runCatching {
                title.removePrefix("base64:").trim().decodeBase64UrlSafe()
            }.getOrDefault("").trim()
        }
        return title
    }

    /**
     * Whether the group name still looks like a untouched default (never renamed by the user).
     * Broadened from OwnBox: covers stock NB4A subscription/group placeholders across the
     * shipped locales plus numbered variants, so auto-rename can safely take over.
     */
    fun isDefaultGroupName(name: String?): Boolean {
        val currentName = name.orEmpty().trim()
        if (currentName.isEmpty()) return true
        val defaultKeywords = listOf(
            "My group",
            "我的分组",
            "Group",
            "分组",
            "Subscription",
            "订阅",
            "Default",
            "默认",
            "Ungrouped",
            "未分组",
        )
        if (defaultKeywords.any { currentName.equals(it, ignoreCase = true) }) return true
        if (currentName.startsWith("Subscription #") ||
            currentName.startsWith("订阅 #") ||
            currentName.startsWith("Group #") ||
            currentName.startsWith("分组 #")
        ) {
            return true
        }
        return false
    }

    /**
     * Best-effort airport name extraction, ported from OwnBox: try the
     * content-disposition filename, the profile-title header, name/title query
     * parameters, the subscription host's second-level domain and finally the
     * common prefix of all node names. Returns null when nothing convincing.
     */
    fun extractAirportName(
        subscriptionLink: String,
        filenameHeader: String? = null,
        profileTitleHeader: String? = null,
        proxies: List<AbstractBean> = emptyList(),
    ): String? {
        // 1. HTTP response headers: content-disposition filename
        if (!filenameHeader.isNullOrBlank()) {
            var extracted: String? = null
            if (filenameHeader.contains("filename*=", ignoreCase = true)) {
                val starPart = filenameHeader.substringAfter("filename*=", "").substringBefore(";").trim()
                val rawEncoded = starPart.substringAfter("''", starPart)
                try {
                    extracted = java.net.URLDecoder.decode(rawEncoded.replace("\"", ""), "UTF-8").trim()
                } catch (_: Throwable) {}
            }
            if (extracted.isNullOrBlank()) {
                extracted = Util.decodeFilename(filenameHeader).trim()
            }
            val cleanName = extracted.replace(
                Regex("\\.(ya?ml|txt|json|conf|sub)$", RegexOption.IGNORE_CASE),
                "",
            ).trim()
            val genericNames =
                setOf("subscription", "clash", "sub", "config", "nodes", "default", "proxies", "subscribe")
            if (cleanName.isNotBlank() && !genericNames.contains(cleanName.lowercase())) {
                return cleanName
            }
        }

        // 1.2 profile-title / x-profile-title
        if (!profileTitleHeader.isNullOrBlank()) {
            var title = profileTitleHeader.trim()
            if (title.startsWith("base64:", ignoreCase = true)) {
                try {
                    val decodedBytes = android.util.Base64.decode(title.substring(7), android.util.Base64.DEFAULT)
                    title = String(decodedBytes, Charsets.UTF_8).trim()
                } catch (_: Throwable) {
                }
            } else {
                try {
                    title = java.net.URLDecoder.decode(title, "UTF-8").trim()
                } catch (_: Throwable) {
                }
            }
            if (title.isNotBlank()) {
                return title
            }
        }

        // 2. URL query parameters: name or title
        try {
            val httpUrl = subscriptionLink.toHttpUrlOrNull()
            if (httpUrl != null) {
                val nameParam = httpUrl.queryParameter("name")?.trim()
                if (!nameParam.isNullOrBlank()) return nameParam
                val titleParam = httpUrl.queryParameter("title")?.trim()
                if (!titleParam.isNullOrBlank()) return titleParam
            }
        } catch (_: Throwable) {
        }

        // 3. Second-level domain of the subscription link (filter common CDN/OSS hosts)
        try {
            val httpUrl = subscriptionLink.toHttpUrlOrNull()
            val host = httpUrl?.host?.trim()
            if (!host.isNullOrBlank() && !host.isIpAddress() && host != "localhost") {
                val commonDomains = setOf(
                    "github.com", "raw.githubusercontent.com", "github.io", "gitlab.com", "gitlab.io",
                    "workers.dev", "pages.dev", "cloudflare.com", "cloudfront.net", "fastly.net",
                    "vercel.app", "netlify.app", "render.com", "herokuapp.com", "jsdelivr.net",
                    "aliyuncs.com", "myqcloud.com", "amazonaws.com", "azure.com", "google.com",
                )
                val isCommon = commonDomains.any {
                    host.equals(
                        it,
                        ignoreCase = true,
                    ) || host.endsWith(".$it", ignoreCase = true)
                }
                if (!isCommon) {
                    val parts = host.split(".")
                    if (parts.size >= 2) {
                        val candidate = if (parts.size >= 3) parts[parts.size - 2] else parts[0]
                        val genericNames =
                            setOf("sub", "subscribe", "subscription", "api", "node", "link", "app", "v2", "clash")
                        if (!genericNames.contains(candidate.lowercase()) && candidate.length >= 2) {
                            return candidate
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }

        // 4. Common bracket prefix of all node names, e.g. [Airport] or 【Airport】
        if (proxies.isNotEmpty()) {
            val names = proxies.map { it.displayName().trim() }.filter { it.isNotBlank() }
            if (names.isNotEmpty()) {
                val bracketPattern = Regex("^\\[([^\\]]+)\\]|^【([^】]+)】|^\\(([^\\)]+)\\)")
                val firstMatch = bracketPattern.find(names.first())
                if (firstMatch != null) {
                    val tag = (firstMatch.groups[1] ?: firstMatch.groups[2] ?: firstMatch.groups[3])?.value?.trim()
                    if (!tag.isNullOrBlank() && names.all {
                            it.startsWith("[$tag]") || it.startsWith("【$tag】") || it.startsWith("($tag)")
                        }
                    ) {
                        return tag
                    }
                }

                val first = names.first()
                for (sep in listOf(" - ", " | ", "-", "|", "_")) {
                    if (first.contains(sep)) {
                        val candidatePrefix = first.substringBefore(sep).trim()
                        if (candidatePrefix.length in 2..20 && names.all { it.startsWith(candidatePrefix) }) {
                            return candidatePrefix
                        }
                    }
                }
            }
        }

        return null
    }

    // Best-effort import of mihomo/clash-meta `proxy-groups` + `rules` as native routing
    // rules; see ClashRoutingParser's kdoc for exactly what is and isn't translated.
    // Rows are tagged with a per-group name prefix and replaced on each refresh.
    // Failures here must never fail the subscription update itself.
    private fun importClashRouting(proxyGroup: ProxyGroup, rawText: String?) {
        if (rawText == null) return
        val namePrefix = "[Mihomo ${proxyGroup.id}]"
        try {
            val yaml = parseClashYaml(rawText) ?: return
            if (yaml["rules"] !is List<*>) return // not a mihomo-style profile, nothing to import
            val result = ClashRoutingParser.parse(yaml, proxyGroup.id, namePrefix)
            SagerDatabase.rulesDao.deleteByNamePrefix(namePrefix)
            if (result.rules.isNotEmpty()) {
                SagerDatabase.rulesDao.insert(result.rules)
            }
        } catch (e: Exception) {
            Logs.w("importClashRouting failed", e)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseClashYaml(text: String): Map<String, Any?>? {
        val loaderOptions = LoaderOptions().apply {
            codePointLimit = 100 * 1024 * 1024
        }
        return Yaml(SafeConstructor(loaderOptions)).load<Any?>(text) as? Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun looksLikeOpenVPN(text: String): Boolean {
        val lines = text.lineSequence().map(String::trim)
        val hasRemote = lines.any { it.startsWith("remote ") || it.startsWith("server ") }
        return hasRemote && (
            text.contains("<ca>") || text.contains("<tls-auth>") ||
                text.contains("<tls-crypt>") || text.contains("<static-key>")
            )
    }

    suspend fun parseRaw(text: String, fileName: String = "", rawDepth: Int = 0): List<AbstractBean>? {
        // isai：超大訂閱直接拒絕，避免解析階段吃光記憶體。
        require(text.length <= MAX_SUBSCRIPTION_BYTES) { "Subscription is too large" }

        val proxies = mutableListOf<AbstractBean>()

        // `.ovpn` 檔案匯入：核心把 OpenVPN 做成 endpoint，一個檔案就是一個剖面，
        // 所以走獨立分支、不進下面的格式探測。
        if (fileName.endsWith(".ovpn", ignoreCase = true) || looksLikeOpenVPN(text)) {
            val result = parseOpenVPNConfig(text)
            if (fileName.isNotBlank()) {
                result.bean.name = fileName.substringBeforeLast('.')
            }
            return listOf(result.bean)
        }

        try {
            val amneziaProfiles = if (AmneziaWireGuardImporter.isAmneziaVpn(text)) {
                AmneziaWireGuardImporter.parseVpn(text)
            } else {
                AmneziaWireGuardImporter.tryParseUnprefixedVpn(text)
            }
            if (amneziaProfiles != null) {
                return amneziaProfiles.map { bean ->
                    if (bean.isAmneziaWG) bean.toAmneziaWGBean() else bean
                }
            }
        } catch (e: AmneziaWireGuardImporter.ImportException) {
            val message = when (e.reason) {
                AmneziaWireGuardImporter.ErrorReason.INVALID_CONTAINER ->
                    app.getString(R.string.invalid_amnezia_config)

                AmneziaWireGuardImporter.ErrorReason.NO_AWG_PROFILES ->
                    app.getString(R.string.no_amnezia_awg_profiles)
            }
            throw IllegalArgumentException(message, e)
        }

        if (text.contains("proxies:")) {
            // clash & meta

            try {
                // Parse untrusted subscription YAML safely.
                // SafeConstructor only produces standard types (Map/List/String/
                // Number/Boolean/null) and rejects custom/global tags such as
                // !!javax..., preventing arbitrary class instantiation
                // (CVE-2022-1471 style gadget chains). A code-point limit bounds
                // input size to mitigate decompression/billion-laughs style DoS.
                // Note: load() is used instead of loadAs(..., Map::class.java)
                // because SafeConstructor cannot construct an explicit root type
                // tag; a YAML mapping is returned as a LinkedHashMap natively.
                val loaderOptions = LoaderOptions().apply {
                    codePointLimit = 10 * 1024 * 1024 // 10 MiB
                    // SnakeYAML 2.x defaults maxAliasesForCollections to 50 as a
                    // billion-laughs guard. Legitimate large Clash/Mihomo configs
                    // reuse anchors heavily and exceed 50 (issue #1042). Raise to a
                    // finite cap (not Int.MAX_VALUE). 200 covers known real-world
                    // configs while keeping alias-expansion amplification bounded
                    // (codePointLimit bounds input size, not the expanded object graph).
                    maxAliasesForCollections = 200
                }
                // In SnakeYAML 2.x, Yaml(BaseConstructor) adopts the constructor's
                // LoaderOptions (getLoadingConfig()), so codePointLimit set above is
                // enforced during parsing (verified: input over the limit throws).
                val yaml = Yaml(SafeConstructor(loaderOptions)).load<Any?>(text) as? Map<String, Any?>
                    ?: error(app.getString(R.string.no_proxies_found_in_file))

                val globalClientFingerprint = yaml["global-client-fingerprint"]?.toString() ?: ""

                // The dispatch below has no fall-through: a protocol we do not implement used to
                // vanish with zero trace, so a subscription looked complete while nodes were
                // missing. Count every drop and report it once at the end.
                val skippedTypes = LinkedHashMap<String, Int>()

                for (rawProxy in (
                    yaml["proxies"] as? List<*> ?: error(
                        app.getString(R.string.no_proxies_found_in_file),
                    )
                    )) {
                    // Note: YAML numbers parsed as "Long"

                    // Per-entry resilience: a single malformed node (type-confused field,
                    // missing required key, or a non-mapping list item) must be skipped, not
                    // abort the whole subscription. The list is iterated as List<*> and each
                    // item is cast inside the per-entry guard; the required `type` is resolved
                    // safely; any remaining unchecked cast inside a branch is contained by the
                    // per-proxy try/catch, so the bad node is skipped and the rest still import.
                    val proxy = rawProxy as? Map<String, Any?> ?: run {
                        Logs.w(
                            "skipping malformed Clash node: expected mapping, got ${rawProxy?.javaClass?.simpleName}",
                        )
                        continue
                    }
                    val type = proxy["type"]?.toString() ?: continue
                    try {
                        when (type) {
                            "socks5" -> {
                                proxies.add(
                                    SOCKSBean().apply {
                                        serverAddress = proxy["server"] as String
                                        serverPort = proxy["port"].toString().toInt()
                                        username = proxy["username"]?.toString()
                                        password = proxy["password"]?.toString()
                                        name = proxy["name"]?.toString()
                                    },
                                )
                            }

                            "http" -> {
                                proxies.add(
                                    HttpBean().apply {
                                        serverAddress = proxy["server"] as String
                                        serverPort = proxy["port"].toString().toInt()
                                        username = proxy["username"]?.toString()
                                        password = proxy["password"]?.toString()
                                        setTLS(proxy["tls"]?.toString() == "true")
                                        sni = proxy["sni"]?.toString()
                                        name = proxy["name"]?.toString()
                                        allowInsecure = proxy["skip-cert-verify"]?.toString() == "true"
                                    },
                                )
                            }

                            "ss" -> {
                                val ssPlugin = mutableListOf<String>()
                                if (proxy.contains("plugin")) {
                                    val opts = proxy["plugin-opts"] as Map<String, Any?>
                                    when (proxy["plugin"]) {
                                        "obfs" -> {
                                            ssPlugin.apply {
                                                add("obfs-local")
                                                add("obfs=" + (opts["mode"]?.toString() ?: ""))
                                                add("obfs-host=" + (opts["host"]?.toString() ?: ""))
                                            }
                                        }

                                        "v2ray-plugin" -> {
                                            ssPlugin.apply {
                                                add("v2ray-plugin")
                                                add("mode=" + (opts["mode"]?.toString() ?: ""))
                                                if (opts["tls"]?.toString() == "true") add("tls")
                                                add("host=" + (opts["host"]?.toString() ?: ""))
                                                add("path=" + (opts["path"]?.toString() ?: ""))
                                                val muxOpt = opts["mux"]
                                                val muxInt = muxOpt?.toString()?.trim()?.toIntOrNull()
                                                when {
                                                    muxOpt == null -> {}
                                                    muxOpt == true -> add("mux=8")
                                                    muxOpt == false -> add("mux=0")
                                                    muxInt != null -> add("mux=$muxInt")
                                                }
                                            }
                                        }
                                    }
                                }
                                proxies.add(
                                    ShadowsocksBean().apply {
                                        serverAddress = proxy["server"] as String
                                        serverPort = proxy["port"].toString().toInt()
                                        password = proxy["password"]?.toString()
                                        method = clashCipher(proxy["cipher"] as String)
                                        plugin = ssPlugin.joinToString(";")
                                        name = proxy["name"]?.toString()
                                    },
                                )
                            }

                            "ssr" -> {
                                proxies.add(
                                    ShadowsocksRBean().apply {
                                        for (opt in proxy) {
                                            if (opt.value == null) continue
                                            when (opt.key) {
                                                "name" -> name = opt.value.toString()
                                                "server" -> serverAddress = opt.value as String
                                                "port" -> serverPort = opt.value.toString().toInt()
                                                "cipher" -> method = clashCipher(opt.value as String)
                                                "password" -> password = opt.value.toString()
                                                "obfs" -> obfs = opt.value as String
                                                "protocol" -> protocol = opt.value as String
                                                "obfs-param" -> obfsParam = opt.value.toString()
                                                "protocol-param" -> protocolParam = opt.value.toString()
                                            }
                                        }
                                    },
                                )
                            }

                            "vmess", "vless", "trojan" -> {
                                val bean = when (type) {
                                    "vmess" -> VMessBean()

                                    "vless" -> VMessBean().apply {
                                        alterId = -1 // make it VLESS
                                        packetEncoding = 2 // clash meta default XUDP
                                    }

                                    "trojan" -> TrojanBean().apply {
                                        security = "tls"
                                    }

                                    else -> error("impossible")
                                }

                                bean.serverAddress = proxy["server"]?.toString() ?: continue
                                bean.serverPort = proxy["port"]?.toString()?.toIntOrNull() ?: continue

                                for (opt in proxy) {
                                    when (opt.key) {
                                        "name" -> bean.name = opt.value?.toString()

                                        "password" -> if (bean is TrojanBean) {
                                            bean.password =
                                                opt.value?.toString()
                                        }

                                        "uuid" -> if (bean is VMessBean) {
                                            bean.uuid =
                                                opt.value?.toString()
                                        }

                                        "alterId" -> if (bean is VMessBean && !bean.isVLESS) {
                                            bean.alterId =
                                                opt.value?.toString()?.toIntOrNull()
                                        }

                                        "cipher" -> if (bean is VMessBean && !bean.isVLESS) {
                                            bean.encryption =
                                                (opt.value as? String)
                                        }

                                        "flow" -> if (bean is VMessBean && bean.isVLESS) {
                                            (opt.value as? String)?.let {
                                                if (it.contains("xtls-rprx-vision")) {
                                                    bean.encryption = "xtls-rprx-vision"
                                                }
                                            }
                                        }

                                        "encryption" -> if (bean is VMessBean && bean.isVLESS) {
                                            bean.vlessEncryption = opt.value?.toString() ?: ""
                                        }

                                        "packet-encoding" -> if (bean is VMessBean) {
                                            bean.packetEncoding = when ((opt.value as? String)) {
                                                "packetaddr" -> 1
                                                "xudp" -> 2
                                                else -> 0
                                            }
                                        }

                                        "tls" -> if (bean is VMessBean) {
                                            bean.security =
                                                if (opt.value as? Boolean == true) "tls" else ""
                                        }

                                        "servername", "sni" -> bean.sni = opt.value?.toString()

                                        "alpn" ->
                                            bean.alpn =
                                                (opt.value as? List<Any>)?.joinToString("\n")

                                        "skip-cert-verify" ->
                                            bean.allowInsecure =
                                                opt.value as? Boolean == true

                                        "client-fingerprint" ->
                                            bean.utlsFingerprint =
                                                opt.value as String

                                        "reality-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                            for (realityOpt in it) {
                                                bean.security = "tls"

                                                when (realityOpt.key) {
                                                    "public-key" ->
                                                        bean.realityPubKey =
                                                            realityOpt.value?.toString()

                                                    "short-id" ->
                                                        bean.realityShortId =
                                                            realityOpt.value?.toString()
                                                }
                                            }
                                        }

                                        "network" -> {
                                            when (opt.value) {
                                                "h2", "http" -> bean.type = "http"
                                                "ws", "grpc" -> bean.type = opt.value as String
                                                "xhttp" -> if (bean.isVLESS) bean.type = "xhttp"
                                            }
                                        }

                                        "ws-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                            for (wsOpt in it) {
                                                when (wsOpt.key) {
                                                    "headers" -> (wsOpt.value as? Map<Any, Any?>)?.forEach { (key, value) ->
                                                        when (key.toString().lowercase()) {
                                                            "host" -> {
                                                                bean.host = value?.toString()
                                                            }
                                                        }
                                                    }

                                                    "path" -> {
                                                        bean.path = wsOpt.value?.toString()
                                                    }

                                                    "max-early-data" -> {
                                                        bean.wsMaxEarlyData =
                                                            wsOpt.value?.toString()?.toIntOrNull()
                                                    }

                                                    "early-data-header-name" -> {
                                                        bean.earlyDataHeaderName =
                                                            wsOpt.value?.toString()
                                                    }

                                                    "v2ray-http-upgrade" -> {
                                                        if (wsOpt.value as? Boolean == true) {
                                                            bean.type = "httpupgrade"
                                                        }
                                                    }
                                                }
                                            }
                                        }

                                        "h2-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                            for (h2Opt in it) {
                                                when (h2Opt.key) {
                                                    "host" ->
                                                        bean.host =
                                                            (h2Opt.value as? List<Any>)?.joinToString("\n")

                                                    "path" -> bean.path = h2Opt.value?.toString()
                                                }
                                            }
                                        }

                                        "http-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                            for (httpOpt in it) {
                                                when (httpOpt.key) {
                                                    "path" ->
                                                        bean.path =
                                                            (httpOpt.value as? List<Any>)?.joinToString("\n")

                                                    "headers" -> {
                                                        (httpOpt.value as? Map<Any, List<Any>>)?.forEach { (key, value) ->
                                                            when (key.toString().lowercase()) {
                                                                "host" -> {
                                                                    bean.host = value.joinToString("\n")
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }

                                        "grpc-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                            for (grpcOpt in it) {
                                                when (grpcOpt.key) {
                                                    "grpc-service-name" ->
                                                        bean.path =
                                                            grpcOpt.value?.toString()
                                                }
                                            }
                                        }

                                        "xhttp-opts" -> if (bean.isVLESS && bean.type == "xhttp") {
                                            (opt.value as? Map<String, Any?>)?.also { xhttpOpts ->
                                                xhttpOpts["host"]?.toString()?.let {
                                                    bean.host = it
                                                }
                                                xhttpOpts["path"]?.toString()?.let {
                                                    bean.path = it
                                                }
                                                xhttpOpts["mode"]?.toString()?.let {
                                                    bean.xhttpMode = normalizeXhttpMode(it)
                                                }

                                                // The full mihomo xhttp-opts mapping (padding, headers, xmux and the
                                                // download-settings / alt-downloader block) lives in XhttpExtraConverter.
                                                val extra = XhttpExtraConverter.clashToSingBox(xhttpOpts)
                                                if (extra.isNotBlank()) {
                                                    bean.xhttpExtra = extra
                                                }
                                            }
                                        }

                                        "smux" -> (opt.value as? Map<String, Any?>)?.also {
                                            for (smuxOpt in it) {
                                                when (smuxOpt.key) {
                                                    "enabled" ->
                                                        bean.enableMux =
                                                            smuxOpt.value.toString() == "true"

                                                    "max-streams" ->
                                                        bean.muxConcurrency =
                                                            smuxOpt.value.toString().toInt()

                                                    "padding" ->
                                                        bean.muxPadding =
                                                            smuxOpt.value.toString() == "true"
                                                }
                                            }
                                        }

                                        "ech-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                            for (echOpt in it) {
                                                when (echOpt.key) {
                                                    "enable" ->
                                                        bean.enableECH =
                                                            echOpt.value.toString() == "true"

                                                    "config" ->
                                                        bean.echConfig =
                                                            echOpt.value?.toString()
                                                }
                                            }
                                        }
                                    }
                                }
                                proxies.add(bean)
                            }

                            "anytls" -> {
                                val bean = AnyTLSBean()
                                for (opt in proxy) {
                                    if (opt.value == null) continue
                                    when (opt.key.replace("_", "-")) {
                                        "name" -> bean.name = opt.value.toString()

                                        "server" -> bean.serverAddress = opt.value as String

                                        "port" -> bean.serverPort = opt.value.toString().toInt()

                                        "password" -> bean.password = opt.value.toString()

                                        "client-fingerprint" ->
                                            bean.utlsFingerprint =
                                                opt.value as String

                                        "sni" -> bean.sni = opt.value.toString()

                                        "client-certificate", "client-certificate-path" ->
                                            bean.clientCertificate =
                                                (opt.value as? List<*>)?.joinToString("\n") { it?.toString().orEmpty() }
                                                    ?: opt.value.toString()

                                        "client-key", "client-key-path" ->
                                            bean.clientKey =
                                                (opt.value as? List<*>)?.joinToString("\n") { it?.toString().orEmpty() }
                                                    ?: opt.value.toString()

                                        "skip-cert-verify" ->
                                            bean.allowInsecure =
                                                opt.value.toString() == "true"

                                        "alpn" -> {
                                            val alpn = (opt.value as? (List<String>))
                                            bean.alpn = alpn?.joinToString("\n")
                                        }

                                        "reality-pub-key", "public-key" ->
                                            bean.realityPubKey =
                                                opt.value.toString()

                                        "reality-short-id", "short-id" ->
                                            bean.realityShortId =
                                                opt.value.toString()
                                    }
                                }
                                proxies.add(bean)
                            }

                            "juicity" -> {
                                val bean = JuicityBean()
                                for (opt in proxy) {
                                    if (opt.value == null) continue
                                    when (opt.key.replace("_", "-")) {
                                        "name" -> bean.name = opt.value.toString()

                                        "server" -> bean.serverAddress = opt.value as String

                                        "port" -> bean.serverPort = opt.value.toString().toIntOrNull() ?: 0

                                        "uuid" -> bean.uuid = opt.value.toString()

                                        "password" -> bean.password = opt.value.toString()

                                        "sni" -> bean.sni = opt.value.toString()

                                        // mihomo spells juicity's TLS bypass as allow-insecure, not
                                        // skip-cert-verify like every other type here; accepting only
                                        // the latter would silently re-enable certificate validation.
                                        "allow-insecure", "skip-cert-verify" ->
                                            bean.allowInsecure =
                                                opt.value.toString() == "true"

                                        "pinned-certchain-sha256", "pinned_chain_sha256" ->
                                            bean.pinnedCertchainSha256 =
                                                opt.value.toString()
                                    }
                                }
                                proxies.add(bean)
                            }

                            "wireguard" -> {
                                val peerList = proxy["peers"] as? List<Map<String, Any?>>
                                // mihomo 把介面層欄位（ip / private-key / mtu）放在 proxy 層、
                                // peer 專屬欄位放進 peers[] 的每一筆；peer 層覆蓋同名鍵。
                                val configToUse = proxy + (peerList?.firstOrNull().orEmpty())

                                val bean = WireGuardBean().apply {
                                    name = proxy["name"].toString()

                                    for ((key, value) in configToUse) {
                                        when (key.replace("_", "-")) {
                                            "server" -> serverAddress = value.toString()

                                            "port" -> serverPort = value.toString().toIntOrNull() ?: 0

                                            "mtu" -> mtu = value.toString().toIntOrNull() ?: 0

                                            "allowed-ips" -> peerAllowedIps = value.clashList()

                                            "ip" -> {
                                                val ipValue = value.toString()
                                                localAddress = if (!ipValue.contains("/")) {
                                                    "$ipValue/32"
                                                } else {
                                                    ipValue
                                                }
                                            }

                                            "ipv6" -> {
                                                val ipv6Value = value.toString()
                                                val processedIPv6Value = if (!ipv6Value.contains("/")) {
                                                    "$ipv6Value/128"
                                                } else {
                                                    ipv6Value
                                                }
                                                if (localAddress.isNullOrEmpty()) {
                                                    localAddress = processedIPv6Value
                                                } else {
                                                    localAddress += "\n$processedIPv6Value"
                                                }
                                            }

                                            "private-key" -> privateKey = value.toString()

                                            "public-key" -> peerPublicKey = value.toString()

                                            "pre-shared-key", "preshared-key" -> peerPreSharedKey = value.toString()

                                            "reserved" -> {
                                                val reservedValue = value
                                                when (reservedValue) {
                                                    is List<*> -> {
                                                        if (reservedValue.size == 1) {
                                                            reserved = reservedValue[0].toString().replace(
                                                                "[\\[\\] ]".toRegex(),
                                                                "",
                                                            )
                                                        } else {
                                                            reserved = reservedValue.joinToString(
                                                                "\n",
                                                            ) { it.toString() }
                                                        }
                                                    }

                                                    else -> {
                                                        reserved = reservedValue.toString().replace(
                                                            "[\\[\\] ]".toRegex(),
                                                            "",
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                // peers 列表第二筆起不能丟：只取 firstOrNull 會讓後面那些目的段
                                // 在訂閱更新時靜默消失。
                                bean.extraPeers = formatWireGuardPeerBlocks(
                                    peerList.orEmpty().drop(1).mapNotNull(::clashWireGuardPeerSpec),
                                )
                                proxies.add(bean)
                            }

                            "hysteria" -> {
                                val bean = HysteriaBean()
                                bean.protocolVersion = 1
                                var hopPorts = ""
                                for (opt in proxy) {
                                    if (opt.value == null) continue
                                    when (opt.key.replace("_", "-")) {
                                        "name" -> bean.name = opt.value.toString()

                                        "server" -> bean.serverAddress = opt.value as String

                                        "port" -> bean.serverPorts = opt.value.toString()

                                        "ports" -> hopPorts = opt.value.toString()

                                        "obfs" -> bean.obfuscation = opt.value.toString()

                                        "auth-str" -> {
                                            bean.authPayloadType = HysteriaBean.TYPE_STRING
                                            bean.authPayload = opt.value.toString()
                                        }

                                        "sni" -> bean.sni = opt.value.toString()

                                        "skip-cert-verify" ->
                                            bean.allowInsecure =
                                                opt.value.toString() == "true"

                                        "up" ->
                                            bean.uploadMbps =
                                                opt.value.toString().substringBefore(" ").toIntOrNull()
                                                    ?: 100

                                        "down" ->
                                            bean.downloadMbps =
                                                opt.value.toString().substringBefore(" ").toIntOrNull()
                                                    ?: 100

                                        "recv-window-conn" ->
                                            bean.connectionReceiveWindow =
                                                opt.value.toString().toIntOrNull() ?: 0

                                        "recv-window" ->
                                            bean.streamReceiveWindow =
                                                opt.value.toString().toIntOrNull() ?: 0

                                        "disable-mtu-discovery" ->
                                            bean.disableMtuDiscovery =
                                                opt.value.toString() == "true" || opt.value.toString() == "1"

                                        "alpn" -> {
                                            val alpn = (opt.value as? (List<String>))
                                            bean.alpn = alpn?.joinToString("\n") ?: "h3"
                                        }
                                    }
                                }
                                if (hopPorts.isNotBlank()) {
                                    bean.serverPorts = hopPorts
                                }
                                proxies.add(bean)
                            }

                            "hysteria2" -> {
                                val bean = HysteriaBean()
                                bean.protocolVersion = 2
                                var hopPorts = ""
                                for (opt in proxy) {
                                    if (opt.value == null) continue
                                    when (opt.key.replace("_", "-")) {
                                        "name" -> bean.name = opt.value.toString()

                                        "server" -> bean.serverAddress = opt.value as String

                                        "port" -> bean.serverPorts = opt.value.toString()

                                        "ports" -> hopPorts = opt.value.toString()

                                        "obfs-password" -> bean.obfuscation = opt.value.toString()

                                        "password" -> bean.authPayload = opt.value.toString()

                                        "sni" -> bean.sni = opt.value.toString()

                                        "skip-cert-verify" ->
                                            bean.allowInsecure =
                                                opt.value.toString() == "true"

                                        "udp-fragment" ->
                                            bean.udpFragment =
                                                opt.value?.toString()?.toTriStateBoolean()

                                        "up" ->
                                            bean.uploadMbps =
                                                opt.value.toString().substringBefore(" ").toIntOrNull() ?: 0

                                        "down" ->
                                            bean.downloadMbps =
                                                opt.value.toString().substringBefore(" ").toIntOrNull() ?: 0
                                    }
                                }
                                if (hopPorts.isNotBlank()) {
                                    bean.serverPorts = hopPorts
                                }
                                proxies.add(bean)
                            }

                            "tuic" -> {
                                val bean = TuicBean()
                                var ip = ""
                                for (opt in proxy) {
                                    if (opt.value == null) continue
                                    when (opt.key.replace("_", "-")) {
                                        "name" -> bean.name = opt.value.toString()

                                        "server" -> bean.serverAddress = opt.value.toString()

                                        "ip" -> ip = opt.value.toString()

                                        "port" -> bean.serverPort = opt.value.toString().toInt()

                                        "token" -> {
                                            bean.protocolVersion = 4
                                            bean.token = opt.value.toString()
                                        }

                                        "uuid" -> bean.uuid = opt.value.toString()

                                        "password" -> bean.token = opt.value.toString()

                                        "skip-cert-verify" ->
                                            bean.allowInsecure =
                                                opt.value.toString() == "true"

                                        "disable-sni" ->
                                            bean.disableSNI =
                                                opt.value.toString() == "true"

                                        "udp-fragment" ->
                                            bean.udpFragment =
                                                opt.value?.toString()?.toTriStateBoolean()

                                        "reduce-rtt" ->
                                            bean.reduceRTT =
                                                opt.value.toString() == "true"

                                        "sni" -> bean.sni = opt.value.toString()

                                        "alpn" -> {
                                            val alpn = (opt.value as? (List<String>))
                                            bean.alpn = alpn?.joinToString("\n")
                                        }

                                        "congestion-controller" ->
                                            bean.congestionController =
                                                opt.value.toString()

                                        "udp-relay-mode" -> bean.udpRelayMode = opt.value.toString()
                                    }
                                }
                                if (ip.isNotBlank()) {
                                    bean.serverAddress = ip
                                    if (bean.sni.isNullOrBlank() && !bean.serverAddress.isNullOrBlank() && !bean.serverAddress.isIpAddress()) {
                                        bean.sni = bean.serverAddress
                                    }
                                }
                                proxies.add(bean)
                            }

                            "snell" -> {
                                val bean = parseClashSnell(proxy)
                                proxies.add(bean)
                            }

                            else -> skippedTypes[type] = (skippedTypes[type] ?: 0) + 1
                        }
                    } catch (e: Exception) {
                        // Malformed node (e.g. a type-confused field): skip it and keep the
                        // rest of the subscription instead of failing the whole update.
                        Logs.w("skipping malformed Clash node: ${e.readableMessage}", e)
                    }
                }

                if (skippedTypes.isNotEmpty()) {
                    val skipped = skippedTypes.values.sum()
                    val detail = skippedTypes.entries.joinToString(", ") { "${it.key}×${it.value}" }
                    Logs.w("Clash import: skipped $skipped unsupported node(s): $detail")
                }

                // Fix ent
                proxies.forEach {
                    it.initializeDefaultValues()
                    if (it is StandardV2RayBean) {
                        // 1. SNI
                        if (it.isTLS() && it.sni.isNullOrBlank() && !it.host.isNullOrBlank() && !it.host.isIpAddress()) {
                            it.sni = it.host
                        }
                        // 2. globalClientFingerprint
                        if (!it.realityPubKey.isNullOrBlank() && it.utlsFingerprint.isNullOrBlank()) {
                            it.utlsFingerprint = globalClientFingerprint
                            if (it.utlsFingerprint.isNullOrBlank()) it.utlsFingerprint = "chrome"
                        }
                    }
                }
                return proxies
            } catch (e: YAMLException) {
                Logs.w(e)
            } catch (e: Exception) {
                // Defensive: a type-confused field could still produce a
                // ClassCastException/NumberFormatException outside the per-entry guards
                // above. Keep whatever was parsed rather than discarding it and falling
                // through to the JSON/base64/plain-text branches.
                Logs.w(e)
                if (proxies.isNotEmpty()) return proxies
            }
        } else if (text.contains("[Interface]")) {
            try {
                proxies.addAll(
                    parseWireGuardConf(text).onEach {
                        if (fileName.isNotBlank()) {
                            it.name = if (fileName.endsWith(".conf", ignoreCase = true)) {
                                fileName.dropLast(".conf".length)
                            } else {
                                fileName
                            }
                        }
                    },
                )
                return proxies
            } catch (e: Exception) {
                Logs.w(e)
            }
        }

        try {
            val json = JSONTokener(text).nextValue()
            return parseJSON(json)
        } catch (ignored: Exception) {
        }

        try {
            val decoded = text.linesNoComments().joinToString("\n").decodeBase64UrlSafe()
            val links = parseProxies(decoded, subscription = true)
            if (links.isNotEmpty()) return links
            // 有些面板會把整份 Clash/YAML 訂閱再 base64 一次：解開後不是連結清單，
            // 必須讓它再走一次 parseRaw 才認得。深度上限防止自我循環。
            if (rawDepth < 2) {
                parseRaw(decoded, fileName, rawDepth + 1)?.takeIf { it.isNotEmpty() }?.let { return it }
            }
            error("Not found")
        } catch (e: Exception) {
            Logs.w(e)
        }

        try {
            return parseProxies(text, subscription = true).takeIf { it.isNotEmpty() } ?: error("Not found")
        } catch (e: SubscriptionFoundException) {
            throw e
        } catch (ignored: Exception) {
        }

        return null
    }

    fun clashCipher(cipher: String): String = when (cipher) {
        "dummy" -> "none"
        else -> cipher
    }

    /**
     * A WireGuard `.conf`, or an AmneziaWG one when the `[Interface]` section carries obfuscation
     * keys. With a single peer, a `# comment` line directly above `[Peer]` names the profile, as in
     * 3x-ui's AmneziaWG exports.
     */
    fun parseWireGuardConf(conf: String): List<AbstractBean> {
        val beans = if (isAmneziaWGConf(conf)) parseAmneziaWG(conf) else parseWireGuard(conf)
        val remark = conf.lines().zipWithNext().singleOrNull { (_, section) -> section.trim() == "[Peer]" }
            ?.first?.takeIf { it.trimStart().startsWith("#") }?.trimStart('#', ' ')?.trim()
        if (!remark.isNullOrEmpty()) beans.singleOrNull()?.name = remark
        return beans
    }

    fun parseWireGuard(conf: String): List<WireGuardBean> = AmneziaWireGuardImporter.parseWireGuard(conf)

    /** clash YAML 的 `peers:` 列表第二筆起也要留得下來。 */
    private fun clashWireGuardPeerSpec(entry: Map<String, Any?>): WireGuardPeerSpec? {
        val fields = entry.mapKeys { (key, _) -> key.replace('_', '-').lowercase() }
        val endpoint = fields["endpoint"].clashText()
        val host = (fields["server"].clashText() ?: endpoint?.substringBeforeLast(':'))
            ?.removeSurrounding("[", "]")
            ?.takeIf(String::isNotEmpty) ?: return null
        val port = (
            fields["port"].clashText()?.toIntOrNull()
                ?: endpoint?.substringAfterLast(':')?.toIntOrNull()
            )
            ?.takeIf { it in 1..65535 } ?: return null
        val publicKey = fields["public-key"].clashText() ?: return null
        return WireGuardPeerSpec(
            host = host,
            port = port,
            publicKey = publicKey,
            preSharedKey = (fields["pre-shared-key"] ?: fields["presharedkey"]).clashText().orEmpty(),
            allowedIPs = (fields["allowed-ips"] ?: fields["allowedips"]).clashList(),
            keepalive = (fields["persistent-keepalive"] ?: fields["persistent-keepalive-interval"])
                .clashText()?.toIntOrNull() ?: 0,
            reserved = fields["reserved"].clashList(),
        )
    }

    private fun Any?.clashText(): String? = when (this) {
        is String -> trim().takeIf(String::isNotEmpty)
        is Number -> toString()
        is Boolean -> toString()
        else -> null
    }

    private fun Any?.clashList(): String = when (this) {
        is List<*> -> joinToString(", ") { element -> element.toString().trim() }
        else -> clashText().orEmpty()
    }

    // AmneziaWG configs are WireGuard configs that also carry obfuscation keys in
    // the [Interface] section (Jc/Jmin/Jmax, S1-S4, H1-H4, I1-I5).
    private fun isAmneziaWGConf(conf: String): Boolean {
        return try {
            val iface = IniConfig.parse(conf)["Interface"] ?: return false
            listOf(
                "Jc", "Jmin", "Jmax",
                "S1", "S2", "S3", "S4",
                "H1", "H2", "H3", "H4",
                "I1", "I2", "I3", "I4", "I5",
            ).any { !iface[it].isNullOrBlank() }
        } catch (e: Exception) {
            false
        }
    }

    // 交由匯入器解析後再轉型：它本來是第二套實作，會漏掉 AllowedIPs、多 peer 的
    // 分流合併、IPv6 方括號與本地位址補前綴，留著只會跟匯入路徑越走越不一致。
    fun parseAmneziaWG(conf: String): List<AmneziaWGBean> = AmneziaWireGuardImporter.parseWireGuard(conf).map { it.toAmneziaWGBean() }

    fun parseJSON(json: Any): List<AbstractBean> {
        val proxies = ArrayList<AbstractBean>()

        if (json is JSONObject) {
            when {
                json.has("server") && (json.has("up") || json.has("up_mbps")) -> {
                    return listOf(json.parseHysteria1Json())
                }

                // HY2 client config: server + a string auth. Distinguished from HY1 by the
                // absence of HY1's up/up_mbps (tls/obfs/bandwidth are optional in HY2).
                json.has("server") && json.getStr("auth") != null &&
                    !json.has("up") && !json.has("up_mbps") -> {
                    return listOf(json.parseHysteria2Json())
                }

                json.has("method") && json.has("obfs") && json.has("protocol") -> {
                    return listOf(json.parseShadowsocksR())
                }

                json.has("method") -> {
                    return listOf(json.parseShadowsocks())
                }

                json.has("remote_addr") -> {
                    return listOf(json.parseTrojanGo())
                }

                json.has("outbounds") || json.has("endpoints") -> {
                    val endpointBeans = json.optJSONArray("endpoints")
                        ?.filterIsInstance<JSONObject>()
                        ?.mapNotNull { runCatching { parseSingBoxEndpoint(it) }.getOrNull() }
                        .orEmpty()
                    val outboundBeans = json.optJSONArray("outbounds")
                        ?.filterIsInstance<JSONObject>()
                        .orEmpty()
                    return endpointBeans + outboundBeans
                        .filterIsInstance<JSONObject>()
                        .mapNotNull {
                            val ty = it.getStr("type")
                            if (ty == null || ty == "" ||
                                ty == "dns" || ty == "block" || ty == "direct" || ty == "selector" || ty == "urltest"
                            ) {
                                null
                            } else {
                                it
                            }
                        }.map {
                            // 优先将 sing-box outbound 还原为原生协议 Bean，
                            // 不支持的类型或解析失败时回退为自定义 JSON
                            runCatching { parseSingBoxOutbound(it) }.getOrNull()
                                ?: ConfigBean().apply {
                                    applyDefaultValues()
                                    type = 1
                                    config = it.toStringPretty()
                                    name = it.getStr("tag")
                                }
                        }
                }

                json.has("server") && json.has("server_port") -> {
                    return listOf(
                        ConfigBean().applyDefaultValues().apply {
                            type = 1
                            config = json.toStringPretty()
                        },
                    )
                }
            }
        } else {
            json as JSONArray
            json.forEach { _, it ->
                if (isJsonObjectValid(it)) {
                    proxies.addAll(parseJSON(it))
                }
            }
        }

        proxies.forEach { it.initializeDefaultValues() }
        return proxies
    }
}

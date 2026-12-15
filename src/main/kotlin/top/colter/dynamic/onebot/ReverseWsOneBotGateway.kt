package top.colter.dynamic.onebot

import cn.evole.onebot.client.OneBotClient
import cn.evole.onebot.client.core.Bot
import cn.evole.onebot.client.core.BotConfig
import cn.evole.onebot.client.utils.ConnectionUtils
import cn.evole.onebot.sdk.websocket.WebSocket
import cn.evole.onebot.sdk.websocket.handshake.ClientHandshake
import cn.evole.onebot.sdk.websocket.server.WebSocketServer
import com.google.gson.JsonArray
import top.colter.dynamic.core.data.IncomingMessageReference
import top.colter.dynamic.core.data.TargetAddress
import top.colter.dynamic.core.plugin.QuotedMessageContent
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.colter.dynamic.core.plugin.MessageSinkRouteState
import top.colter.dynamic.core.tools.loggerFor

private val logger = loggerFor<ReverseWsOneBotGateway>()

internal class ReverseWsOneBotGateway(
    private val config: OneBotConfig,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) : OneBotGateway {

    private val activeBots = ConcurrentHashMap<String, Bot>()
    private val activeChannels = ConcurrentHashMap<String, WebSocket>()
    private val activeRemoteAddresses = ConcurrentHashMap<String, InetSocketAddress>()
    private val knownAccounts = ConcurrentHashMap<String, OneBotRuntimeAccount>()
    private val lastHealthCheckAt = ConcurrentHashMap<String, Long>()

    @Volatile
    private var client: OneBotClient? = null

    @Volatile
    private var server: WebSocketServer? = null

    override fun connect(onIncomingMessage: (OneBotIncomingMessage) -> Unit) {
        if (server != null) return

        val runtimeClient = OneBotClient.create(
            BotConfig("ws://${config.host}:${config.port}", config.reverseAccessToken),
            OneBotIncomingListener(onIncomingMessage = onIncomingMessage),
        )
        client = runtimeClient

        server = object : WebSocketServer(InetSocketAddress(config.host, config.port)) {
            override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
                if (!isAuthorized(handshake)) {
                    logger.warn { "拒绝 OneBot 反向连接：remote=${conn.remoteSocketAddress}，原因=鉴权失败" }
                    conn.close(1008, "unauthorized")
                    return
                }

                val accountId = ConnectionUtils.parseSelfId(handshake)
                    .takeIf { it > 0 }
                    ?.toString()
                if (accountId == null) {
                    logger.warn { "拒绝 OneBot 反向连接：remote=${conn.remoteSocketAddress}，原因=无法识别 selfId" }
                    conn.close(1008, "missing_self_id")
                    return
                }

                activeChannels.put(accountId, conn)
                    ?.takeIf { previous -> previous != conn && previous.isOpen }
                    ?.close(1000, "replaced_by_new_reverse_connection")
                activeBots[accountId] = Bot(conn, runtimeClient.actionFactory)
                activeRemoteAddresses[accountId] = conn.remoteSocketAddress
                knownAccounts[accountId] = OneBotRuntimeAccount(
                    accountId = accountId,
                    state = MessageSinkRouteState.READY,
                )
                lastHealthCheckAt.remove(accountId)

                logger.info { "OneBot 反向连接已建立：accountId=$accountId，remote=${conn.remoteSocketAddress}" }
            }

            override fun onMessage(conn: WebSocket, message: String) {
                runCatching {
                    runtimeClient.msgHandler.handle(message)
                }.onFailure {
                    logger.warn(it) { "OneBot 消息解析失败：remote=${conn.remoteSocketAddress}" }
                }
            }

            override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
                val accountId = activeChannels.entries.firstOrNull { it.value == conn }?.key
                if (accountId != null) {
                    activeChannels.remove(accountId, conn)
                    activeBots.remove(accountId)
                    activeRemoteAddresses.remove(accountId)
                    lastHealthCheckAt.remove(accountId)
                    knownAccounts.compute(accountId) { _, previous ->
                        (previous ?: OneBotRuntimeAccount(accountId = accountId)).copy(
                            state = MessageSinkRouteState.UNAVAILABLE,
                        )
                    }
                }
                logger.debug {
                    "OneBot 反向连接已关闭：accountId=${accountId ?: "-"}，code=$code，remote=$remote，reason=$reason"
                }
            }

            override fun onError(conn: WebSocket?, ex: Exception) {
                logger.warn(ex) { "OneBot 连接异常：remote=${conn?.remoteSocketAddress}" }
            }

            override fun onStart() {
                logger.info { "OneBot 反向网关监听中：${config.host}:${config.port}" }
            }
        }.also { it.start() }
    }

    override suspend fun availableAccounts(): List<OneBotRuntimeAccount> {
        return withContext(Dispatchers.IO) {
            knownAccounts.values
                .map { account -> refreshRouteHealthIfDue(account) }
                .sortedBy { it.accountId }
        }
    }

    private fun refreshRouteHealthIfDue(account: OneBotRuntimeAccount): OneBotRuntimeAccount {
        if (!routeHealthCheckDue(account)) {
            return account
        }
        return refreshRouteHealth(account)
    }

    private fun routeHealthCheckDue(account: OneBotRuntimeAccount): Boolean {
        val lastCheckedAt = lastHealthCheckAt[account.accountId] ?: return true
        val interval = when (account.state) {
            MessageSinkRouteState.READY -> ONEBOT_ROUTE_READY_HEALTH_CHECK_INTERVAL_MS
            MessageSinkRouteState.UNAVAILABLE -> ONEBOT_ROUTE_UNAVAILABLE_RETRY_INTERVAL_MS
        }
        return nowMillis() - lastCheckedAt >= interval
    }

    private fun refreshRouteHealth(account: OneBotRuntimeAccount): OneBotRuntimeAccount {
        val accountId = account.accountId
        val channel = activeChannels[accountId]
        val bot = activeBots[accountId]
        if (channel == null || !channel.isOpen || bot == null) {
            lastHealthCheckAt[accountId] = nowMillis()
            return markAccountUnavailable(accountId, "OneBot 反向连接未连接")
        }

        return runCatching {
            val info = bot.getLoginInfo().requireDataOk("get_login_info")
            val runtimeAccountId = info.userId.takeIf { it > 0 }?.toString()
                ?: error("OneBot 登录信息缺少有效 user_id")
            if (runtimeAccountId != accountId) {
                error("OneBot 登录账号与反向连接 selfId 不一致：selfId=$accountId，loginUserId=$runtimeAccountId")
            }
            OneBotRuntimeAccount(
                accountId = accountId,
                name = info.nickname?.takeIf { it.isNotBlank() } ?: account.name,
                state = MessageSinkRouteState.READY,
            )
        }.onSuccess { refreshed ->
            val previous = knownAccounts.put(accountId, refreshed)
            lastHealthCheckAt[accountId] = nowMillis()
            if (previous?.state != MessageSinkRouteState.READY) {
                logger.info { "OneBot 反向连接账号已恢复：accountId=$accountId，accountName=${refreshed.name}" }
            }
        }.onFailure { error ->
            lastHealthCheckAt[accountId] = nowMillis()
            markAccountUnavailable(accountId, error.message ?: "OneBot 登录信息读取失败", error)
        }.getOrDefault(knownAccounts[accountId] ?: account)
    }

    private fun markAccountUnavailable(
        accountId: String,
        reason: String,
        error: Throwable? = null,
    ): OneBotRuntimeAccount {
        val previous = knownAccounts[accountId]
        val next = (previous ?: OneBotRuntimeAccount(accountId = accountId)).copy(
            state = MessageSinkRouteState.UNAVAILABLE,
        )
        knownAccounts[accountId] = next
        if (previous?.state != MessageSinkRouteState.UNAVAILABLE) {
            if (error == null) {
                logger.warn { "OneBot 反向连接账号不可用：accountId=$accountId，原因=$reason" }
            } else {
                logger.warn(error) { "OneBot 反向连接账号不可用：accountId=$accountId，原因=$reason" }
            }
        } else {
            if (error == null) {
                logger.debug { "OneBot 反向连接账号仍不可用：accountId=$accountId，原因=$reason" }
            } else {
                logger.debug(error) { "OneBot 反向连接账号仍不可用：accountId=$accountId，原因=$reason" }
            }
        }
        return next
    }

    override suspend fun implementationInfo(accountId: String): OneBotImplementationInfo {
        return withContext(Dispatchers.IO) {
            val info = requireBot(accountId).getVersionInfo().requireDataOk("get_version_info")
            OneBotImplementationInfo(
                appName = info.appName.orEmpty(),
                appVersion = info.appVersion.orEmpty().ifBlank { info.version.orEmpty() },
                protocolVersion = info.protocolVersion.orEmpty(),
            )
        }
    }

    override suspend fun connectionHints(
        accountId: String,
        webAdminHost: String,
        webAdminPort: Int,
    ): OneBotConnectionHints {
        return withContext(Dispatchers.IO) {
            val sameHostLikely = oneBotSameHostLikely(activeRemoteAddresses[accountId])
            OneBotConnectionHints(
                sameHostLikely = sameHostLikely,
                signedUrlBaseCandidates = oneBotSignedUrlBaseCandidates(
                    webAdminHost = webAdminHost,
                    webAdminPort = webAdminPort,
                    sameHostLikely = sameHostLikely,
                ),
            )
        }
    }

    override suspend fun probeDownload(accountId: String, uri: String): OneBotDownloadProbeResult {
        return withContext(Dispatchers.IO) {
            runCatching {
                val result = requireBot(accountId).downloadFile(uri).requireDataOk("download_file")
                OneBotDownloadProbeResult(
                    available = !result.file.isNullOrBlank(),
                    reason = result.file.orEmpty(),
                )
            }.getOrElse {
                OneBotDownloadProbeResult(available = false, reason = it.message.orEmpty())
            }
        }
    }

    override suspend fun loadQuotedMessage(accountId: String, target: TargetAddress, reference: IncomingMessageReference): QuotedMessageContent? =
        withContext(Dispatchers.IO) {
            requireBot(accountId).loadQuotedContent(accountId, target, reference)
        }

    override suspend fun sendPrivateMessage(accountId: String, userId: Long, message: JsonArray): OneBotSendOutcome {
        return withContext(Dispatchers.IO) {
            val action = requireBot(accountId).sendPrivateMsg(userId, message, false)
            action.requireSendAccepted("send_private_msg", userId)
        }
    }

    override suspend fun sendGroupMessage(accountId: String, groupId: Long, message: JsonArray): OneBotSendOutcome {
        return withContext(Dispatchers.IO) {
            val action = requireBot(accountId).sendGroupMsg(groupId, message, false)
            action.requireSendAccepted("send_group_msg", groupId)
        }
    }

    override suspend fun sendPrivateForwardMessage(
        accountId: String,
        userId: Long,
        messages: List<Map<String, Any>>,
    ): OneBotSendOutcome {
        return withContext(Dispatchers.IO) {
            val action = requireBot(accountId).sendPrivateForwardMsgRaw(userId, messages)
            action.requireSendAccepted("send_private_forward_msg", userId)
        }
    }

    override suspend fun sendGroupForwardMessage(
        accountId: String,
        groupId: Long,
        messages: List<Map<String, Any>>,
    ): OneBotSendOutcome {
        return withContext(Dispatchers.IO) {
            val action = requireBot(accountId).sendGroupForwardMsgRaw(groupId, messages)
            action.requireSendAccepted("send_group_forward_msg", groupId)
        }
    }

    override suspend fun recallMessage(accountId: String, messageId: String) {
        withContext(Dispatchers.IO) {
            val id = parseRecallMessageId(messageId)
            requireBot(accountId).deleteMsg(id).requireActionAccepted("delete_msg")
        }
    }

    override suspend fun listGroups(accountId: String): List<OneBotTargetCandidate> {
        return withContext(Dispatchers.IO) {
            val action = requireBot(accountId).getGroupList()
            action.requireQueryOk("get_group_list").map { group ->
                val id = group.groupId.toString()
                OneBotTargetCandidate(
                    id = id,
                    name = group.groupName?.takeIf { it.isNotBlank() } ?: id,
                    accountId = accountId,
                )
            }
        }
    }

    override suspend fun listFriends(accountId: String): List<OneBotTargetCandidate> {
        return withContext(Dispatchers.IO) {
            val action = requireBot(accountId).getFriendList()
            action.requireQueryOk("get_friend_list").map { friend ->
                val id = friend.userId.toString()
                OneBotTargetCandidate(
                    id = id,
                    name = friend.remark?.takeIf { it.isNotBlank() }
                        ?: friend.nickname?.takeIf { it.isNotBlank() }
                        ?: id,
                    accountId = accountId,
                )
            }
        }
    }

    override suspend fun close() {
        withContext(Dispatchers.IO) {
            activeBots.clear()
            activeChannels.values.forEach { channel ->
                channel.close(1000, "shutdown")
            }
            activeChannels.clear()
            activeRemoteAddresses.clear()
            lastHealthCheckAt.clear()
            knownAccounts.replaceAll { _, account -> account.copy(state = MessageSinkRouteState.UNAVAILABLE) }
            runCatching {
                server?.stop(1000, "shutdown")
            }.onFailure {
                logger.warn(it) { "OneBot 反向网关停止失败" }
            }
            server = null
            client?.eventExecutor?.shutdownNow()
            client?.wsPool?.shutdownNow()
            client = null
        }
    }

    private fun requireBot(accountId: String): Bot {
        return activeBots[accountId] ?: error("OneBot 反向连接尚未建立：accountId=$accountId")
    }

    private fun isAuthorized(handshake: ClientHandshake): Boolean {
        if (config.reverseAccessToken.isBlank()) return true
        return tokenCandidates(handshake).any { it == config.reverseAccessToken }
    }

    private fun tokenCandidates(handshake: ClientHandshake): Sequence<String> = sequence {
        headerValue(handshake, "Authorization", "authorization")?.let { authorization ->
            yield(authorization.bearerValue())
            yield(authorization)
        }
        headerValue(handshake, "X-Access-Token", "x-access-token")?.let { yield(it) }
        headerValue(handshake, "access_token")?.let { yield(it) }
        queryValue(handshake.resourceDescriptor, "access_token")?.let { yield(it) }
    }

    private fun headerValue(handshake: ClientHandshake, vararg names: String): String? {
        return names.asSequence()
            .mapNotNull { name -> handshake.getFieldValue(name)?.trim()?.takeIf { it.isNotEmpty() } }
            .firstOrNull()
    }

    private fun String.bearerValue(): String {
        return split(Regex("\\s+"), limit = 2)
            .takeIf { it.size == 2 && it[0].equals("Bearer", ignoreCase = true) }
            ?.get(1)
            ?.trim()
            ?: this
    }

    private fun queryValue(resourceDescriptor: String?, name: String): String? {
        val query = runCatching { URI(resourceDescriptor ?: "").rawQuery }.getOrNull() ?: return null
        return query
            .split("&")
            .asSequence()
            .mapNotNull { part ->
                val index = part.indexOf('=')
                if (index <= 0) return@mapNotNull null
                part.take(index) to part.substring(index + 1)
            }
            .firstOrNull { (key, _) -> key.equals(name, ignoreCase = true) }
            .secondOrNull()
            ?.let { URLDecoder.decode(it, StandardCharsets.UTF_8) }
    }

    private fun Pair<String, String>?.secondOrNull(): String? = this?.second
}

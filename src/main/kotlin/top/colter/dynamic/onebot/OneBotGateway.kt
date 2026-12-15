package top.colter.dynamic.onebot

import cn.evole.onebot.client.core.Bot
import cn.evole.onebot.sdk.action.misc.ActionData
import cn.evole.onebot.sdk.action.misc.ActionList
import cn.evole.onebot.sdk.action.misc.ActionRaw
import cn.evole.onebot.sdk.entity.MsgId
import cn.evole.onebot.sdk.enums.ActionType
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import top.colter.dynamic.core.data.IncomingMessageReference
import top.colter.dynamic.core.data.IncomingMessageSegment
import top.colter.dynamic.core.data.TargetAddress
import top.colter.dynamic.core.data.TargetKind
import top.colter.dynamic.core.plugin.QuotedMessageContent
import top.colter.dynamic.core.plugin.MessageSinkRouteState

internal const val ONEBOT_PLUGIN_ID: String = "onebot-gateway"
internal const val ONEBOT_ROUTE_READY_HEALTH_CHECK_INTERVAL_MS: Long = 60_000L
internal const val ONEBOT_ROUTE_UNAVAILABLE_RETRY_INTERVAL_MS: Long = 5_000L

public data class OneBotIncomingMessage(
    val chatType: OneBotChatType,
    val chatId: String,
    val senderId: String,
    val text: String,
    val botAccountId: String? = null,
    val messageId: String = "",
    val timestamp: Long = 0,
    val segments: List<IncomingMessageSegment> = emptyList(),
    val rawFormat: String = "",
    val rawPayload: String = "",
    val mentionedAccountIds: Set<String> = emptySet(),
)

public enum class OneBotChatType {
    GROUP,
    PRIVATE,
}

public data class OneBotTargetCandidate(
    val id: String,
    val name: String,
    val accountId: String,
)

public data class OneBotRuntimeAccount(
    val accountId: String,
    val name: String = "QQ机器人 $accountId",
    val state: MessageSinkRouteState = MessageSinkRouteState.READY,
)

public data class OneBotImplementationInfo(
    val appName: String = "",
    val appVersion: String = "",
    val protocolVersion: String = "",
) {
    public val kind: OneBotImplementationKind
        get() = when {
            appName.contains("napcat", ignoreCase = true) -> OneBotImplementationKind.NAPCAT
            appName.contains("llonebot", ignoreCase = true) -> OneBotImplementationKind.LLONEBOT
            appName.contains("llbot", ignoreCase = true) -> OneBotImplementationKind.LLONEBOT
            else -> OneBotImplementationKind.UNKNOWN
        }
}

public enum class OneBotImplementationKind {
    NAPCAT,
    LLONEBOT,
    UNKNOWN,
}

public data class OneBotConnectionHints(
    val sameHostLikely: Boolean = false,
    val signedUrlBaseCandidates: List<String> = emptyList(),
)

public data class OneBotDownloadProbeResult(
    val available: Boolean,
    val reason: String = "",
)

public sealed interface OneBotSendOutcome {
    public data class Accepted(val sinkMessageId: String? = null) : OneBotSendOutcome
    public data class Uncertain(val reason: String) : OneBotSendOutcome
}

public interface OneBotGateway {
    public fun connect(onIncomingMessage: (OneBotIncomingMessage) -> Unit)
    public suspend fun availableAccounts(): List<OneBotRuntimeAccount>
    public suspend fun implementationInfo(accountId: String): OneBotImplementationInfo = OneBotImplementationInfo()
    public suspend fun connectionHints(accountId: String, webAdminHost: String, webAdminPort: Int): OneBotConnectionHints =
        OneBotConnectionHints()
    public suspend fun probeDownload(accountId: String, uri: String): OneBotDownloadProbeResult =
        OneBotDownloadProbeResult(available = false, reason = "OneBot 网关不支持媒体探测")
    public suspend fun loadQuotedMessage(accountId: String, target: TargetAddress, reference: IncomingMessageReference): QuotedMessageContent? = null
    public suspend fun sendPrivateMessage(accountId: String, userId: Long, message: JsonArray): OneBotSendOutcome
    public suspend fun sendGroupMessage(accountId: String, groupId: Long, message: JsonArray): OneBotSendOutcome
    public suspend fun sendPrivateForwardMessage(
        accountId: String,
        userId: Long,
        messages: List<Map<String, Any>>,
    ): OneBotSendOutcome
    public suspend fun sendGroupForwardMessage(
        accountId: String,
        groupId: Long,
        messages: List<Map<String, Any>>,
    ): OneBotSendOutcome
    public suspend fun recallMessage(accountId: String, messageId: String)
    public suspend fun listGroups(accountId: String): List<OneBotTargetCandidate>
    public suspend fun listFriends(accountId: String): List<OneBotTargetCandidate>
    public suspend fun close()
}

public class NoopOneBotGateway : OneBotGateway {
    override fun connect(onIncomingMessage: (OneBotIncomingMessage) -> Unit) {
    }

    override suspend fun availableAccounts(): List<OneBotRuntimeAccount> = emptyList()

    override suspend fun implementationInfo(accountId: String): OneBotImplementationInfo = OneBotImplementationInfo()

    override suspend fun connectionHints(
        accountId: String,
        webAdminHost: String,
        webAdminPort: Int,
    ): OneBotConnectionHints = OneBotConnectionHints()

    override suspend fun probeDownload(accountId: String, uri: String): OneBotDownloadProbeResult =
        OneBotDownloadProbeResult(available = false, reason = "OneBot 未运行")

    override suspend fun sendPrivateMessage(
        accountId: String,
        userId: Long,
        message: JsonArray,
    ): OneBotSendOutcome = OneBotSendOutcome.Uncertain("OneBot 未运行，未收到发送响应")

    override suspend fun sendGroupMessage(
        accountId: String,
        groupId: Long,
        message: JsonArray,
    ): OneBotSendOutcome = OneBotSendOutcome.Uncertain("OneBot 未运行，未收到发送响应")

    override suspend fun sendPrivateForwardMessage(
        accountId: String,
        userId: Long,
        messages: List<Map<String, Any>>,
    ): OneBotSendOutcome = OneBotSendOutcome.Uncertain("OneBot 未运行，未收到发送响应")

    override suspend fun sendGroupForwardMessage(
        accountId: String,
        groupId: Long,
        messages: List<Map<String, Any>>,
    ): OneBotSendOutcome = OneBotSendOutcome.Uncertain("OneBot 未运行，未收到发送响应")

    override suspend fun recallMessage(accountId: String, messageId: String) {
    }

    override suspend fun listGroups(accountId: String): List<OneBotTargetCandidate> = emptyList()

    override suspend fun listFriends(accountId: String): List<OneBotTargetCandidate> = emptyList()

    override suspend fun close() {
    }
}

internal fun Bot.loadQuotedContent(accountId: String, target: TargetAddress, reference: IncomingMessageReference): QuotedMessageContent? {
    val messageId = reference.messageId.trim().toIntOrNull() ?: return null
    // The SDK's typed getMsg models message as a string, but gateways also return segment arrays.
    val response = customRequest(ActionType.GET_MSG, JsonObject().apply { addProperty("message_id", messageId) })
        .requireDataOk("get_msg")
    val data = when (response) {
        is JsonObject -> response
        is Map<*, *> -> com.google.gson.Gson().toJsonTree(response).asJsonObject
        else -> return null
    }
    return parseOneBotQuotedResponse(data, accountId, target, messageId)
}

internal fun parseOneBotQuotedResponse(data: JsonObject, accountId: String, target: TargetAddress, messageId: Int): QuotedMessageContent? {
    if (data.id("message_id") != messageId.toString()) return null
    val senderId = (data.get("sender") as? JsonObject)?.id("user_id") ?: data.id("user_id") ?: return null
    val groupId = data.id("group_id")?.takeUnless { it == "0" }
    val messageType = (data.get("message_type") as? JsonPrimitive)?.asString
    val belongsToTarget = when (target.kind) {
        TargetKind.GROUP -> messageType == "group" && groupId == target.externalId
        TargetKind.USER -> {
            val peers = listOfNotNull(data.id("target_id"), data.id("peer_id"), data.id("receiver_id"))
                .filterNot { it == "0" }
            messageType == "private" && groupId == null && peers.all { it == accountId || it == target.externalId } &&
                (senderId == target.externalId || senderId == accountId && target.externalId in peers)
        }
        else -> false
    }
    if (!belongsToTarget) return null
    val segments = when (val message = data.get("message")) {
        is JsonArray -> message.map { item ->
            val segment = item as? JsonObject ?: return null
            val type = (segment.get("type") as? JsonPrimitive)?.asString ?: return null
            val values = (segment.get("data") as? JsonObject)?.entrySet().orEmpty()
                .mapNotNull { (key, value) -> (value as? JsonPrimitive)?.asString?.let { key to it } }.toMap()
            oneBotMessageSegment(type, values, item.toString())
        }
        is JsonPrimitive -> message.asString.toIncomingSegmentsFromCq()
        else -> (data.get("raw_message") as? JsonPrimitive)?.asString?.toIncomingSegmentsFromCq() ?: return null
    }
    return segments.quotedContent(senderId)
}

private fun JsonObject.id(key: String): String? = (get(key) as? JsonPrimitive)?.let { value ->
    when {
        value.isNumber -> runCatching { value.asBigDecimal.longValueExact().toString() }.getOrNull()
        value.isString -> value.asString.trim().takeIf(String::isNotBlank)
        else -> null
    }
}

private fun List<IncomingMessageSegment>.quotedContent(senderId: String? = null): QuotedMessageContent = QuotedMessageContent(
    senderId = senderId,
    text = filterIsInstance<IncomingMessageSegment.Text>().joinToString("") { it.text },
    segments = this,
)

internal object OneBotGatewayFactory {
    fun create(config: OneBotConfig): OneBotGateway {
        return when (config.mode) {
            OneBotConnectionMode.FORWARD_WS -> ForwardWsOneBotGateway(config)
            OneBotConnectionMode.REVERSE_WS -> ReverseWsOneBotGateway(config)
        }
    }
}

internal fun parseRecallMessageId(messageId: String): Int {
    val numeric = messageId.trim().toLongOrNull()
        ?: error("OneBot 消息 ID 无效：$messageId")
    if (numeric < Int.MIN_VALUE || numeric > Int.MAX_VALUE) {
        error("OneBot 消息 ID 超出当前客户端库支持范围（int32），无法撤回：$messageId")
    }
    return numeric.toInt()
}

internal fun ActionData<*>?.requireSendAccepted(action: String, targetId: Long): OneBotSendOutcome {
    if (this == null) {
        return OneBotSendOutcome.Uncertain("OneBot 发送状态未知：action=$action，targetId=$targetId，原因=未收到响应")
    }
    if (status.equals("no_response", ignoreCase = true)) {
        return OneBotSendOutcome.Uncertain("OneBot 发送状态未知：action=$action，targetId=$targetId，status=$status")
    }
    if (!status.equals("ok", ignoreCase = true)) {
        error("OneBot 发送失败：action=$action，targetId=$targetId，status=$status，retCode=$retCode")
    }
    return OneBotSendOutcome.Accepted(data.extractMessageId())
}

internal fun Bot.sendGroupForwardMsgRaw(groupId: Long, messages: List<Map<String, Any>>): ActionData<*>? {
    return customRawRequest(
        ActionType.SEND_GROUP_FORWARD_MSG,
        forwardActionParams("group_id", groupId, messages),
    )
}

internal fun Bot.sendPrivateForwardMsgRaw(userId: Long, messages: List<Map<String, Any>>): ActionData<*>? {
    return customRawRequest(
        ActionType.SEND_PRIVATE_FORWARD_MSG,
        forwardActionParams("user_id", userId, messages),
    )
}

internal fun forwardActionParams(
    targetKey: String,
    targetId: Long,
    messages: List<Map<String, Any>>,
): Map<String, Any> = mapOf(
    targetKey to targetId,
    "messages" to messages,
)

private fun Any?.extractMessageId(): String? {
    return when (this) {
        is MsgId -> messageId.toString()
        is JsonObject -> sequenceOf("message_id", "messageId")
            .mapNotNull { key -> get(key)?.takeIf { !it.isJsonNull } }
            .mapNotNull { element ->
                when {
                    element.isJsonPrimitive && element.asJsonPrimitive.isNumber -> element.asLong.toString()
                    element.isJsonPrimitive && element.asJsonPrimitive.isString ->
                        element.asString.trim().takeIf(String::isNotBlank)
                    else -> null
                }
            }
            .firstOrNull()
        is Map<*, *> -> sequenceOf("message_id", "messageId")
            .mapNotNull { key -> this[key] }
            .mapNotNull { value -> value.extractMessageId() ?: value.toMessageIdText() }
            .firstOrNull()
        else -> toMessageIdText()
    }
}

private fun Any?.toMessageIdText(): String? {
    return when (this) {
        is Number -> toLong().toString()
        is String -> trim().takeIf(String::isNotBlank)
        else -> null
    }
}

internal fun ActionRaw?.requireActionAccepted(action: String) {
    if (this == null) return
    if (status.equals("no_response", ignoreCase = true)) return
    if (!status.equals("ok", ignoreCase = true)) {
        error("OneBot 操作失败：action=$action，status=$status，retCode=$retCode")
    }
}

internal fun <T> ActionList<T>?.requireQueryOk(action: String): List<T> {
    if (this == null) {
        error("OneBot 查询失败：action=$action，原因=未收到响应")
    }
    if (status.equals("no_response", ignoreCase = true)) {
        error("OneBot 查询失败：action=$action，原因=未收到响应")
    }
    if (!status.equals("ok", ignoreCase = true)) {
        error("OneBot 查询失败：action=$action，status=$status，retCode=$retCode")
    }
    return data ?: error("OneBot 查询失败：action=$action，原因=响应数据为空")
}

internal fun <T> ActionData<T>?.requireDataOk(action: String): T {
    if (this == null) {
        error("OneBot 查询失败：action=$action，原因=未收到响应")
    }
    if (status.equals("no_response", ignoreCase = true)) {
        error("OneBot 查询失败：action=$action，原因=未收到响应")
    }
    if (!status.equals("ok", ignoreCase = true)) {
        error("OneBot 查询失败：action=$action，status=$status，retCode=$retCode")
    }
    return data ?: error("OneBot 查询失败：action=$action，原因=响应数据为空")
}

package top.colter.dynamic.onebot

import cn.evole.onebot.client.annotations.SubscribeEvent
import cn.evole.onebot.client.interfaces.Listener
import cn.evole.onebot.sdk.entity.ArrayMsg
import cn.evole.onebot.sdk.enums.MsgType
import cn.evole.onebot.sdk.event.message.GroupMessageEvent
import cn.evole.onebot.sdk.event.message.MessageEvent
import cn.evole.onebot.sdk.event.message.PrivateMessageEvent
import com.google.gson.Gson
import top.colter.dynamic.core.data.IncomingMessageSegment

internal class OneBotIncomingListener(
    private val onIncomingMessage: (OneBotIncomingMessage) -> Unit,
    private val botAccountIdProvider: () -> String? = { null },
) : Listener {

    @SubscribeEvent(internal = false)
    public fun onGroupMessage(event: GroupMessageEvent) {
        onIncomingMessage(
            OneBotIncomingMessage(
                chatType = OneBotChatType.GROUP,
                chatId = event.groupId.toString(),
                senderId = event.userId.toString(),
                text = event.toCommandText(),
                botAccountId = event.botAccountId(),
                messageId = event.messageId.takeIf { it != 0 }?.toString().orEmpty(),
                timestamp = event.eventTimestamp(),
                segments = event.toIncomingSegments(),
                rawFormat = ONEBOT_RAW_FORMAT,
                rawPayload = GSON.toJson(event),
                mentionedAccountIds = event.mentionedAccountIds(),
            )
        )
    }

    @SubscribeEvent(internal = false)
    public fun onPrivateMessage(event: PrivateMessageEvent) {
        onIncomingMessage(
            OneBotIncomingMessage(
                chatType = OneBotChatType.PRIVATE,
                chatId = event.userId.toString(),
                senderId = event.userId.toString(),
                text = event.toCommandText(),
                botAccountId = event.botAccountId(),
                messageId = event.messageId.takeIf { it != 0 }?.toString().orEmpty(),
                timestamp = event.eventTimestamp(),
                segments = event.toIncomingSegments(),
                rawFormat = ONEBOT_RAW_FORMAT,
                rawPayload = GSON.toJson(event),
                mentionedAccountIds = event.mentionedAccountIds(),
            )
        )
    }

    private fun MessageEvent.botAccountId(): String? {
        return selfId.takeIf { it > 0 }?.toString() ?: botAccountIdProvider()
    }

    private fun MessageEvent.eventTimestamp(): Long {
        return time.takeIf { it > 0 } ?: System.currentTimeMillis() / 1000
    }

    private fun MessageEvent.toCommandText(): String {
        return arrayMsg.orEmpty()
            .joinToString("") { it.toPlainText() }
            .takeIf { it.isNotBlank() }
            ?: rawMessage?.takeIf { it.isNotBlank() }?.toPlainCqText()
            ?: message?.takeIf { it.isNotBlank() }?.toPlainCqText()
            ?: ""
    }

    private fun ArrayMsg.toPlainText(): String {
        return when (type) {
            MsgType.text -> data?.get("text").orEmpty()
            MsgType.at -> data?.get("qq")?.let { if (it == "all") "@all" else "@$it" }.orEmpty()
            else -> ""
        }
    }

    private fun MessageEvent.toIncomingSegments(): List<IncomingMessageSegment> {
        val fromArray = arrayMsg.orEmpty().map { it.toIncomingSegment() }
        if (fromArray.isNotEmpty()) return fromArray
        return rawMessage?.takeIf { it.isNotBlank() }?.toIncomingSegmentsFromCq()
            ?: message?.takeIf { it.isNotBlank() }?.toIncomingSegmentsFromCq()
            ?: emptyList()
    }

    private fun ArrayMsg.toIncomingSegment(): IncomingMessageSegment {
        return oneBotMessageSegment(type.name, data.orEmpty(), toRawPayload())
    }

    private fun ArrayMsg.toRawPayload(): String {
        return GSON.toJson(
            mapOf(
                "type" to type.name,
                "data" to data.orEmpty(),
            ),
        )
    }

    private fun MessageEvent.mentionedAccountIds(): Set<String> {
        val fromArray = arrayMsg.orEmpty()
            .asSequence()
            .filter { it.type == MsgType.at }
            .mapNotNull { it.data?.get("qq")?.trim() }
            .filter { it.isNotBlank() && it != "all" }
            .toCollection(linkedSetOf())
        if (fromArray.isNotEmpty()) return fromArray
        return rawMessage?.mentionedAccountIdsFromCq().orEmpty()
            .ifEmpty { message?.mentionedAccountIdsFromCq().orEmpty() }
    }

    private fun String.mentionedAccountIdsFromCq(): Set<String> {
        return CQ_AT_REGEX.findAll(this)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotBlank() && it != "all" }
            .toCollection(linkedSetOf())
    }

    private fun String.toPlainCqText(): String {
        return replace(CQ_AT_REGEX) { match ->
            val target = match.groupValues[1].cqParamUnescape().trim()
            if (target == "all") "@all" else "@$target"
        }.replace(CQ_CODE_REGEX, "")
            .cqTextUnescape()
    }
}

internal fun String.toIncomingSegmentsFromCq(): List<IncomingMessageSegment> {
    val segments = mutableListOf<IncomingMessageSegment>()
    var cursor = 0
    CQ_SEGMENT_REGEX.findAll(this).forEach { match ->
        if (match.range.first > cursor) {
            segments += IncomingMessageSegment.Text(substring(cursor, match.range.first).cqTextUnescape())
        }
        val type = match.groupValues[1]
        val data = parseCqData(match.groupValues[2])
        segments += oneBotMessageSegment(type, data, match.value)
        cursor = match.range.last + 1
    }
    if (cursor < length) {
        segments += IncomingMessageSegment.Text(substring(cursor).cqTextUnescape())
    }
    return segments.ifEmpty { listOf(IncomingMessageSegment.Text(cqTextUnescape())) }
}

private fun parseCqData(rawParams: String): Map<String, String> {
    val params = rawParams.removePrefix(",")
    if (params.isBlank()) return emptyMap()
    return params.split(',').mapNotNull { part ->
        val index = part.indexOf('=')
        if (index <= 0) return@mapNotNull null
        val key = part.substring(0, index).trim().takeIf { it.isNotBlank() } ?: return@mapNotNull null
        key to part.substring(index + 1).cqParamUnescape()
    }.toMap()
}

private fun String.cqTextUnescape(): String = replace("&#91;", "[").replace("&#93;", "]").replace("&amp;", "&")

private fun String.cqParamUnescape(): String = replace("&#44;", ",").cqTextUnescape()

internal fun oneBotMessageSegment(type: String, data: Map<String, String>, raw: String): IncomingMessageSegment {
    return when (type.lowercase()) {
        "text" -> IncomingMessageSegment.Text(data["text"].orEmpty(), raw)
        "at" -> IncomingMessageSegment.Mention(
            targetId = data["qq"].orEmpty(),
            all = data["qq"] == "all",
            rawPayload = raw,
        )
        "image" -> IncomingMessageSegment.Image(file = data["file"].orEmpty(), url = data["url"], rawPayload = raw)
        "video" -> IncomingMessageSegment.Video(file = data["file"].orEmpty(), url = data["url"], rawPayload = raw)
        "record" -> IncomingMessageSegment.Audio(file = data["file"].orEmpty(), url = data["url"], rawPayload = raw)
        "reply" -> IncomingMessageSegment.Reply(messageId = data["id"].orEmpty(), rawPayload = raw)
        "json" -> OneBotJsonCardLinkExtractor.extract(payload = data["data"], rawPayload = raw)
            ?: IncomingMessageSegment.Unknown(segmentType = type, rawPayload = raw)
        else -> IncomingMessageSegment.Unknown(segmentType = type, rawPayload = raw)
    }
}

internal const val ONEBOT_RAW_FORMAT: String = "onebot-v11-json"
private val GSON: Gson = Gson()
private val CQ_AT_REGEX: Regex = Regex("""\[CQ:at,[^\]]*qq=([^,\]]+)[^\]]*]""")
private val CQ_CODE_REGEX: Regex = Regex("""\[CQ:[^\]]+]""")
private val CQ_SEGMENT_REGEX: Regex = Regex("""\[CQ:([a-zA-Z0-9_]+)((?:,[^\]]*)?)]""")

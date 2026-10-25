package tserver.runtime.message

import tserver.game.*
import tserver.runtime.GameSession

/** runtime 与游戏消息端口的窄桥接，不向调用者暴露 GamePorts。 */
class SessionMessageTransport(private val session: GameSession) : MessageTransport {
    override fun snapshot(): MessageRoomSnapshot? = session.messageSnapshot()
    override fun send(target: MessageConnectionRef, frame: ChatFrame): ChatSendResult = session.sendMessage(target, frame)
}

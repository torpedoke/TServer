package tserver.room

/** 跨模块描述值；它不携带实现对象，也不能授予能力。 */
data class RoomTypeId(val value: String) {
    init { require(value.length in 1..128 && value.matches(ID_PATTERN)) { "Invalid room type ID" } }
}

data class RoomComponentId(val value: String) {
    init { require(value.length in 1..128 && value.matches(ID_PATTERN)) { "Invalid room component ID" } }
}

data class RoomCapabilityId(val value: String, val version: Int = 1) {
    init {
        require(value.length in 1..128 && value.matches(ID_PATTERN)) { "Invalid room capability ID" }
        require(version in 1..1024) { "Invalid room capability version" }
    }
}

/** 不同质量不应被解释为同一布尔值；未知不能被发布为已就绪。 */
enum class RoomCapabilityState { ABSENT, STARTING, READY, DEGRADED, FAILED, STOPPED, CLOSED }
/** CLOSING：组件报告清理仍在推进（例如官方引擎异步销毁），宿主按期限轮询，不是已释放。 */
enum class ComposedRoomState { NEW, STARTING, READY, DEGRADED, FAILED, CLOSING, CLEANUP_FAILED, CLOSED }

/**
 * 可接纳用途与生命周期、能力健康分别表达：
 * READY 不隐含可接纳；RESTRICTED 表示存量连接保留但停止新接纳。
 */
enum class AdmissionDecision { OPEN, RESTRICTED, CLOSED }

data class RoomCapabilityStatus(val id: RoomCapabilityId, val state: RoomCapabilityState, val reason: String? = null)

object StandardRoomTypes {
    val ROOM = RoomTypeId("core.room")
    val ENTRY = RoomTypeId("core.entry")
    val GAME = RoomTypeId("core.game")
}

/** P1 标准能力名称；具体接口由 server-api 或后续适配器提供。 */
object StandardRoomCapabilities {
    val CONNECTION = RoomCapabilityId("core.connection")
    val QUESTION = RoomCapabilityId("core.question")
    val REDIRECT = RoomCapabilityId("core.redirect")
    val CONNECTION_IDENTITY = RoomCapabilityId("core.connection.identity")
    val AUTHENTICATION = RoomCapabilityId("core.connection.authentication")
    val ENTRY_ROUTING = RoomCapabilityId("core.entry.routing")
    val GAME_ENGINE = RoomCapabilityId("core.game.engine")
    val AUTHORITATIVE_GAME = RoomCapabilityId("core.game.authoritative")
    val START_GAME = RoomCapabilityId("core.game.start")
    val BATTLEROOM = RoomCapabilityId("core.battleroom")
    val ROSTER = RoomCapabilityId("core.roster")
    val PLAYER_CHAT = RoomCapabilityId("core.chat.player")
    val SERVER_MESSAGES = RoomCapabilityId("core.messages")
    val COMMANDS = RoomCapabilityId("core.commands")
    val NATIVE_UI_ACTIONS = RoomCapabilityId("core.ui.actions")
    val ROOM_OPTIONS = RoomCapabilityId("core.room.options")
    val MAPS = RoomCapabilityId("core.maps")
}

object StandardRoomComponents {
    val ENTRY_PROTOCOL = RoomComponentId("core.entry.protocol")
    val OFFICIAL_GAME = RoomComponentId("core.game.official")
    /** 官方引擎 + 战役室，但不提供开局与权威对局能力；用于“带 UI 的入口房”。 */
    val OFFICIAL_LOBBY = RoomComponentId("core.game.official-lobby")
    /** 旧部署配置标识；PROTOCOL 发行预设解析为可替换插件组件。 */
    val ENTRY_FLOW = RoomComponentId("core.entry.flow")
    /** Host-controlled pool routing. Authenticated placements also provide authentication sessions. */
    val ENTRY_SERVICES = RoomComponentId("core.entry.services")
}

private val ID_PATTERN = Regex("[a-z][a-z0-9]*(?:[._-][a-z0-9]+)*")

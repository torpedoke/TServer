package tserver.api.room

import tserver.room.RoomCapabilityId

/**
 * P1 标准能力的固定公共接口；实现位于 server-api 父加载器，所有插件子加载器共享，
 * 消除“同名但不是同一个 Class”的绑定问题。首版为标记接口，P2 适配时可在不破坏
 * 既有调用方的前提下补充方法；标准能力 ID 不允许绑定到其他接口。
 */
interface RoomConnectionCapability
interface RoomQuestionCapability
interface RoomRedirectCapability
interface RoomGameEngineCapability
interface RoomAuthoritativeGameCapability
interface RoomStartGameCapability
interface RoomBattleRoomCapability
interface RoomRosterCapability
interface RoomPlayerChatCapability
interface RoomServerMessagesCapability
interface RoomCommandsCapability
interface RoomNativeUiActionsCapability
interface RoomRoomOptionsCapability
interface RoomMapsCapability

/** 标准能力 ID 与固定契约的绑定表；装配器据此拒绝非标准接口的绑定。 */
object StandardRoomCapabilityContracts {
    val bindings: Map<RoomCapabilityId, RoomCapabilityKey<*>> = linkedMapOf(
        RoomCapabilityId("core.connection") to key<RoomConnectionCapability>("core.connection"),
        RoomCapabilityId("core.question") to key<RoomQuestionCapability>("core.question"),
        RoomCapabilityId("core.redirect") to key<RoomRedirectCapability>("core.redirect"),
        RoomCapabilityId("core.game.engine") to key<RoomGameEngineCapability>("core.game.engine"),
        RoomCapabilityId("core.game.authoritative") to key<RoomAuthoritativeGameCapability>("core.game.authoritative"),
        RoomCapabilityId("core.game.start") to key<RoomStartGameCapability>("core.game.start"),
        RoomCapabilityId("core.battleroom") to key<RoomBattleRoomCapability>("core.battleroom"),
        RoomCapabilityId("core.roster") to key<RoomRosterCapability>("core.roster"),
        RoomCapabilityId("core.chat.player") to key<RoomPlayerChatCapability>("core.chat.player"),
        RoomCapabilityId("core.messages") to key<RoomServerMessagesCapability>("core.messages"),
        RoomCapabilityId("core.commands") to key<RoomCommandsCapability>("core.commands"),
        RoomCapabilityId("core.ui.actions") to key<RoomNativeUiActionsCapability>("core.ui.actions"),
        RoomCapabilityId("core.room.options") to key<RoomRoomOptionsCapability>("core.room.options"),
        RoomCapabilityId("core.maps") to key<RoomMapsCapability>("core.maps"),
    )

    /** 标准能力 ID 必须使用这里绑定的契约；返回 null 表示自定义能力，不受限。 */
    fun standardContractFor(id: RoomCapabilityId): RoomCapabilityKey<*>? = bindings[id]

    private inline fun <reified T : Any> key(id: String): RoomCapabilityKey<T> =
        RoomCapabilityKey(RoomCapabilityId(id), T::class.java)
}

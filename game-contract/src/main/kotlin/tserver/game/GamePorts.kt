package tserver.game

data class GamePorts(
    val lifecycle: HostLifecycle,
    val observation: MatchObservation,
    val lockstep: LockstepSubmitter,
    val room: RoomControl,
    val gameplay: UnitGameplay = object : UnitGameplay {},
)

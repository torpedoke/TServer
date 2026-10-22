package tserver.game

interface HostLifecycle {
    fun report(): EngineReport

    fun load(): OperationResult

    fun openLobby(): OperationResult

    fun startMatch(): OperationResult

    fun returnToLobby(): OperationResult

    fun destroy(): OperationResult
}

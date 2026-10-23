package tserver.launcher

import tserver.game.OperationResult
import tserver.game.OperationResult.Rejected
import tserver.game.OperationResult.Accepted


import tserver.headless.official115.Official115Adapter
import tserver.runtime.GameSession
import kotlin.system.exitProcess
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.net.NetworkInterface

fun main() {
    // 先让引擎进程使用独立的真实工作目录，避免官方相对路径落入项目或玩家安装目录。
    EngineProcess.startIfConfigured()?.let { exitProcess(it) }
    exitProcess(runServer())
}

private fun runServer(): Int {
    // 解析引擎目录然后创建 适配器.
    val publicInfoQueryEnabled = when (val value = System.getenv("TSERVER_PUBLIC_INFO_QUERY")) {
        null, "0", "false" -> false
        "1", "true" -> true
        else -> {
            System.err.println("TSERVER_PUBLIC_INFO_QUERY 只接受 0、1、false、true，实际为：$value")
            return 1
        }
    }
    val adapter = Official115Adapter(EngineDirectory.resolve(), publicInfoQueryEnabled)
    // 将适配器的能力接口交给游戏会话, 创建会话对象.
    val session = GameSession(adapter.ports())
    val shutdown = Thread({
        println("TServer 关闭= ${session.destroy()}")
    }, "tserver-shutdown")
    Runtime.getRuntime().addShutdownHook(shutdown)
    var exitCode = 0
    try {
        println("服务器阶段：${session.phase().toChinese()}")
        val load: OperationResult = session.load()
        println("引擎加载：${load.toChinese()}；当前阶段：${session.phase().toChinese()}")

        when (load) {
            // 拒绝启动
            is Rejected -> {
                println("启动失败：引擎加载被拒绝")
                exitCode = 1
            }
            // 允许启动
            is Accepted -> {
                println("引擎加载成功，准备开放战役室")
                // 创建战役室, 开放连接( 不是公开房间 )
                val opened = session.openLobby()
                println("战役室：${opened.toChinese()}；当前阶段：${session.phase().toChinese()}")
                if (opened is Rejected) exitCode = 1
                else if (System.getenv("TSERVER_ONCE") != "1") {
                    printConnectionMethods()
                    println("按 Ctrl+C 停止服务端。")
                    runSessionLoop(session)
                }
            }
        }
    } finally {
        // main 正常结束或提前 return 时，都释放初始化线程和类加载器。
        val cleanup = session.destroy()
        println("服务器清理：${cleanup.toChinese()}")
        if (cleanup is Rejected) exitCode = 1
        try { Runtime.getRuntime().removeShutdownHook(shutdown) } catch (_: IllegalStateException) { }
    }
    return exitCode
}

/** 当前由主线程串行编排，官方网络与游戏线程只通过适配器交互。 */
private fun runSessionLoop(session: GameSession) {
    val idle = CountDownLatch(1)
    var lastController: tserver.game.PlayerId? = null
    var lastPhase = session.phase()
    var lastControllerFailure: OperationResult? = null
    while (session.phase() != tserver.game.EnginePhase.DESTROYED) {
        val processed = session.processPendingRoomRequests()
        val failure = processed.controllerUpdate?.takeIf { it is Rejected }
        if (failure != null && failure != lastControllerFailure) {
            println("房间控制权更新：${failure.toChinese()}")
        }
        lastControllerFailure = failure
        val snapshot = session.snapshot()
        if (snapshot.controller != lastController) {
            println("房间控制者：${snapshot.controller ?: "无"}")
            lastController = snapshot.controller
        }
        processed.startRequests.forEach {
            println("玩家 ${it.request.actor} 请求开局：${it.result.toChinese()}")
        }
        val phase = session.phase()
        if (phase != lastPhase) {
            println("服务器阶段：${phase.toChinese()}")
            lastPhase = phase
        }
        idle.await(100, TimeUnit.MILLISECONDS)
    }
}

private fun OperationResult.toChinese(): String = when (this) {
    Accepted -> "成功"
    is Rejected -> "拒绝（${reason.toChinese()}）"
}

private fun tserver.game.EnginePhase.toChinese(): String = when (this) {
    tserver.game.EnginePhase.ABSENT -> "未加载"
    tserver.game.EnginePhase.READY -> "已就绪"
    tserver.game.EnginePhase.LOBBY -> "战役室已开放"
    tserver.game.EnginePhase.IN_MATCH -> "对局中"
    tserver.game.EnginePhase.DESTROYED -> "已销毁"
}

private fun tserver.game.RejectReason.toChinese(): String = when (this) {
    tserver.game.RejectReason.UNSUPPORTED -> "暂不支持"
    tserver.game.RejectReason.INVALID_STATE -> "当前阶段不允许此操作"
    tserver.game.RejectReason.STALE_GENERATION -> "对局代次已过期"
    tserver.game.RejectReason.DESTROYED -> "服务器已关闭"
    tserver.game.RejectReason.INVALID_CONFIGURATION -> "运行配置无效"
    tserver.game.RejectReason.LOAD_FAILED -> "引擎加载失败"
    tserver.game.RejectReason.RELEASE_FAILED -> "资源释放失败"
    tserver.game.RejectReason.OPEN_FAILED -> "战役室开放失败"
    tserver.game.RejectReason.NOT_AUTHORIZED -> "没有房间控制权限"
    tserver.game.RejectReason.INVALID_ARGUMENT -> "操作参数无效"
}

private fun printConnectionMethods() {
    val port = 5123 // 官方 PC 1.15 当前使用固定端口；配置化后从引擎实际监听读取。
    val privateIps = NetworkInterface.getNetworkInterfaces().toList()
        .asSequence()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList().asSequence() }
        .filter { it is java.net.Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
        .map { it.hostAddress }
        .distinct()
        .toList()

    println("连接方式：")
    if (privateIps.isEmpty()) println("  内网：未检测到 IPv4 地址")
    else privateIps.forEach { println("  内网：$it:$port") }
    val publicIp = System.getenv("TSERVER_PUBLIC_IP")?.takeIf { it.isNotBlank() }
    if (publicIp == null) println("  公网：未配置公网 IP；需路由器端口转发 TCP/UDP $port")
    else println("  公网：$publicIp:$port（需确认 TCP/UDP $port 已转发）")
    println("  本机测试：127.0.0.1:$port")
    println("  其他：同一局域网可使用任一内网地址；跨网络可使用已配置公网地址或组网工具分配的地址")
}

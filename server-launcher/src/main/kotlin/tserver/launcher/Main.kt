package tserver.launcher

import tserver.game.OperationResult
import tserver.game.OperationResult.Rejected
import tserver.game.OperationResult.Accepted


import tserver.headless.official115.Official115Adapter
import tserver.runtime.GameSession
import kotlin.system.exitProcess
import java.util.concurrent.CountDownLatch

fun main() {
    // 先让引擎进程使用独立的真实工作目录，避免官方相对路径落入项目或玩家安装目录。
    EngineProcess.startIfConfigured()?.let { exitProcess(it) }
    exitProcess(runServer())
}

private fun runServer(): Int {
    // 解析引擎目录然后创建 适配器.
    val adapter = Official115Adapter(EngineDirectory.resolve())
    // 将适配器的能力接口交给游戏会话, 创建会话对象.
    val session = GameSession(adapter.ports())
    val shutdown = Thread({
        println("TServer 关闭= ${session.destroy()}")
    }, "tserver-shutdown")
    Runtime.getRuntime().addShutdownHook(shutdown)
    var exitCode = 0
    try {
        println("TServer 阶段= ${session.phase()}")
        val load: OperationResult = session.load()
        println("TServer 加载= $load phase=${session.phase()}")

        when (load) {
            // 拒绝启动
            is Rejected -> {
                println("Start is Rejected! 拒绝启动!")
                exitCode = 1
            }
            // 允许启动
            is Accepted -> {
                println("Start is Accepted! 允许启动!")
                // 创建战役室, 开放连接( 不是公开房间 )
                val opened = session.openLobby()
                println("TServer 开房= $opened phase=${session.phase()}")
                if (opened is Rejected) exitCode = 1
                else if (System.getenv("TSERVER_ONCE") != "1") {
                    println("战役室已开放，按 Ctrl+C 停止服务端。")
                    CountDownLatch(1).await()
                }
            }
        }
    } finally {
        // main 正常结束或提前 return 时，都释放初始化线程和类加载器。
        val cleanup = session.destroy()
        println("TServer 清理= $cleanup")
        if (cleanup is Rejected) exitCode = 1
        try { Runtime.getRuntime().removeShutdownHook(shutdown) } catch (_: IllegalStateException) { }
    }
    return exitCode
}

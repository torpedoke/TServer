package example.plugin

import tserver.api.Plugin
import tserver.api.PluginContext
import tserver.api.io.*
import java.util.concurrent.CountDownLatch

class AsyncFixturePlugin : Plugin {
    override fun onEnable(context: PluginContext) {
        val target = (context.io.targets.currentRoom() as CallbackTargetResult.Captured).target
        context.io.submit(sink = target.sink { System.setProperty("tserver.test.async.callback", "unexpected") }, work = IoWork {
            (System.getProperties()["tserver.test.async.entered"] as CountDownLatch).countDown()
            (System.getProperties()["tserver.test.async.release"] as CountDownLatch).await()
            val alive = javaClass.classLoader.getResourceAsStream("probe.txt")?.use { it.readAllBytes().isNotEmpty() } == true
            System.setProperty("tserver.test.async.loader", alive.toString())
            IoValue.Null
        })
    }
}

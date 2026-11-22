package tserver.plugins.entryflow

import tserver.api.io.IoValue
import tserver.room.PoolId
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.Properties

internal enum class EntryWaitStrategy { AUTO_REDIRECT, ANSWER_THEN_RECHECK }

internal data class EntryFlowConfig(
    val defaultPool: PoolId?,
    val strategy: EntryWaitStrategy = EntryWaitStrategy.AUTO_REDIRECT,
) {
    companion object {
        fun readFiles(directory: Path): IoValue.Array {
            val contents = mutableListOf<IoValue.Bytes>()
            for (name in listOf("deployment-defaults.properties", "entry-flow.properties")) {
                val bytes = try {
                    Files.newInputStream(directory.resolve(name)).use { it.readNBytes(16_385) }
                } catch (_: NoSuchFileException) {
                    continue
                }
                require(bytes.size <= 16_384) { "$name exceeds 16 KiB" }
                contents += IoValue.Bytes(bytes)
            }
            return IoValue.Array(contents)
        }

        fun parse(contents: IoValue): EntryFlowConfig {
            val values = Properties()
            for (file in (contents as IoValue.Array).values) {
                (file as IoValue.Bytes).value.inputStream().reader(Charsets.UTF_8).use(values::load)
            }
            require(values.stringPropertyNames().all { it == "routePool" || it == "entryStrategy" }) {
                "Entry flow settings support routePool and entryStrategy"
            }
            val pool = values.getProperty("routePool", "").trim().takeIf { it.isNotEmpty() }?.let(::PoolId)
            val strategy = EntryWaitStrategy.valueOf(values.getProperty("entryStrategy", "AUTO_REDIRECT").trim())
            return EntryFlowConfig(pool, strategy)
        }
    }
}

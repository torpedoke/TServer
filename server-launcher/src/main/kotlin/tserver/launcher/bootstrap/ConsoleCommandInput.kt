package tserver.launcher.bootstrap

import java.io.Reader
import java.util.concurrent.ArrayBlockingQueue
import tserver.runtime.command.CommandScope

internal data class ConsoleLine(val text: String, val scope: CommandScope?)

/** 控制台标准输入不带前缀；可选兼容前缀可替换或禁用，参数原文留给统一解析器校验。 */
internal fun consoleCommandText(text: String, prefixes: List<String> = listOf(".", "/")): String {
    require(prefixes.all { it.isNotBlank() && it.none { c -> c.isWhitespace() || c.isISOControl() } })
    val input = text.trimStart(' ', '\t')
    val prefix = prefixes.sortedByDescending { it.length }.firstOrNull { input.startsWith(it) }
    return if (prefix == null) input else input.substring(prefix.length)
}

/** 仅收集输入；stdin 在引擎子进程中继承，父进程不竞争读取。 */
internal class ConsoleCommandInput(
    private val reader: Reader,
    private val scope: () -> CommandScope?,
    private val maxLength: Int = 1024,
    capacity: Int = 32,
    private val warn: (String) -> Unit = ::println,
) : AutoCloseable {
    private val lines = ArrayBlockingQueue<ConsoleLine>(capacity)
    @Volatile private var closed = false
    private val worker = Thread({ readLines() }, "tserver-console-input").apply { isDaemon = true }
    init { require(maxLength > 0) }
    fun start() { worker.start() }
    fun poll(): ConsoleLine? = lines.poll()

    internal fun readLines() {
        val line = StringBuilder()
        var overflow = false
        fun flush() {
            if (overflow) warn("控制台命令过长，已丢弃")
            else if (line.isNotBlank() && !lines.offer(ConsoleLine(line.toString(), scope()))) {
                warn("控制台输入队列已满，已丢弃该命令")
            }
            line.setLength(0)
            overflow = false
        }
        try {
            while (!closed) {
                val next = reader.read()
                if (next == -1) { if (line.isNotEmpty() || overflow) flush(); return }
                when (next.toChar()) {
                    '\n' -> flush()
                    '\r' -> Unit
                    else -> if (!overflow) {
                        if (line.length == maxLength) { overflow = true; line.setLength(0) }
                        else line.append(next.toChar())
                    }
                }
            }
        } catch (error: java.io.IOException) {
            if (!closed) warn("控制台输入已停止：${error.javaClass.simpleName}")
        }
    }

    override fun close() {
        closed = true
        lines.clear()
        worker.interrupt()
        // System.in 不保证可中断，不关闭共享流；守护线程不会阻碍 JVM 退出。
    }
}

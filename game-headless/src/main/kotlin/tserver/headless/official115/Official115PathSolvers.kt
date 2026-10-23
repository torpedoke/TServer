package tserver.headless.official115

import java.lang.reflect.Field

/** PC 1.15 寻路线程的终止适配，只在主游戏线程停止后使用。 */
internal class Official115PathSolvers private constructor(
    private val pathEngine: Field,
    private val solverList: Field,
    private val running: Field,
    private val wakeup: Field,
) {
    fun stop(engine: Any) {
        val paths = pathEngine.get(engine) ?: return
        val solvers = solverList.get(paths) as Iterable<*>
        for (solver in solvers) {
            if (solver == null) continue
            // o.run() 以 a 为循环条件，等待在 x 上；只 interrupt 会被官方捕获后继续等待。
            val monitor = wakeup.get(solver)
            synchronized(monitor) {
                running.setBoolean(solver, false)
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                (monitor as java.lang.Object).notifyAll()
            }
        }
    }

    companion object {
        fun inspect(loader: ClassLoader, engine: Class<*>): Official115PathSolvers {
            val paths = Class.forName("com.corrodinggames.rts.gameFramework.k.l", false, loader)
            val solver = Class.forName("com.corrodinggames.rts.gameFramework.k.o", false, loader)
            fun accessible(owner: Class<*>, name: String, type: Class<*>): Field =
                owner.getDeclaredField(name).apply {
                    require(this.type == type) { "寻路线程字段不匹配：$this" }
                    check(trySetAccessible())
                }
            return Official115PathSolvers(
                accessible(engine, "bU", paths),
                accessible(paths, "H", java.util.ArrayList::class.java),
                accessible(solver, "a", Boolean::class.javaPrimitiveType!!),
                accessible(solver, "x", Any::class.java),
            )
        }
    }
}

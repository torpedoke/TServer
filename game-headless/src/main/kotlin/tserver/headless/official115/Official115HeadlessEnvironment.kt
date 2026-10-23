package tserver.headless.official115

import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy

/**
 * 官方 PC 1.15 的无头环境。inspect 只解析结构；prepare 才执行初始化。
 * prepare 由 Adapter.load 在专用初始化线程执行；后续工厂调用也应复用该线程。
 */
internal class Official115HeadlessEnvironment private constructor(
    private val create: () -> Prepared,
) {
    fun prepare(): Prepared = create()

    /** 全部对象属于引擎加载器，不向 runtime 暴露。 */
    class Prepared(val context: Any, val view: Any, private val attachView: (Any) -> Unit) {
        fun attachTo(engine: Any) = attachView(engine)
    }

    companion object {
        fun inspect(loader: Official115ClassLoader, bindings: Official115Bindings): Official115HeadlessEnvironment {
            fun find(name: String) = Class.forName(name, false, loader)
            val engine = bindings.engineClass
            fun field(owner: Class<*>, name: String, type: Class<*>, static: Boolean): Field {
                val result = owner.getField(name)
                require(result.type == type && Modifier.isStatic(result.modifiers) == static &&
                    !Modifier.isFinal(result.modifiers)) { "无头字段签名不匹配：$result" }
                return result
            }

            val switches = mapOf(
                "aM" to true, "aO" to true, "aB" to true, "aU" to true,
                "bb" to false, "aX" to false, "aW" to false, "ay" to true,
            ).map { (name, value) -> field(engine, name, Boolean::class.javaPrimitiveType!!, true) to value }
            val platform = field(engine, "aQ", String::class.java, true)
            val version = field(engine, "dz", String::class.java, true)
            val graphics = field(engine, "bg", Class::class.java, true)
            val graphicsClass = find("com.corrodinggames.rts.gameFramework.m.z")
            graphicsClass.getConstructor()

            // 字段类型与空实现的继承关系也要检查，不能只检查类名存在。
            fun replacement(ownerName: String, name: String, implementation: String): Pair<Field, java.lang.reflect.Constructor<*>> {
                val owner = find(ownerName)
                val target = owner.getField(name)
                val concrete = find(implementation)
                require(Modifier.isStatic(target.modifiers) && !Modifier.isFinal(target.modifiers) &&
                    target.type.isAssignableFrom(concrete)) { "无头替代实现不兼容：$target" }
                return target to concrete.getConstructor()
            }
            val replacements = listOf(
                replacement("com.corrodinggames.rts.gameFramework.a.e", "c", "com.corrodinggames.rts.gameFramework.a.f"),
                replacement("com.corrodinggames.rts.gameFramework.am", "a", "com.corrodinggames.rts.gameFramework.av"),
                replacement("com.corrodinggames.rts.gameFramework.ac", "b", "com.corrodinggames.rts.gameFramework.ai"),
            )
            val contextClass = find("android.content.ServerContext")
            require(find("android.content.Context").isAssignableFrom(contextClass))
            val contextConstructor = contextClass.getConstructor()
            val looper = find("android.os.Looper")
            val getMainLooper = looper.getMethod("b")
            val prepareLooper = looper.getMethod("a")
            require(Modifier.isStatic(getMainLooper.modifiers) && getMainLooper.returnType == looper)
            require(Modifier.isStatic(prepareLooper.modifiers) && prepareLooper.returnType == Void.TYPE)

            val viewClass = find("com.corrodinggames.rts.appFramework.f")
            require(viewClass.isInterface)
            val renderer = find("com.corrodinggames.rts.gameFramework.m.n").getConstructor()
            val pointers = find("com.corrodinggames.rts.appFramework.m").getConstructor()
            require(viewClass.getMethod("b").returnType == Boolean::class.javaPrimitiveType)
            require(viewClass.getMethod("n").returnType == Boolean::class.javaPrimitiveType)
            require(viewClass.getMethod("b", Boolean::class.javaPrimitiveType).returnType.isAssignableFrom(renderer.declaringClass))
            require(viewClass.getMethod("k").returnType.isAssignableFrom(pointers.declaringClass))
            val viewA = field(engine, "ao", viewClass, false)
            val viewB = field(engine, "ap", viewClass, false)
            val stopped = field(engine, "aq", Boolean::class.javaPrimitiveType!!, false)

            return Official115HeadlessEnvironment {
                // 与工厂调用必须在同一初始化线程，不能把此动作当作纯结构检查。
                if (getMainLooper.invoke(null) == null) prepareLooper.invoke(null)
                switches.forEach { (target, value) -> target.set(null, value) }
                platform.set(null, "tserver-headless")
                version.set(null, System.getProperty("java.version"))
                graphics.set(null, graphicsClass)
                replacements.forEach { (target, constructor) -> target.set(null, constructor.newInstance()) }
                val context = contextConstructor.newInstance()
                val view = createView(viewClass, renderer.newInstance(), pointers.newInstance())
                Prepared(context, view) { instance ->
                    require(bindings.gameLogicClass.isInstance(instance)) { "非官方游戏引擎实例" }
                    viewA.set(instance, view)
                    viewB.set(instance, view)
                    stopped.set(instance, true)
                }
            }
        }

        internal fun createView(viewType: Class<*>, renderer: Any, pointers: Any): Any =
            Proxy.newProxyInstance(viewType.classLoader, arrayOf(viewType)) { proxy, method, args ->
                when {
                    method.declaringClass == Any::class.java -> when (method.name) {
                        "toString" -> "TServerHeadlessView"
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args?.get(0)
                        else -> error("未知 Object 方法：$method")
                    }
                    method.name in setOf("b", "n") && method.parameterCount == 0 && method.returnType == Boolean::class.javaPrimitiveType -> true
                    method.name == "b" && method.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType)) &&
                        method.returnType.isInstance(renderer) -> renderer
                    method.name == "k" && method.parameterCount == 0 && method.returnType.isInstance(pointers) -> pointers
                    method.returnType == Boolean::class.javaPrimitiveType -> false
                    method.returnType == Void.TYPE || !method.returnType.isPrimitive -> null
                    else -> error("未支持的视图方法：$method")
                }
            }
    }
}

package tserver.headless.official115

import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** 官方 PC 1.15 的入口绑定。只检查结构，不调用工厂或执行静态初始化。 */
internal class Official115Bindings private constructor(
    val engineClass: Class<*>,
    val gameLogicClass: Class<*>,
    val factory: Method,
    val singletonGetter: Method,
    val gameLogicConstructor: Constructor<*>,
) {
    companion object {
        fun inspect(loader: Official115ClassLoader): Official115Bindings {
            fun find(name: String): Class<*> = Class.forName(name, false, loader)

            // 名称与签名依据旧 Server 绑定表及官方 PC 1.15 类签名。
            val engine = find("com.corrodinggames.rts.gameFramework.l")
            val logic = find("com.corrodinggames.rts.game.i")
            val context = find("android.content.Context")
            val callback = find("com.corrodinggames.rts.gameFramework.n")
            require(Modifier.isAbstract(engine.modifiers)) { "官方引擎基类应为抽象类" }
            require(logic != engine && engine.isAssignableFrom(logic) &&
                !Modifier.isAbstract(logic.modifiers)
            ) { "官方游戏实现必须是引擎基类的具体子类" }

            val factory = engine.getDeclaredMethod("a", context, callback)
            val singleton = engine.getDeclaredMethod("B")
            for (method in listOf(factory, singleton)) {
                require(Modifier.isPublic(method.modifiers) && Modifier.isStatic(method.modifiers) &&
                    method.returnType == engine
                ) { "官方入口方法签名不匹配：$method" }
            }
            val constructor = logic.getConstructor(context)
            return Official115Bindings(engine, logic, factory, singleton, constructor)
        }
    }
}

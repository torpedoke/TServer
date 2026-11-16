package tserver.headless.official115

import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type

/** The small, per-adapter callback surface installed into the official network engine. */
internal interface Official115CallbackSink {
    fun beforeRegistration(connection: Any?, query: String?): String? = null
    fun beforeRegistrationExisting(connection: Any?, query: String?, existingPlayer: Any?): String? = beforeRegistration(connection, query)
    fun controller(connection: Any?): Boolean
    fun chat(connection: Any?, first: String?, second: String?): Boolean
    fun startSucceeded()
    /** Dedicated map load failed after native acceptance; this never means safe in-place recovery. */
    fun startFailed(attempt: tserver.game.MatchStartAttempt) {}
    /** 官方注册完成；previousName 只用于提示，不能据此认领旧连接。 */
    fun playerRegistered(connection: Any?, name: String?, previousName: String?) {}
    /** 官方连接已关闭；名字可能已经不存在，身份必须由连接对象解析。 */
    fun connectionClosed(connection: Any?, name: String?) {}
}

/**
 * Generates only the adapter-owned subclass of official `j.ac`.
 * No official game type appears in this module's signatures; all such types are
 * resolved by the isolated game class loader at runtime.
 */
internal object Official115NetworkCallbacks {
    private const val GENERATED_NAME = "tserver.headless.official115.GeneratedNetworkCallbacks"
    private const val SINK_FIELD = "sink"

    fun create(loader: ClassLoader, callbacksType: Class<*>, sink: Official115CallbackSink): Any {
        require(!java.lang.reflect.Modifier.isFinal(callbacksType.modifiers)) {
            "官方 NetworkCallbacks 不可继承：$callbacksType"
        }
        val ctor = callbacksType.getDeclaredConstructor()
        require(!java.lang.reflect.Modifier.isPrivate(ctor.modifiers)) {
            "官方 NetworkCallbacks 没有可用无参构造器：$callbacksType"
        }
        val connection = callbacksType.classLoader.loadClass("com.corrodinggames.rts.gameFramework.j.c")
        val player = callbacksType.classLoader.loadClass("com.corrodinggames.rts.game.e")
        fun check(name: String, vararg parameters: Class<*>) = callbacksType.getMethod(name, *parameters).also {
            require(java.lang.reflect.Modifier.isPublic(it.modifiers)) { "官方回调方法不可见：$it" }
        }
        require(check("a", connection).returnType == Boolean::class.javaPrimitiveType)
        require(check("b", connection).returnType == Boolean::class.javaPrimitiveType)
        require(check("a", connection, String::class.java, String::class.java).returnType == Boolean::class.javaPrimitiveType)
        require(check("b").returnType == Void.TYPE)
        require(check("c", connection, String::class.java, String::class.java).returnType == Void.TYPE)
        require(check("b", connection, String::class.java).returnType == Void.TYPE)
        require(check("a", connection, String::class.java, Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!, String::class.java, player).returnType == String::class.java)
        val generatedLoader = GeneratedLoader(loader)
        val bytes = bytecode(callbacksType)
        val generated = generatedLoader.define(GENERATED_NAME, bytes)
        return generated.getConstructor(Official115CallbackSink::class.java).newInstance(sink)
    }

    private fun bytecode(callbacksType: Class<*>): ByteArray {
        val superName = Type.getInternalName(callbacksType)
        val sinkName = Type.getInternalName(Official115CallbackSink::class.java)
        val generatedName = GENERATED_NAME.replace('.', '/')
        val callbackConnection = callbacksType.classLoader.loadClass(
            "com.corrodinggames.rts.gameFramework.j.c"
        )
        val connectionDescriptor = Type.getDescriptor(callbackConnection)
        val writer = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS)
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER, generatedName, null, superName, null)
        writer.visitField(Opcodes.ACC_PRIVATE, SINK_FIELD, "L$sinkName;", null, null).visitEnd()

        method(writer, "<init>", "(L$sinkName;)V") {
            aload(0)
            invokespecial(superName, "<init>", "()V")
            aload(0)
            aload(1)
            putfield(generatedName, SINK_FIELD, "L$sinkName;")
            vreturn()
        }
        method(writer, "a", "($connectionDescriptor)Z") {
            // G/proxy identity is deliberately disabled for a dedicated server.
            iconst(0)
            ireturn()
        }
        method(writer, "b", "($connectionDescriptor)Z") {
            aload(0)
            getfield(generatedName, SINK_FIELD, "L$sinkName;")
            aload(1)
            invokeinterface(sinkName, "controller", "(Ljava/lang/Object;)Z")
            ireturn()
        }
        method(writer, "a", "(${connectionDescriptor}Ljava/lang/String;Ljava/lang/String;)Z") {
            aload(0)
            getfield(generatedName, SINK_FIELD, "L$sinkName;")
            aload(1)
            aload(2)
            aload(3)
            invokeinterface(sinkName, "chat", "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)Z")
            ireturn()
        }
        val player = callbacksType.classLoader.loadClass("com.corrodinggames.rts.game.e")
        val registration = callbacksType.getMethod("a", callbackConnection, String::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java, player)
        method(writer, "a", Type.getMethodDescriptor(registration)) {
            aload(0)
            getfield(generatedName, SINK_FIELD, "L$sinkName;")
            aload(1)
            aload(1)
            getfield(Type.getInternalName(callbackConnection), "o", "Ljava/lang/String;")
            aload(6)
            invokeinterface(sinkName, "beforeRegistrationExisting", "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/Object;)Ljava/lang/String;")
            visitInsn(Opcodes.ARETURN)
        }
        method(writer, "b", "()V") {
            aload(0)
            getfield(generatedName, SINK_FIELD, "L$sinkName;")
            invokeinterface(sinkName, "startSucceeded", "()V")
            vreturn()
        }
        method(writer, "c", "($connectionDescriptor${Type.getDescriptor(String::class.java)}${Type.getDescriptor(String::class.java)})V") {
            aload(0)
            getfield(generatedName, SINK_FIELD, "L$sinkName;")
            aload(1)
            aload(2)
            aload(3)
            invokeinterface(sinkName, "playerRegistered", "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)V")
            vreturn()
        }
        method(writer, "b", "($connectionDescriptor${Type.getDescriptor(String::class.java)})V") {
            aload(0)
            getfield(generatedName, SINK_FIELD, "L$sinkName;")
            aload(1)
            aload(2)
            invokeinterface(sinkName, "connectionClosed", "(Ljava/lang/Object;Ljava/lang/String;)V")
            vreturn()
        }
        writer.visitEnd()
        return writer.toByteArray()
    }

    private fun method(writer: ClassWriter, name: String, descriptor: String, body: MethodVisitor.() -> Unit) {
        val visitor = writer.visitMethod(Opcodes.ACC_PUBLIC, name, descriptor, null, null)
        visitor.visitCode()
        visitor.body()
        visitor.visitMaxs(0, 0)
        visitor.visitEnd()
    }

    private fun MethodVisitor.aload(index: Int) = visitVarInsn(Opcodes.ALOAD, index)
    private fun MethodVisitor.ireturn() = visitInsn(Opcodes.IRETURN)
    private fun MethodVisitor.vreturn() = visitInsn(Opcodes.RETURN)
    private fun MethodVisitor.iconst(value: Int) = visitInsn(
        when (value) {
            0 -> Opcodes.ICONST_0
            1 -> Opcodes.ICONST_1
            else -> error("unsupported constant: $value")
        }
    )
    private fun MethodVisitor.invokespecial(owner: String, name: String, descriptor: String) =
        visitMethodInsn(Opcodes.INVOKESPECIAL, owner, name, descriptor, false)
    private fun MethodVisitor.invokeinterface(owner: String, name: String, descriptor: String) =
        visitMethodInsn(Opcodes.INVOKEINTERFACE, owner, name, descriptor, true)
    private fun MethodVisitor.getfield(owner: String, name: String, descriptor: String) =
        visitFieldInsn(Opcodes.GETFIELD, owner, name, descriptor)
    private fun MethodVisitor.putfield(owner: String, name: String, descriptor: String) =
        visitFieldInsn(Opcodes.PUTFIELD, owner, name, descriptor)

    private class GeneratedLoader(parent: ClassLoader) : ClassLoader(parent) {
        fun define(name: String, bytes: ByteArray): Class<*> = defineClass(name, bytes, 0, bytes.size)
    }
}

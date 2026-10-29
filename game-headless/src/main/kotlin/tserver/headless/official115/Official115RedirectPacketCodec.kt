package tserver.headless.official115

/** Official PC 1.15 packet writer; the address has already been structurally validated. */
internal class Official115RedirectPacketCodec(loader: ClassLoader) {
    private val writerType = Class.forName("com.corrodinggames.rts.gameFramework.j.as", false, loader)
    private val constructor = writerType.getConstructor()
    private val byte = writerType.getMethod("c", Int::class.javaPrimitiveType)
    private val int = writerType.getMethod("a", Int::class.javaPrimitiveType)
    private val boolean = writerType.getMethod("a", Boolean::class.javaPrimitiveType)
    private val utf = writerType.getMethod("c", String::class.java)
    private val finish = writerType.getMethod("b", Int::class.javaPrimitiveType)

    fun encode(address: String): Any {
        val writer = constructor.newInstance()
        byte.invoke(writer, 0)
        int.invoke(writer, 3)
        boolean.invoke(writer, false)
        int.invoke(writer, 1)
        utf.invoke(writer, address)
        return finish.invoke(writer, 178)
    }
}

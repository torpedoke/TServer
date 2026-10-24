package tserver.headless.official115

/** Narrow PC 1.15 chat-141 encoder using the official packet writer, not a replacement protocol. */
internal class Official115ChatPacketCodec(loader: ClassLoader, connectionType: Class<*>) {
    private val writerType = Class.forName("com.corrodinggames.rts.gameFramework.j.as", false, loader)
    private val packetType = Class.forName("com.corrodinggames.rts.gameFramework.j.au", false, loader)
    private val constructor = writerType.getConstructor()
    private val writeText = writerType.getMethod("c", String::class.java)
    private val writeByte = writerType.getMethod("c", Int::class.javaPrimitiveType)
    private val writeNullableSender = writerType.getMethod("b", String::class.java)
    private val writeSourceConnection = writerType.getMethod("a", connectionType)
    private val writeColor = writerType.getMethod("a", Int::class.javaPrimitiveType)
    private val finish = writerType.getMethod("b", Int::class.javaPrimitiveType)

    fun encode(text: String, sender: String?, colorIndex: Int): Any {
        val writer = constructor.newInstance()
        // PC 1.15's official five-argument chat method writes precisely this payload sequence.
        writeText.invoke(writer, text)
        writeByte.invoke(writer, 3)
        writeNullableSender.invoke(writer, sender)
        writeSourceConnection.invoke(writer, null)
        writeColor.invoke(writer, colorIndex)
        return finish.invoke(writer, 141)
    }

    fun packetClass(): Class<*> = packetType
}

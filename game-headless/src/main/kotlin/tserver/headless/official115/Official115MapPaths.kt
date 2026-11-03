package tserver.headless.official115

import java.nio.file.Path

/** Keep filesystem paths separate from the slash-normalized catalogue/protocol IDs. */
internal object Official115MapPaths {
    /**
     * Official 1.15 e.c.c(String) recognizes a Windows drive only by splitting on '\'.
     * Turning D:\maps\x.tmx into D:/maps/x.tmx makes it an asset path, so both the
     * outgoing custom-map stream and the simulation loader fail to find a real file.
     * The source must already have passed mapSource's real-root containment check.
     * Native Path spelling also preserves POSIX absolute paths and Windows UNC paths.
     */
    fun customFile(source: Path): String {
        require(source.isAbsolute) { "Custom map source must be an absolute verified file" }
        return source.toString()
    }
}

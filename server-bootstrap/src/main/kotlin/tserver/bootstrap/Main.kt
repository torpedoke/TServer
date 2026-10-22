package tserver.bootstrap

import tserver.headless.Official115Adapter
import tserver.runtime.GameSession

fun main() {
    val session = GameSession(Official115Adapter().ports())
    println("TServer phase=${session.phase()}")
}

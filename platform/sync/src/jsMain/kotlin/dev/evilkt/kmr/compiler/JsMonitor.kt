package dev.evilkt.kmr.compiler

// Only for objects confined to a single JS execution thread.
actual fun <T> withMonitor(owner: Any, action: () -> T): T = action()

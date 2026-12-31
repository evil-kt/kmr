package dev.evilkt.kmr.compiler

// This consumer owns its sessions on a single JavaScript thread.
actual fun <T> withMonitor(owner: Any, action: () -> T): T = action()

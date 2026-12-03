package dev.codeoss.android

/** What the Node.js server inside the app is doing. The UI shows one screen per state. */
sealed interface ServerState {
    data object Idle : ServerState
    data class Installing(val label: String, val fraction: Float) : ServerState
    data object Starting : ServerState
    data class Ready(val port: Int, val token: String) : ServerState
    data class Failed(val message: String, val log: String) : ServerState
}

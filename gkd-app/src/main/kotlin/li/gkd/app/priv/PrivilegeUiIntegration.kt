package li.gkd.app.priv

import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import li.gkd.app.appScope
import li.gkd.app.priv.shizuku.GkdShizukuExternalStartProvider
import priv.kit.core.Privilege
import priv.kit.ui.PrivilegeUi
import priv.kit.ui.PrivilegeUiConfig

enum class PrivilegeServiceStatus {
    Connecting,
    Connected,
    Disconnected,
    DisconnectedDesired,
}

internal fun <S : Any> resolvePrivilegeServiceStatus(
    server: S?,
    contextServer: S?,
    failedServer: S?,
    desired: Boolean,
): PrivilegeServiceStatus = when {
    server != null && server == contextServer -> PrivilegeServiceStatus.Connected
    // Binding (including its short retry) must not flash a connection-lost notification.
    server != null && server != failedServer -> PrivilegeServiceStatus.Connecting
    desired -> PrivilegeServiceStatus.DisconnectedDesired
    else -> PrivilegeServiceStatus.Disconnected
}

val privilegeServiceStatusFlow by lazy {
    val serverState = Privilege.serverState
    val desiredEnabled = PrivilegeUi.desiredEnabled
    combine(serverState, privilegeContextFlow, failedPrivilegeServer, desiredEnabled) { server, context, failed, desired ->
        resolvePrivilegeServiceStatus(server, context?.serverInfo, failed, desired)
    }.stateIn(
        appScope,
        SharingStarted.Eagerly,
        resolvePrivilegeServiceStatus(
            serverState.value, privilegeContextFlow.value?.serverInfo, failedPrivilegeServer.value, desiredEnabled.value,
        ),
    )
}

val gkdPrivilegeUiConfig: PrivilegeUiConfig by lazy {
    PrivilegeUiConfig(
        externalStartProviders = listOf(
            GkdShizukuExternalStartProvider,
        ),
    )
}

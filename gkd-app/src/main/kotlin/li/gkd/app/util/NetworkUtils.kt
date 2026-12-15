package li.gkd.app.util

import kotlinx.coroutines.CancellationException
import li.gkd.app.text.UiStrings
import li.gkd.app.ui.share.logUiError
import li.gkd.app.ui.share.safeUiErrorMessage
import li.gkd.app.util.ToastUtils.toast

import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.URI

object NetworkUtils {
    fun isLocalNetworkUrl(url: String): Boolean {
        val host = runCatching { URI(url).host }
            .getOrNull()
            ?.removePrefix("[")
            ?.removeSuffix("]")
            ?.substringBefore('%')
            ?.trimEnd('.')
            ?.lowercase()
            ?: return false
        if (isNumericIpv4Shorthand(host)) return false
        if (
            host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".lan") ||
            host.endsWith(".home.arpa") ||
            ('.' !in host && ':' !in host)
        ) {
            return true
        }
        val ipv4Parts = host.split('.')
        if (ipv4Parts.size == 4) {
            val octets = ipv4Parts.map { part ->
                part.toIntOrNull()?.takeIf { it in 0..255 } ?: return false
            }
            return octets[0] == 0 ||
                    octets[0] == 10 ||
                    octets[0] == 127 ||
                    (octets[0] == 169 && octets[1] == 254) ||
                    (octets[0] == 172 && octets[1] in 16..31) ||
                    (octets[0] == 192 && octets[1] == 168)
        }
        if (':' !in host) return false
        val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        return address.isAnyLocalAddress ||
                address.isLoopbackAddress ||
                address.isLinkLocalAddress ||
                address.isSiteLocalAddress ||
                (address is Inet6Address && (address.address[0].toInt() and 0xfe) == 0xfc)
    }

    private fun isNumericIpv4Shorthand(host: String): Boolean =
        host.all { it in '0'..'9' } ||
                (host.startsWith("0x", ignoreCase = true) &&
                        host.length > 2 &&
                        host.drop(2).all { it.digitToIntOrNull(16) != null })

    fun getIpAddressInLocalNetwork(): List<String> {
        val networkInterfaces = try {
            NetworkInterface.getNetworkInterfaces().asSequence()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logUiError("enumerate local interfaces", e)
            toast(UiStrings.network_host_failed_prefix + safeUiErrorMessage(e, UiStrings.network_unavailable))
            return emptyList()
        }
        val localAddresses = networkInterfaces.flatMap {
            it.inetAddresses.asSequence().filter { inetAddress ->
                inetAddress.isSiteLocalAddress && !(inetAddress.hostAddress?.contains(":")
                    ?: false) && inetAddress.hostAddress != "127.0.0.1"
            }.map { inetAddress -> inetAddress.hostAddress }
        }
        return localAddresses.toList()
    }

    fun isPortAvailable(port: Int): Boolean {
        var serverSocket: ServerSocket? = null
        return try {
            serverSocket = ServerSocket(port)
            serverSocket.reuseAddress = true
            true
        } catch (_: Exception) {
            false
        } finally {
            serverSocket?.close()
        }
    }
}

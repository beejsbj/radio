package dev.burooj.cockpitradio.termux

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Returns loopback addresses first, followed by the phone's own current addresses (Wi-Fi IPv4
 * prioritized because Termux `sshd` on the S10 binds to `wlan0`).
 */
@Singleton
class AndroidTermuxAddressProvider
    @Inject
    constructor() : TermuxAddressProvider {
        override fun candidateHosts(): List<String> {
            val wlanIpv4 = mutableListOf<String>()
            val otherIpv4 = mutableListOf<String>()
            val ipv6 = mutableListOf<String>()
            runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    val isWlan = iface.name.startsWith("wlan") || iface.name.startsWith("swlan")
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isAnyLocalAddress) continue
                        val raw = addr.hostAddress?.substringBefore('%') ?: continue
                        when (addr) {
                            is Inet4Address -> if (isWlan) wlanIpv4 += raw else otherIpv4 += raw
                            is Inet6Address -> ipv6 += raw
                        }
                    }
                }
            }
            return (listOf("127.0.0.1", "::1") + wlanIpv4 + otherIpv4 + ipv6).distinct()
        }
    }

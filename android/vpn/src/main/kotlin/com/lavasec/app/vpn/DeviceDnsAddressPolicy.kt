package com.lavasec.app.vpn

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Collections

/** Stable selection policy for the resolver addresses supplied by the selected network. */
object DeviceDnsAddressPolicy {
    private const val MAX_SERVERS = 8
    private val wellKnownNat64Prefix = byteArrayOf(
        0x00, 0x64, 0xff.toByte(), 0x9b.toByte(), 0, 0, 0, 0, 0, 0, 0, 0,
    )

    fun select(addresses: List<InetAddress>, isCellular: Boolean): List<InetAddress> {
        val unique = LinkedHashMap<List<Byte>, InetAddress>()
        addresses.forEach { address ->
            if (isUsable(address)) unique.putIfAbsent(address.address.toList(), address)
        }
        val first = if (isCellular) Inet6Address::class.java else Inet4Address::class.java
        val second = if (isCellular) Inet4Address::class.java else Inet6Address::class.java
        return Collections.unmodifiableList(
            (unique.values.filter { first.isInstance(it) } + unique.values.filter { second.isInstance(it) })
                .take(MAX_SERVERS),
        )
    }

    // A cellular network advertising only IPv6 DNS is a hint, never a proof of
    // reachability. Try one native IPv6 literal first and retain all other peers
    // in order, including IPv4 for translation or fallback. Do not change the
    // stored resolver identity, add addresses, or reorder OS hostname lookups.
    internal fun bootstrapOrder(
        addresses: List<InetAddress>,
        isCellular: Boolean,
        networkDns: List<InetAddress>,
    ): List<InetAddress> {
        if (!isCellular || addresses.firstOrNull() !is Inet4Address ||
            networkDns.none { it is Inet6Address && isUsable(it) } ||
            networkDns.any { it is Inet4Address && isUsable(it) }) return addresses
        val first = addresses.indexOfFirst { it is Inet6Address && isUsable(it) }
        if (first < 1) return addresses
        return Collections.unmodifiableList(addresses.toMutableList().apply { add(0, removeAt(first)) })
    }

    fun isUsable(address: InetAddress): Boolean = when (address) {
        is Inet4Address -> isUsableIpv4(address.address)
        is Inet6Address -> isUsableIpv6(address)
        else -> false
    }

    private fun isUsableIpv4(bytes: ByteArray): Boolean {
        val first = bytes[0].toInt() and 0xff
        val second = bytes[1].toInt() and 0xff
        return first != 0 && first != 127 && !(first == 169 && second == 254) &&
            first !in 224..239 && !bytes.all { (it.toInt() and 0xff) == 255 }
    }

    private fun isUsableIpv6(address: Inet6Address): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress || address.isMulticastAddress) {
            return false
        }
        val bytes = address.address
        return !bytes.copyOfRange(0, 12).contentEquals(wellKnownNat64Prefix) ||
            isUsableIpv4(bytes.copyOfRange(12, 16))
    }
}

package app.ft.iccoa

import java.net.Inet4Address
import java.net.InetAddress

/** Derives and validates the head-unit peer IPv4 gateway address from Android DHCP info. */
internal object IccoaWifiGateway {
    /**
     * Extracts the peer gateway [Inet4Address] if it is a valid unicast host in the same
     * IPv4 subnet as [local], or returns `null` if the DHCP metadata is inconsistent or invalid.
     *
     * Android `DhcpInfo` stores IPv4 integers in little-endian byte order.
     */
    fun fromDhcp(local: Inet4Address, prefix: Int, dhcpAddress: Int, dhcpGateway: Int): Inet4Address? {
        fun address(value: Int) = ByteArray(4) { (value ushr (it * 8)).toByte() }
        fun number(bytes: ByteArray) = bytes.fold(0L) { result, byte -> (result shl 8) or (byte.toLong() and 255) }
        // Ensure prefix is usable for subnet math and DhcpInfo matches the selected local IPv4 interface.
        if (prefix !in 1..31 || !local.address.contentEquals(address(dhcpAddress))) return null
        val peer = InetAddress.getByAddress(address(dhcpGateway)) as Inet4Address
        val first = peer.address[0].toInt() and 255
        // Accept only Class A/B/C unicast addresses (1..223) and exclude loopback or self.
        if (first !in 1..223 || peer.isLoopbackAddress || peer == local) return null
        val mask = (0xffffffffL shl (32 - prefix)) and 0xffffffffL
        val host = number(local.address)
        val gateway = number(peer.address)
        // Verify peer shares the same subnet and (except for /31 point-to-point) is not network or broadcast.
        if ((host and mask) != (gateway and mask)) return null
        if (prefix < 31 && ((gateway and mask) == gateway || (gateway or mask) == 0xffffffffL)) return null
        return peer
    }
}

package app.ft.carlife

import kotlin.math.abs

/**
 * Matching heuristics for pairing a Bluetooth-discovered head unit with a Wi-Fi Direct peer.
 */
object CarMatch {
    /** Reason a Wi-Fi Direct peer was matched to the target car. */
    enum class Why { NAME, ADDRESS, NAMELESS_GROUP }

    /** Only exact observed addresses or a fresh Bluetooth announcement may match a remembered car. */
    fun known(peers: List<CarFinder.Peer>, announcedName: String, wifiAddress: String): CarFinder.Peer? {
        if (wifiAddress.isNotBlank()) peers.singleOrNull { it.address.equals(wifiAddress, true) }?.let { return it }
        val name = announcedName.trim()
        return if (name.isEmpty()) null else peers.singleOrNull { it.name.equals(name, true) }
    }

    /**
     * Selects the best matching Wi-Fi Direct peer from [peers] using [want] (announced P2P name)
     * and [carBluetooth] (the car's Bluetooth MAC), returning the peer and match reason or `null`.
     */
    fun pick(peers: List<CarFinder.Peer>, want: String, carBluetooth: String): Pair<CarFinder.Peer, Why>? {
        val w = want.trim()
        val byName = if (w.isNotEmpty()) peers.firstOrNull { it.name.equals(w, true) || (it.name.isNotBlank() && it.name.contains(w, true)) }
            else peers.firstOrNull { it.name.contains("carlife", true) }
        if (byName != null) return byName to Why.NAME
        if (carBluetooth.isNotBlank()) peers.firstOrNull { sameRadio(it.address, carBluetooth) }?.let { return it to Why.ADDRESS }
        // Some head units advertise an empty device name while already acting as a P2P Group Owner.
        if (w.isNotEmpty()) {
            val nameless = peers.filter { it.groupOwner && it.name.isBlank() }
            if (nameless.size == 1) return nameless[0] to Why.NAMELESS_GROUP
        }
        return null
    }

    /**
     * Returns `true` when [wifi] and [bluetooth] MAC addresses likely belong to the same combo
     * Wi-Fi/BT chip: identical OUI (ignoring the locally-administered bit `0x02`) and NIC octets within ±3.
     */
    fun sameRadio(wifi: String, bluetooth: String): Boolean {
        val a = mac(wifi) ?: return false
        val b = mac(bluetooth) ?: return false
        if ((a[0] and 0xFD) != (b[0] and 0xFD) || a[1] != b[1] || a[2] != b[2]) return false
        val na = (a[3] shl 16) or (a[4] shl 8) or a[5]
        val nb = (b[3] shl 16) or (b[4] shl 8) or b[5]
        return abs(na - nb) <= 3
    }

    private fun mac(s: String): IntArray? {
        val parts = s.trim().split(':', '-')
        if (parts.size != 6) return null
        val out = IntArray(6)
        for (i in 0 until 6) out[i] = parts[i].toIntOrNull(16)?.takeIf { it in 0..255 } ?: return null
        return out
    }
}

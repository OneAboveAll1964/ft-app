package app.ft.carlife

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.isNull
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockStatic
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections
import java.util.Enumeration

class CarLifeNetworkTest {
    @Test fun nonWifiTetheringDoesNotProvideAHotspotAddress() {
        val context = tetheringContext("rndis0", "bnep0")
        val usb = network("rndis0", "192.168.42.1")
        val bluetooth = network("bnep0", "192.168.44.1")
        mockStatic(NetworkInterface::class.java).use { interfaces ->
            interfaces.`when`<Enumeration<NetworkInterface>> { NetworkInterface.getNetworkInterfaces() }
                .thenAnswer { Collections.enumeration(listOf(usb, bluetooth)) }
            assertNull(NetUtil.hotspotIpv4(context))
        }
    }

    @Test fun wifiHotspotIsDetectedAlongsideUsbTethering() {
        val context = tetheringContext("rndis0", "wlan0")
        val usb = network("rndis0", "192.168.42.1")
        val wifi = network("wlan0", "192.168.43.1")
        mockStatic(NetworkInterface::class.java).use { interfaces ->
            interfaces.`when`<Enumeration<NetworkInterface>> { NetworkInterface.getNetworkInterfaces() }
                .thenAnswer { Collections.enumeration(listOf(usb, wifi)) }
            assertEquals("192.168.43.1", NetUtil.hotspotIpv4(context))
        }
    }

    @Test fun aConfirmedInterfaceNeverFallsBackToAnUnrelatedP2pNetwork() {
        val foreign = network("p2p-foreign", "192.168.50.25")
        mockStatic(NetworkInterface::class.java).use { interfaces ->
            interfaces.`when`<Enumeration<NetworkInterface>> { NetworkInterface.getNetworkInterfaces() }
                .thenAnswer { Collections.enumeration(listOf(foreign)) }
            assertNull(NetUtil.wifiDirectIpv4("p2p-car"))
            assertNull(NetUtil.wifiDirectIpv4(null))
            assertNull(NetUtil.wifiDirectIpv4(""))
        }
    }

    @Test fun onlyTheConfirmedGroupsInterfaceProvidesTheCarAddress() {
        val foreign = network("p2p-foreign", "192.168.50.25")
        val car = network("p2p-car", "192.168.49.25")
        mockStatic(NetworkInterface::class.java).use { interfaces ->
            interfaces.`when`<Enumeration<NetworkInterface>> { NetworkInterface.getNetworkInterfaces() }
                .thenAnswer { Collections.enumeration(listOf(foreign, car)) }
            assertEquals("192.168.49.25", NetUtil.wifiDirectIpv4("p2p-car"))
        }
    }

    private fun tetheringContext(vararg interfaceNames: String): Context {
        val tethering = mock(Intent::class.java)
        `when`(tethering.getStringArrayListExtra("tetherArray")).thenReturn(arrayListOf(*interfaceNames))
        return mock(Context::class.java).also {
            `when`(it.registerReceiver(isNull(), any(IntentFilter::class.java))).thenReturn(null, tethering)
        }
    }

    private fun network(name: String, address: String): NetworkInterface =
        mock(NetworkInterface::class.java).also {
            `when`(it.name).thenReturn(name)
            `when`(it.isUp).thenReturn(true)
            `when`(it.inetAddresses).thenAnswer { Collections.enumeration(listOf(InetAddress.getByName(address))) }
        }
}

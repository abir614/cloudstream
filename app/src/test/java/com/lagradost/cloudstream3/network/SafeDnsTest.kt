package com.lagradost.cloudstream3.network

import com.lagradost.cloudstream3.network.SafeDns.Companion.isBlocked
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class SafeDnsTest {

    @Test
    fun `test isBlocked blocks private loopback link-local and cloud metadata IPs`() {
        // Loopback
        assertTrue(InetAddress.getByName("127.0.0.1").isBlocked())
        assertTrue(InetAddress.getByName("127.1.2.3").isBlocked())
        assertTrue(InetAddress.getByName("::1").isBlocked())

        // RFC 1918 Private IP Ranges
        assertTrue(InetAddress.getByName("10.0.0.1").isBlocked())
        assertTrue(InetAddress.getByName("10.255.255.255").isBlocked())
        assertTrue(InetAddress.getByName("172.16.0.1").isBlocked())
        assertTrue(InetAddress.getByName("172.31.255.255").isBlocked())
        assertTrue(InetAddress.getByName("192.168.0.1").isBlocked())
        assertTrue(InetAddress.getByName("192.168.1.254").isBlocked())

        // Cloud Metadata & Link-Local
        assertTrue(InetAddress.getByName("169.254.169.254").isBlocked())
        assertTrue(InetAddress.getByName("169.254.1.1").isBlocked())

        // Special IPv4 ranges (0.0.0.0/8, CGNAT 100.64.0.0/10, Multicast/Reserved 240.0.0.0/4)
        assertTrue(InetAddress.getByName("0.0.0.0").isBlocked())
        assertTrue(InetAddress.getByName("100.64.0.1").isBlocked())
        assertTrue(InetAddress.getByName("100.127.255.255").isBlocked())
        assertTrue(InetAddress.getByName("240.0.0.1").isBlocked())
        assertTrue(InetAddress.getByName("224.0.0.1").isBlocked()) // Multicast

        // IPv6 Unique Local Address (fc00::/7), NAT64 Local-Use (64:ff9b:1::/48),
        // 6to4 private (2002::/16), Teredo (2001::/32), Documentation (2001:db8::/32), Discard (100::/64)
        assertTrue(InetAddress.getByName("fc00::1").isBlocked())
        assertTrue(InetAddress.getByName("fd12:3456:789a::1").isBlocked())
        assertTrue(InetAddress.getByName("64:ff9b:1::1").isBlocked())
        assertTrue(InetAddress.getByName("2002:7f00:1::1").isBlocked())
        assertTrue(InetAddress.getByName("2001::1").isBlocked())
        assertTrue(InetAddress.getByName("2001:db8::1").isBlocked())
        assertTrue(InetAddress.getByName("100::1").isBlocked())

        // IETF special / TEST-NET / benchmarking IPv4 ranges
        assertTrue(InetAddress.getByName("192.0.2.1").isBlocked())
        assertTrue(InetAddress.getByName("198.18.0.1").isBlocked())
        assertTrue(InetAddress.getByName("198.51.100.1").isBlocked())
        assertTrue(InetAddress.getByName("203.0.113.1").isBlocked())

        // IPv4-mapped IPv6 blocked addresses (::ffff:w.x.y.z)
        assertTrue(InetAddress.getByName("::ffff:127.0.0.1").isBlocked())
        assertTrue(InetAddress.getByName("::ffff:192.168.1.1").isBlocked())
        assertTrue(InetAddress.getByName("::ffff:169.254.169.254").isBlocked())
        assertTrue(InetAddress.getByName("::ffff:10.0.0.1").isBlocked())

        // NAT64 Well-Known Prefix (64:ff9b::w.x.y.z)
        assertTrue(InetAddress.getByName("64:ff9b::127.0.0.1").isBlocked())
        assertTrue(InetAddress.getByName("64:ff9b::192.168.0.1").isBlocked())
        assertTrue(InetAddress.getByName("64:ff9b::169.254.169.254").isBlocked())
    }

    @Test
    fun `test isBlocked permits valid public Internet IPs`() {
        assertFalse(InetAddress.getByName("8.8.8.8").isBlocked())
        assertFalse(InetAddress.getByName("1.1.1.1").isBlocked())
        assertFalse(InetAddress.getByName("9.9.9.9").isBlocked())
        assertFalse(InetAddress.getByName("142.250.190.46").isBlocked())
        assertFalse(InetAddress.getByName("2606:4700:4700::1111").isBlocked())
        assertFalse(InetAddress.getByName("::ffff:8.8.8.8").isBlocked())
        assertFalse(InetAddress.getByName("64:ff9b::8.8.8.8").isBlocked())
    }

    @Test
    fun `test SafeDns throws UnknownHostException when all resolved addresses are blocked`() {
        val mockUpstream = Dns { hostname ->
            when (hostname) {
                "metadata.google.internal" -> listOf(InetAddress.getByName("169.254.169.254"))
                "internal.lan" -> listOf(InetAddress.getByName("192.168.1.100"))
                else -> emptyList()
            }
        }

        val safeDns = SafeDns(mockUpstream, allowLan = { false })

        var exceptionThrown = false
        try {
            safeDns.lookup("metadata.google.internal")
        } catch (e: UnknownHostException) {
            exceptionThrown = true
        }
        assertTrue(exceptionThrown)
    }

    @Test
    fun `test SafeDns filters blocked IPs and retains valid public IPs`() {
        val mockUpstream = Dns {
            listOf(
                InetAddress.getByName("127.0.0.1"),
                InetAddress.getByName("8.8.8.8")
            )
        }

        val safeDns = SafeDns(mockUpstream, allowLan = { false })
        val resolved = safeDns.lookup("dual-homed.example.com")
        assertEquals(1, resolved.size)
        assertEquals(InetAddress.getByName("8.8.8.8"), resolved[0])
    }

    @Test
    fun `test SafeDns permits LAN IPs when allowLan is true`() {
        val mockUpstream = Dns {
            listOf(InetAddress.getByName("192.168.1.50"))
        }

        val safeDns = SafeDns(mockUpstream, allowLan = { true })
        val resolved = safeDns.lookup("local-nas.lan")
        assertEquals(1, resolved.size)
        assertEquals(InetAddress.getByName("192.168.1.50"), resolved[0])
    }

    @Test
    fun `test mazeSubnetRotate preserves elements on single or empty list`() {
        val empty = emptyList<InetAddress>()
        assertEquals(empty, SafeDns.mazeSubnetRotate(empty))

        val single = listOf(InetAddress.getByName("8.8.8.8"))
        assertEquals(single, SafeDns.mazeSubnetRotate(single))
    }

    @Test
    fun `test mazeSubnetRotate preserves all elements across multiple subnets`() {
        val addresses = listOf(
            InetAddress.getByName("1.1.1.1"),
            InetAddress.getByName("1.1.1.2"),
            InetAddress.getByName("8.8.8.8"),
            InetAddress.getByName("8.8.4.4"),
            InetAddress.getByName("9.9.9.9"),
            InetAddress.getByName("2606:4700:4700::1111"),
            InetAddress.getByName("2606:4700:4700::1001")
        )

        val rotated = SafeDns.mazeSubnetRotate(addresses)
        assertEquals(addresses.size, rotated.size)
        assertEquals(addresses.toSet(), rotated.toSet())
    }

    @Test
    fun `test mazeSubnetRotate interleaves disparate subnets`() {
        val subnetA = listOf(
            InetAddress.getByName("1.1.1.1"),
            InetAddress.getByName("1.1.1.2")
        )
        val subnetB = listOf(
            InetAddress.getByName("8.8.8.1"),
            InetAddress.getByName("8.8.8.2")
        )
        val combined = subnetA + subnetB
        val rotated = SafeDns.mazeSubnetRotate(combined)

        assertEquals(4, rotated.size)
        assertEquals(combined.toSet(), rotated.toSet())
        val firstSubnet = listOf(rotated[0].address[0], rotated[0].address[1], rotated[0].address[2])
        val secondSubnet = listOf(rotated[1].address[0], rotated[1].address[1], rotated[1].address[2])
        assertFalse(firstSubnet == secondSubnet)
    }

    @Test
    fun `test orderByIpFamilyHealth handles no IPv6 and broken IPv6 without stalls`() {
        val v4 = listOf(
            InetAddress.getByName("1.1.1.1"),
            InetAddress.getByName("8.8.8.8")
        )
        val v6 = listOf(
            InetAddress.getByName("2606:4700:4700::1111"),
            InetAddress.getByName("2001:4860:4860::8888")
        )
        val mixed = v6 + v4

        // 1. No IPv6 on client -> return only IPv4 rotated
        val noV6 = SafeDns.orderByIpFamilyHealth(mixed, ipv4Available = true, ipv6Available = false, ipv6Healthy = false, ipv6Blackholed = false)
        assertEquals(2, noV6.size)
        assertTrue(noV6.all { it is java.net.Inet4Address })

        // 2. Broken / blackholed IPv6 -> bypass IPv6 completely when IPv4 exists
        val blackholed = SafeDns.orderByIpFamilyHealth(mixed, ipv4Available = true, ipv6Available = true, ipv6Healthy = false, ipv6Blackholed = true)
        assertEquals(2, blackholed.size)
        assertTrue(blackholed.all { it is java.net.Inet4Address })

        // 3. Dual-stack unverified -> IPv4 first, IPv6 trailing fallback
        val unverified = SafeDns.orderByIpFamilyHealth(mixed, ipv4Available = true, ipv6Available = true, ipv6Healthy = false, ipv6Blackholed = false)
        assertEquals(4, unverified.size)
        assertTrue(unverified[0] is java.net.Inet4Address && unverified[1] is java.net.Inet4Address)
        assertTrue(unverified[2] is java.net.Inet6Address && unverified[3] is java.net.Inet6Address)

        // 4. Dual-stack verified healthy -> all addresses retained across Maze subnets
        val healthy = SafeDns.orderByIpFamilyHealth(mixed, ipv4Available = true, ipv6Available = true, ipv6Healthy = true, ipv6Blackholed = false)
        assertEquals(mixed.toSet(), healthy.toSet())

        // 5. IPv6-only client -> IPv6 prioritized ahead of IPv4
        val v6OnlyClient = SafeDns.orderByIpFamilyHealth(mixed, ipv4Available = false, ipv6Available = true, ipv6Healthy = false, ipv6Blackholed = false)
        assertEquals(4, v6OnlyClient.size)
        assertTrue(v6OnlyClient[0] is java.net.Inet6Address && v6OnlyClient[1] is java.net.Inet6Address)

        // 6. IPv6-only target (zero A records) -> retain IPv6 even if IPv6 availability probe says false
        val v6OnlyTarget = SafeDns.orderByIpFamilyHealth(v6, ipv4Available = true, ipv6Available = false, ipv6Healthy = false, ipv6Blackholed = true)
        assertEquals(2, v6OnlyTarget.size)
        assertTrue(v6OnlyTarget.all { it is java.net.Inet6Address })
    }

    @Test
    fun `test isUrlSafe blocks trailing dots and obfuscated IPv4 literals`() {
        assertFalse(SafeDns.isUrlSafe("http://localhost./api", resolveDns = false))
        assertFalse(SafeDns.isUrlSafe("http://foo.localhost./api", resolveDns = false))
        assertFalse(SafeDns.isUrlSafe("http://router.local./", resolveDns = false))
        assertFalse(SafeDns.isUrlSafe("http://0x7f000001/admin", resolveDns = false))
        assertFalse(SafeDns.isUrlSafe("http://2130706433/admin", resolveDns = false))
        assertFalse(SafeDns.isUrlSafe("http://0177.0.0.1/admin", resolveDns = false))
        assertFalse(SafeDns.isUrlSafe("http://127.1/admin", resolveDns = false))
        assertFalse(SafeDns.isUrlSafe("http://[64:ff9b:1::1]/admin", resolveDns = false))
        assertFalse(SafeDns.isUrlSafe("http://[2002:7f00:1::1]/admin", resolveDns = false))
        assertTrue(SafeDns.isUrlSafe("https://example.com/poster.jpg", resolveDns = false))
    }
}

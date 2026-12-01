package com.lagradost.cloudstream3.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.Protocol
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * SSRF-Safe DNS Resolver that wraps any upstream OkHttp Dns implementation.
 *
 * Enforces security at the DNS resolution layer to protect against SSRF, internal network
 * probing, cloud metadata theft (e.g. 169.254.169.254), and DNS rebinding attacks.
 * Since OkHttp resolves every redirect hop through Dns, SafeDns covers initial requests
 * and all redirect chains automatically.
 *
 * Also provides IP-family health adaptation + Broken-IPv6 Circuit Breaker so OkHttp 4.12's
 * sequential address dialer never stalls on missing or blackholed IPv6 networks while preserving
 * full dual-stack Maze Subnet interleaving whenever both IPv4 and IPv6 are verified healthy.
 */
class SafeDns(
    private val upstream: Dns,
    private val allowLan: () -> Boolean = { false },
) : Dns {

    override fun lookup(hostname: String): List<InetAddress> {
        val all = upstream.lookup(hostname)
        val ok = if (allowLan()) all else all.filterNot { it.isBlocked() }
        if (ok.isEmpty()) {
            throw UnknownHostException("Blocked non-routable / private network address for host: $hostname")
        }
        return orderByIpFamilyHealth(ok)
    }

    companion object {
        private const val CAP_CACHE_TTL_MS = 15_000L
        private const val IPV6_HEALTHY_TTL_MS = 5 * 60_000L
        private const val IPV6_BLACKHOLE_COOLDOWN_MS = 2 * 60_000L
        private const val PROBE_COOLDOWN_MS = 2 * 60_000L
        private const val PROBE_TIMEOUT_MS = 500
        private val IPV6_PROBE_TARGETS = arrayOf("2606:4700:4700::1111", "2620:fe::10")

        @Volatile
        private var appContextRef: WeakReference<Context>? = null
        private val networkCallbackRegistered = AtomicBoolean(false)
        private val networkEpochCounter = AtomicInteger(1)

        @Volatile
        private var cachedHasIpv4: Boolean = true
        @Volatile
        private var cachedHasGlobalIpv6: Boolean = false
        private val lastCapCheckMs = AtomicLong(0L)

        // Circuit breaker & async probe state for IPv6 reachability
        private val ipv6ConfirmedHealthyUntilMs = AtomicLong(0L)
        private val ipv6BlackholedUntilMs = AtomicLong(0L)
        private val lastIpv6FailureMs = AtomicLong(0L)
        private val consecutiveIpv6Failures = AtomicInteger(0)
        private val lastProbeAttemptMs = AtomicLong(0L)
        private val isProbeInFlight = AtomicBoolean(false)
        private val ipv6StateLock = Any()

        fun networkEpoch(): Int = networkEpochCounter.get()

        fun registerConnectivityMonitor(context: Context?) {
            val appCtx = context?.applicationContext ?: context ?: return
            appContextRef = WeakReference(appCtx)
            if (!networkCallbackRegistered.compareAndSet(false, true)) return
            try {
                val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                if (cm == null) {
                    networkCallbackRegistered.set(false)
                    return
                }
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = onNetworkChanged()
                    override fun onLost(network: Network) = onNetworkChanged()
                    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                        onNetworkChanged()
                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                        refreshCapabilitiesFromSystem()
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    cm.registerDefaultNetworkCallback(callback)
                } else {
                    val request = NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build()
                    cm.registerNetworkCallback(request, callback)
                }
            } catch (_: Throwable) {
                networkCallbackRegistered.set(false)
            }
        }

        fun onNetworkChanged() {
            synchronized(ipv6StateLock) {
                networkEpochCounter.incrementAndGet()
                lastCapCheckMs.set(0L)
                ipv6ConfirmedHealthyUntilMs.set(0L)
                ipv6BlackholedUntilMs.set(0L)
                lastIpv6FailureMs.set(0L)
                consecutiveIpv6Failures.set(0)
                lastProbeAttemptMs.set(0L)
            }
        }

        internal fun recordIpv6Success(expectedEpoch: Int = networkEpochCounter.get()) {
            synchronized(ipv6StateLock) {
                if (expectedEpoch != networkEpochCounter.get()) return
                val now = System.currentTimeMillis()
                consecutiveIpv6Failures.set(0)
                lastIpv6FailureMs.set(0L)
                ipv6BlackholedUntilMs.set(0L)
                ipv6ConfirmedHealthyUntilMs.set(now + IPV6_HEALTHY_TTL_MS)
            }
        }

        internal fun recordIpv6Failure(expectedEpoch: Int = networkEpochCounter.get()) {
            synchronized(ipv6StateLock) {
                if (expectedEpoch != networkEpochCounter.get()) return
                val now = System.currentTimeMillis()
                val prevFail = lastIpv6FailureMs.getAndSet(now)
                ipv6ConfirmedHealthyUntilMs.set(0L)
                val failures = if (prevFail > 0L && (now - prevFail) > IPV6_BLACKHOLE_COOLDOWN_MS) {
                    consecutiveIpv6Failures.set(1)
                    1
                } else {
                    consecutiveIpv6Failures.incrementAndGet()
                }
                if (failures >= 2) {
                    ipv6BlackholedUntilMs.set(now + IPV6_BLACKHOLE_COOLDOWN_MS)
                }
            }
        }

        internal fun recordIpv4Success(expectedEpoch: Int = networkEpochCounter.get()) {
            synchronized(ipv6StateLock) {
                if (expectedEpoch != networkEpochCounter.get()) return
                val now = System.currentTimeMillis()
                val prevV6Fail = lastIpv6FailureMs.get()
                if (prevV6Fail > 0L && (now - prevV6Fail) in 0L..60_000L && ipv6ConfirmedHealthyUntilMs.get() <= now) {
                    // IPv6 just failed while IPv4 succeeded on the same network -> trip broken-IPv6 circuit breaker immediately
                    ipv6BlackholedUntilMs.set(now + IPV6_BLACKHOLE_COOLDOWN_MS)
                    lastIpv6FailureMs.set(0L)
                }
            }
        }

        fun ipv6EventListenerFactory(): EventListener.Factory = object : EventListener.Factory {
            override fun create(call: Call): EventListener {
                val epochAtStart = networkEpoch()
                return object : EventListener() {
                    override fun connectEnd(
                        call: Call,
                        inetSocketAddress: InetSocketAddress,
                        proxy: Proxy,
                        protocol: Protocol?
                    ) {
                        if (proxy.type() != Proxy.Type.DIRECT) return
                        when (inetSocketAddress.address) {
                            is Inet6Address -> recordIpv6Success(epochAtStart)
                            is Inet4Address -> recordIpv4Success(epochAtStart)
                        }
                    }

                    override fun connectFailed(
                        call: Call,
                        inetSocketAddress: InetSocketAddress,
                        proxy: Proxy,
                        protocol: Protocol?,
                        ioe: IOException
                    ) {
                        if (proxy.type() == Proxy.Type.DIRECT && inetSocketAddress.address is Inet6Address) {
                            recordIpv6Failure(epochAtStart)
                        }
                    }
                }
            }
        }

        private fun isRoutableGlobalIpv6(addr: InetAddress): Boolean {
            if (addr !is Inet6Address) return false
            if (addr.isLoopbackAddress || addr.isLinkLocalAddress ||
                addr.isAnyLocalAddress || addr.isMulticastAddress || addr.isSiteLocalAddress
            ) {
                return false
            }
            val b = addr.address
            // Exclude Unique Local (fc00::/7), Documentation (2001:db8::/32), and Teredo tunnel (2001:0000::/32)
            if ((b[0].toInt() and 0xFE) == 0xFC) return false
            if (b[0] == 0x20.toByte() && b[1] == 0x01.toByte() && b[2] == 0x0D.toByte() && b[3] == 0xB8.toByte()) {
                return false
            }
            if (b[0] == 0x20.toByte() && b[1] == 0x01.toByte() && b[2] == 0x00.toByte() && b[3] == 0x00.toByte()) {
                return false
            }
            return true
        }

        private fun isUsableInterfaceIpv4(addr: InetAddress): Boolean {
            return addr is Inet4Address &&
                !addr.isLoopbackAddress &&
                !addr.isAnyLocalAddress &&
                !addr.isLinkLocalAddress
        }

        private fun refreshCapabilitiesFromSystem() {
            var foundIpv4 = false
            var foundGlobalIpv6 = false

            // 1. Prefer active Android LinkProperties when context is available (ignores dormant/tethered interfaces)
            var probedViaCm = false
            try {
                val cm = appContextRef?.get()?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val activeNet = cm?.activeNetwork
                val linkProps = if (activeNet != null) cm.getLinkProperties(activeNet) else null
                if (linkProps != null) {
                    probedViaCm = true
                    for (la in linkProps.linkAddresses) {
                        val addr: InetAddress = la.address
                        if (isUsableInterfaceIpv4(addr)) foundIpv4 = true
                        if (isRoutableGlobalIpv6(addr)) foundGlobalIpv6 = true
                    }
                }
            } catch (_: Throwable) {
            }

            // 2. Fallback to standard POSIX/JVM NetworkInterface inspection
            if (!probedViaCm) {
                try {
                    val ifaces = NetworkInterface.getNetworkInterfaces()
                    while (ifaces != null && ifaces.hasMoreElements()) {
                        val iface = ifaces.nextElement()
                        val up = try { iface.isUp && !iface.isLoopback } catch (_: Throwable) { false }
                        if (!up) continue
                        val addrs = iface.inetAddresses
                        while (addrs.hasMoreElements()) {
                            val addr = addrs.nextElement()
                            if (isUsableInterfaceIpv4(addr)) foundIpv4 = true
                            if (isRoutableGlobalIpv6(addr)) foundGlobalIpv6 = true
                        }
                    }
                } catch (_: Throwable) {
                    foundIpv4 = true
                    foundGlobalIpv6 = false
                }
            }

            if (!foundIpv4 && !foundGlobalIpv6) {
                // Restricted/stub environment with no visible interfaces: assume IPv4 default
                foundIpv4 = true
            }

            cachedHasIpv4 = foundIpv4
            cachedHasGlobalIpv6 = foundGlobalIpv6
            lastCapCheckMs.set(System.currentTimeMillis())
        }

        private fun getIpCapabilities(): Pair<Boolean, Boolean> {
            val now = System.currentTimeMillis()
            if ((now - lastCapCheckMs.get()) !in 0L until CAP_CACHE_TTL_MS) {
                refreshCapabilitiesFromSystem()
            }
            return cachedHasIpv4 to cachedHasGlobalIpv6
        }

        /** Returns true if the current network has a non-loopback IPv4 interface. */
        fun hasUsableIpv4(): Boolean = getIpCapabilities().first

        /** Returns true if the current network appears able to query & route AAAA/IPv6 without blackholing. */
        fun shouldQueryIpv6(): Boolean {
            val (hasIpv4, hasGlobalIpv6) = getIpCapabilities()
            if (!hasGlobalIpv6) return false
            if (!hasIpv4) return true // IPv6-only client must always permit AAAA queries
            val now = System.currentTimeMillis()
            val blackholedUntil = ipv6BlackholedUntilMs.get()
            if (blackholedUntil > 0L && now > blackholedUntil) {
                synchronized(ipv6StateLock) {
                    if (ipv6BlackholedUntilMs.get() in 1L until now) {
                        ipv6BlackholedUntilMs.set(0L)
                        consecutiveIpv6Failures.set(0)
                    }
                }
                return true
            }
            return blackholedUntil <= now
        }

        private fun maybeTriggerAsyncIpv6Probe() {
            val now = System.currentTimeMillis()
            if (ipv6ConfirmedHealthyUntilMs.get() > now || ipv6BlackholedUntilMs.get() > now) return
            val last = lastProbeAttemptMs.get()
            if ((now - last) in 0L until PROBE_COOLDOWN_MS) return
            if (!isProbeInFlight.compareAndSet(false, true)) return
            lastProbeAttemptMs.set(now)
            val probeEpoch = networkEpoch()

            Thread({
                try {
                    var reachable = false
                    for (host in IPV6_PROBE_TARGETS) {
                        if (networkEpoch() != probeEpoch) break
                        var sock: Socket? = null
                        try {
                            sock = Socket()
                            sock.connect(InetSocketAddress(InetAddress.getByName(host), 443), PROBE_TIMEOUT_MS)
                            reachable = true
                            break
                        } catch (_: Throwable) {
                        } finally {
                            try { sock?.close() } catch (_: Throwable) {}
                        }
                    }
                    synchronized(ipv6StateLock) {
                        if (probeEpoch == networkEpochCounter.get()) {
                            val finishNow = System.currentTimeMillis()
                            if (reachable) {
                                recordIpv6Success(probeEpoch)
                            } else {
                                ipv6ConfirmedHealthyUntilMs.set(0L)
                                ipv6BlackholedUntilMs.set(finishNow + IPV6_BLACKHOLE_COOLDOWN_MS)
                            }
                        }
                    }
                } finally {
                    isProbeInFlight.set(false)
                }
            }, "CloudStream-IPv6-Probe").apply {
                isDaemon = true
                start()
            }
        }

        /**
         * Applies Subnet Data Transfer Maze rotation while adapting to real client IPv4/IPv6 health:
         * - No global IPv6 or blackholed IPv6: returns IPv4-rotated addresses when any IPv4 exists (falls back to IPv6 only if target has no A records).
         * - IPv6-only client (no IPv4): prioritizes IPv6-rotated addresses first.
         * - Dual-stack verified healthy: full interleaved IPv4 + IPv6 Maze Subnet rotation.
         * - Dual-stack unverified: runs IPv4-Maze first + IPv6-Maze fallback (0ms stall on blackholed IPv6) while triggering an async 500ms probe.
         */
        fun orderByIpFamilyHealth(addresses: List<InetAddress>): List<InetAddress> {
            if (addresses.size <= 1) return addresses
            val now = System.currentTimeMillis()
            val (hasIpv4, hasGlobalIpv6) = getIpCapabilities()
            val isBlackholed = ipv6BlackholedUntilMs.get() > now
            val isHealthy = ipv6ConfirmedHealthyUntilMs.get() > now
            if (hasGlobalIpv6 && !isHealthy && !isBlackholed) {
                maybeTriggerAsyncIpv6Probe()
            }
            return orderByIpFamilyHealth(
                addresses = addresses,
                ipv4Available = hasIpv4,
                ipv6Available = hasGlobalIpv6,
                ipv6Healthy = isHealthy,
                ipv6Blackholed = isBlackholed
            )
        }

        internal fun orderByIpFamilyHealth(
            addresses: List<InetAddress>,
            ipv4Available: Boolean,
            ipv6Available: Boolean,
            ipv6Healthy: Boolean,
            ipv6Blackholed: Boolean
        ): List<InetAddress> {
            if (addresses.size <= 1) return addresses
            val v4 = ArrayList<InetAddress>(addresses.size)
            val v6 = ArrayList<InetAddress>(addresses.size)
            val other = ArrayList<InetAddress>(0)
            for (addr in addresses) {
                when (addr) {
                    is Inet4Address -> v4.add(addr)
                    is Inet6Address -> v6.add(addr)
                    else -> other.add(addr)
                }
            }

            if (v4.isEmpty()) return mazeSubnetRotate(v6 + other)
            if (v6.isEmpty()) return mazeSubnetRotate(v4 + other)

            return when {
                // Client is IPv6-only (e.g. cellular without IPv4/CLAT): always lead with IPv6
                !ipv4Available && ipv6Available ->
                    mazeSubnetRotate(v6) + mazeSubnetRotate(v4) + other
                // Client has no global IPv6 or IPv6 upstream is blackholed: use IPv4 exclusively to avoid timeout stalls
                !ipv6Available || ipv6Blackholed ->
                    mazeSubnetRotate(v4) + other
                // Dual-stack verified working: full cross-family Maze Subnet rotation
                ipv6Healthy ->
                    mazeSubnetRotate(addresses)
                // Dual-stack not yet verified: prefer IPv4 first so first connection never stalls on blackholed IPv6
                else ->
                    mazeSubnetRotate(v4) + mazeSubnetRotate(v6) + other
            }
        }
        fun InetAddress.isBlocked(): Boolean {
            // Standard JDK checks for loopback, link-local, site-local, multicast, any-local
            if (isAnyLocalAddress || isLoopbackAddress || isLinkLocalAddress ||
                isSiteLocalAddress || isMulticastAddress
            ) {
                return true
            }

            val b = address
            return when (this) {
                is Inet4Address -> {
                    val b0 = b[0].toInt() and 0xFF
                    val b1 = b[1].toInt() and 0xFF
                    val b2 = b[2].toInt() and 0xFF
                    // 0.0.0.0/8 (current network)
                    // 100.64.0.0/10 (Carrier-Grade NAT)
                    // 192.0.0.0/24 (IETF protocol assignments), 192.0.2.0/24 (TEST-NET-1), 192.88.99.0/24 (6to4 relay)
                    // 198.18.0.0/15 (benchmarking), 198.51.100.0/24 (TEST-NET-2), 203.0.113.0/24 (TEST-NET-3)
                    // 240.0.0.0/4 (reserved/experimental)
                    b0 == 0 ||
                        (b0 == 100 && b1 in 64..127) ||
                        (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)) ||
                        (b0 == 192 && b1 == 88 && b2 == 99) ||
                        (b0 == 198 && (b1 == 18 || b1 == 19)) ||
                        (b0 == 198 && b1 == 51 && b2 == 100) ||
                        (b0 == 203 && b1 == 0 && b2 == 113) ||
                        b0 >= 240
                }
                is Inet6Address -> {
                    // Check IPv4-mapped IPv6 (::ffff:w.x.y.z)
                    val isIpv4Mapped = (0..9).all { b[it] == 0.toByte() } &&
                            b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte()

                    // Check IPv4-translated IPv6 (::ffff:0:w.x.y.z, RFC 2765)
                    val isIpv4Translated = (0..7).all { b[it] == 0.toByte() } &&
                            b[8] == 0xFF.toByte() && b[9] == 0xFF.toByte() &&
                            b[10] == 0.toByte() && b[11] == 0.toByte()

                    // Check IPv4-compatible IPv6 (::w.x.y.z, deprecated)
                    val isIpv4Compatible = (0..11).all { b[it] == 0.toByte() } &&
                            !(b[12] == 0.toByte() && b[13] == 0.toByte() && b[14] == 0.toByte() && b[15] == 1.toByte())

                    // Check NAT64 Well-Known Prefix (64:ff9b::w.x.y.z)
                    val isNat64 = b[0] == 0x00.toByte() && b[1] == 0x64.toByte() &&
                            b[2] == 0xFF.toByte() && b[3] == 0x9B.toByte() &&
                            (4..11).all { b[it] == 0.toByte() }

                    if (isIpv4Mapped || isIpv4Translated || isIpv4Compatible || isNat64) {
                        try {
                            val embeddedIpv4 = InetAddress.getByAddress(b.copyOfRange(12, 16))
                            return embeddedIpv4.isBlocked()
                        } catch (_: Throwable) {
                            return true
                        }
                    }

                    // NAT64 Local-Use Prefix (64:ff9b:1::/48, RFC 8215)
                    if (b[0] == 0x00.toByte() && b[1] == 0x64.toByte() &&
                        b[2] == 0xFF.toByte() && b[3] == 0x9B.toByte() &&
                        b[4] == 0x00.toByte() && b[5] == 0x01.toByte()
                    ) {
                        return true
                    }

                    // 6to4 prefix (2002::/16): embedded IPv4 is in bytes 2..5
                    if (b[0] == 0x20.toByte() && b[1] == 0x02.toByte()) {
                        return try {
                            InetAddress.getByAddress(b.copyOfRange(2, 6)).isBlocked()
                        } catch (_: Throwable) {
                            true
                        }
                    }

                    // Teredo tunnel prefix (2001:0000::/32)
                    if (b[0] == 0x20.toByte() && b[1] == 0x01.toByte() &&
                        b[2] == 0x00.toByte() && b[3] == 0x00.toByte()
                    ) {
                        return true
                    }

                    // Discard-only prefix (100::/64)
                    if (b[0] == 0x01.toByte() && (1..7).all { b[it] == 0.toByte() }) {
                        return true
                    }

                    // Documentation prefix (2001:db8::/32)
                    if (b[0] == 0x20.toByte() && b[1] == 0x01.toByte() &&
                        b[2] == 0x0D.toByte() && b[3] == 0xB8.toByte()
                    ) {
                        return true
                    }

                    // fc00::/7 (Unique Local Address - ULA)
                    (b[0].toInt() and 0xFE) == 0xFC
                }
                else -> false
            }
        }

        private val IPV4_LITERAL_REGEX = Regex("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$")

        private fun parseNonCanonicalIpv4(host: String): InetAddress? {
            if (host.isEmpty()) return null
            val parts = host.split('.')
            if (parts.isEmpty() || parts.size > 4) return null
            val parsed = LongArray(parts.size)
            for (i in parts.indices) {
                val part = parts[i]
                if (part.isEmpty()) return null
                val value = try {
                    when {
                        part.startsWith("0x", ignoreCase = true) -> {
                            val hex = part.substring(2)
                            if (hex.isEmpty() || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                            hex.toLong(16)
                        }
                        part.length > 1 && part.startsWith("0") -> {
                            if (!part.all { it in '0'..'7' }) return null
                            part.toLong(8)
                        }
                        else -> {
                            if (!part.all { it in '0'..'9' }) return null
                            part.toLong(10)
                        }
                    }
                } catch (_: NumberFormatException) {
                    return null
                }
                parsed[i] = value
            }
            val ipv4Long = when (parts.size) {
                1 -> if (parsed[0] in 0L..0xFFFFFFFFL) parsed[0] else return null
                2 -> if (parsed[0] in 0L..255L && parsed[1] in 0L..0xFFFFFFL) (parsed[0] shl 24) or parsed[1] else return null
                3 -> if (parsed[0] in 0L..255L && parsed[1] in 0L..255L && parsed[2] in 0L..0xFFFFL) (parsed[0] shl 24) or (parsed[1] shl 16) or parsed[2] else return null
                4 -> if (parsed.all { it in 0L..255L }) (parsed[0] shl 24) or (parsed[1] shl 16) or (parsed[2] shl 8) or parsed[3] else return null
                else -> return null
            }
            val bytes = byteArrayOf(
                ((ipv4Long ushr 24) and 0xFF).toByte(),
                ((ipv4Long ushr 16) and 0xFF).toByte(),
                ((ipv4Long ushr 8) and 0xFF).toByte(),
                (ipv4Long and 0xFF).toByte()
            )
            return try {
                InetAddress.getByAddress(bytes)
            } catch (_: Throwable) {
                null
            }
        }

        /**
         * Validates that a URL's scheme, host, and address do not target a blocked
         * (private/loopback/CGNAT/link-local) network endpoint.
         *
         * @param resolveDns When true (default, host process), performs DNS resolution on domain
         *   hosts and rejects any domain that resolves to a private/loopback IP or fails resolution.
         *   When false (e.g. inside `isolatedProcess` services without socket permissions),
         *   performs scheme, localhost hostname, and literal IPv4/IPv6 checks without network sockets.
         */
        fun isUrlSafe(url: String, resolveDns: Boolean = true): Boolean {
            return try {
                val parsed = java.net.URL(url)
                val host = parsed.host?.trim()?.takeIf { it.isNotBlank() } ?: return false
                val scheme = parsed.protocol?.lowercase()
                if (scheme != "http" && scheme != "https") return false

                val lowerHost = host.trimEnd('.').lowercase()
                if (lowerHost.isEmpty() || lowerHost == "localhost" || lowerHost.endsWith(".localhost") || lowerHost.endsWith(".local")) {
                    return false
                }

                // Check literal IPv4/IPv6 (including hex/octal/decimal integer IPv4 obfuscations) synchronously
                val unbracketed = lowerHost.removePrefix("[").removeSuffix("]")
                parseNonCanonicalIpv4(unbracketed)?.let { nonCanonical ->
                    return !nonCanonical.isBlocked()
                }
                val isLiteralIp = unbracketed.contains(':') || IPV4_LITERAL_REGEX.matches(unbracketed)
                if (isLiteralIp) {
                    val addr = InetAddress.getByName(unbracketed)
                    return !addr.isBlocked()
                }

                if (!resolveDns) {
                    return true
                }

                val addrs = okhttp3.Dns.SYSTEM.lookup(lowerHost)
                addrs.isNotEmpty() && addrs.none { it.isBlocked() }
            } catch (_: Throwable) {
                false
            }
        }

        fun mazeSubnetRotate(addresses: List<InetAddress>): List<InetAddress> {
            if (addresses.size <= 1) return addresses

            val subnetMap = LinkedHashMap<String, MutableList<InetAddress>>()
            for (addr in addresses) {
                val b = addr.address
                val key = when (addr) {
                    is Inet4Address -> "${b[0].toInt() and 0xFF}.${b[1].toInt() and 0xFF}.${b[2].toInt() and 0xFF}"
                    is Inet6Address -> "${b[0].toInt() and 0xFF}:${b[1].toInt() and 0xFF}:${b[2].toInt() and 0xFF}:${b[3].toInt() and 0xFF}:${b[4].toInt() and 0xFF}:${b[5].toInt() and 0xFF}"
                    else -> "default"
                }
                subnetMap.getOrPut(key) { mutableListOf() }.add(addr)
            }

            val subnets = subnetMap.values.map { it.shuffled().toMutableList() }.shuffled()
            val result = ArrayList<InetAddress>(addresses.size)

            var index = 0
            var addedAny = true
            while (addedAny) {
                addedAny = false
                for (subnetQueue in subnets) {
                    if (index < subnetQueue.size) {
                        result.add(subnetQueue[index])
                        addedAny = true
                    }
                }
                index++
            }
            return result
        }
    }
}

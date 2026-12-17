package com.familyguard.child.webfilter

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * A local, on-device DNS filter implemented as a VpnService "sinkhole".
 *
 * How it works (no traffic leaves the phone except DNS, and only to a family-safe
 * resolver):
 *   - We bring up a tiny VPN interface and tell Android to use a fake DNS server
 *     address (DNS_SENTINEL) that is routed INTO this interface.
 *   - Every DNS query the phone makes therefore arrives here as a UDP packet.
 *   - For each query we read the requested domain and decide:
 *       • parent's custom blocked domain  -> answer NXDOMAIN (the site won't load)
 *       • everything else                 -> forward to a family-safe resolver
 *         (CleanBrowsing / Cloudflare-for-Families) which blocks adult + malware
 *         domains and FORCES SafeSearch + YouTube Restricted at the DNS level.
 *
 * Only DNS (UDP port 53) is tunnelled; all other traffic uses the normal network
 * untouched, so this is light on battery and cannot see page content.
 *
 * HONEST LIMITS (documented in docs/02-SECURITY.md):
 *   - Apps that use DNS-over-HTTPS/TLS with a hardcoded resolver can bypass this.
 *     Device Owner mode can disable private DNS to close that gap.
 *   - IPv6-only networks are not filtered by this build.
 *   - This is transparent: the child sees the persistent VPN key icon + our
 *     always-on status notification. It is NOT a hidden intercept.
 */
class WebFilterVpnService : VpnService() {

    @Volatile private var running = false
    private var tun: ParcelFileDescriptor? = null
    private var worker: Thread? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            teardown()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running) start()
        return START_STICKY
    }

    private fun start() {
        val pfd = try {
            Builder()
                .setSession("FamilyGuard safe browsing")
                .addAddress(TUN_ADDRESS, 32)
                .addDnsServer(DNS_SENTINEL)
                .addRoute(DNS_SENTINEL, 32)
                .setBlocking(true)
                .also { b ->
                    // Don't filter our own app's traffic (sync/enroll must flow freely).
                    runCatching { b.addDisallowedApplication(packageName) }
                }
                .establish()
        } catch (t: Throwable) {
            null
        } ?: run { stopSelf(); return }

        tun = pfd
        running = true
        worker = Thread({ loop(pfd) }, "webfilter-dns").apply { isDaemon = true; start() }
    }

    private fun loop(pfd: ParcelFileDescriptor) {
        val input = FileInputStream(pfd.fileDescriptor)
        val output = FileOutputStream(pfd.fileDescriptor)
        val packet = ByteArray(32767)
        while (running) {
            val n = try { input.read(packet) } catch (_: Throwable) { break }
            if (n <= 0) continue
            try { handlePacket(packet, n, output) } catch (_: Throwable) { /* drop malformed */ }
        }
        runCatching { input.close() }
        runCatching { output.close() }
    }

    /** Parse one IPv4/UDP/DNS query packet and write back a filtered response. */
    private fun handlePacket(buf: ByteArray, len: Int, output: FileOutputStream) {
        if (len < 28) return
        val version = (buf[0].toInt() and 0xF0) ushr 4
        if (version != 4) return
        val ihl = (buf[0].toInt() and 0x0F) * 4
        if (ihl < 20 || ihl + 8 > len) return
        val protocol = buf[9].toInt() and 0xFF
        if (protocol != 17) return // UDP only

        val udp = ihl
        val dstPort = ((buf[udp + 2].toInt() and 0xFF) shl 8) or (buf[udp + 3].toInt() and 0xFF)
        if (dstPort != 53) return
        val srcPort = ((buf[udp].toInt() and 0xFF) shl 8) or (buf[udp + 1].toInt() and 0xFF)
        val udpLen = ((buf[udp + 4].toInt() and 0xFF) shl 8) or (buf[udp + 5].toInt() and 0xFF)
        val dnsStart = udp + 8
        val dnsLen = udpLen - 8
        if (dnsLen <= 12 || dnsStart + dnsLen > len) return

        val dns = buf.copyOfRange(dnsStart, dnsStart + dnsLen)
        val domain = parseQName(dns).lowercase()

        val cfg = config
        val response: ByteArray = if (domain.isNotEmpty() && isBlocked(domain, cfg.blockedDomains)) {
            nxDomain(dns)
        } else {
            forward(dns, cfg.resolver) ?: nxDomain(dns)
        }

        // Swap src/dst IPs and ports to build the reply, UDP checksum = 0 (allowed on IPv4).
        val srcIp = buf.copyOfRange(12, 16)
        val dstIp = buf.copyOfRange(16, 20)
        val reply = buildIpv4Udp(
            srcIp = dstIp, dstIp = srcIp,
            srcPort = 53, dstPort = srcPort, payload = response,
        )
        output.write(reply)
        output.flush()
    }

    /** True if the domain, or any parent domain of it, is on the custom block list. */
    private fun isBlocked(domain: String, blocked: Set<String>): Boolean {
        if (blocked.isEmpty()) return false
        if (domain in blocked) return true
        var d = domain
        while (true) {
            val dot = d.indexOf('.')
            if (dot < 0) break
            d = d.substring(dot + 1)
            if (d in blocked) return true
        }
        return false
    }

    /** Forward the raw DNS query to the family-safe resolver and return its reply. */
    private fun forward(query: ByteArray, resolver: String): ByteArray? {
        val socket = DatagramSocket()
        return try {
            protect(socket) // keep this query off the VPN to avoid a loop
            socket.soTimeout = 4000
            val addr = InetAddress.getByName(resolver)
            socket.send(DatagramPacket(query, query.size, addr, 53))
            val respBuf = ByteArray(4096)
            val resp = DatagramPacket(respBuf, respBuf.size)
            socket.receive(resp)
            respBuf.copyOfRange(0, resp.length)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { socket.close() }
        }
    }

    /** Turn a DNS query into an NXDOMAIN response (QR=1, RCODE=3, no answers). */
    private fun nxDomain(query: ByteArray): ByteArray {
        val r = query.copyOf()
        r[2] = 0x81.toByte() // QR=1, RD copied
        r[3] = 0x83.toByte() // RA=1, RCODE=3 (NXDOMAIN)
        // Zero answer/authority/additional counts (bytes 6..11); keep QDCOUNT.
        for (i in 6..11) r[i] = 0
        return r
    }

    private fun parseQName(dns: ByteArray): String {
        var i = 12 // header is 12 bytes; question starts here
        val sb = StringBuilder()
        while (i < dns.size) {
            val len = dns[i].toInt() and 0xFF
            if (len == 0) break
            if (len and 0xC0 != 0) break // compression pointer — not expected in a question
            if (i + 1 + len > dns.size) break
            if (sb.isNotEmpty()) sb.append('.')
            for (j in 0 until len) sb.append((dns[i + 1 + j].toInt() and 0xFF).toChar())
            i += len + 1
        }
        return sb.toString()
    }

    private fun buildIpv4Udp(
        srcIp: ByteArray, dstIp: ByteArray,
        srcPort: Int, dstPort: Int, payload: ByteArray,
    ): ByteArray {
        val udpLen = 8 + payload.size
        val total = 20 + udpLen
        val p = ByteArray(total)
        // IPv4 header
        p[0] = 0x45             // version 4, IHL 5
        p[1] = 0                // DSCP/ECN
        p[2] = (total ushr 8).toByte()
        p[3] = (total and 0xFF).toByte()
        // id 0, flags 0, frag 0  (p[4..7] already 0)
        p[8] = 64               // TTL
        p[9] = 17               // UDP
        // header checksum (p[10..11]) left 0 for now
        System.arraycopy(srcIp, 0, p, 12, 4)
        System.arraycopy(dstIp, 0, p, 16, 4)
        val ipChecksum = checksum(p, 0, 20)
        p[10] = (ipChecksum ushr 8).toByte()
        p[11] = (ipChecksum and 0xFF).toByte()
        // UDP header
        p[20] = (srcPort ushr 8).toByte()
        p[21] = (srcPort and 0xFF).toByte()
        p[22] = (dstPort ushr 8).toByte()
        p[23] = (dstPort and 0xFF).toByte()
        p[24] = (udpLen ushr 8).toByte()
        p[25] = (udpLen and 0xFF).toByte()
        // UDP checksum 0 = not computed (valid for IPv4)
        System.arraycopy(payload, 0, p, 28, payload.size)
        return p
    }

    /** Standard one's-complement IPv4 header checksum. */
    private fun checksum(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) sum += (data[i].toInt() and 0xFF) shl 8
        while (sum ushr 16 != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
        return sum.inv() and 0xFFFF
    }

    override fun onRevoke() {
        teardown()
        super.onRevoke()
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun teardown() {
        running = false
        worker?.interrupt()
        worker = null
        runCatching { tun?.close() }
        tun = null
    }

    data class WebFilterConfig(val resolver: String, val blockedDomains: Set<String>)

    companion object {
        const val ACTION_STOP = "com.familyguard.child.WEBFILTER_STOP"

        // The VPN's own address and the fake DNS server we route into it.
        private const val TUN_ADDRESS = "10.111.222.1"
        private const val DNS_SENTINEL = "10.111.222.2"

        // Family-safe public resolvers (enforce SafeSearch + block adult/malware).
        const val RESOLVER_MODERATE = "185.228.168.168" // CleanBrowsing Family filter
        const val RESOLVER_STRICT = "185.228.168.168"   // same resolver; strict adds local denylist

        @Volatile
        var config: WebFilterConfig = WebFilterConfig(RESOLVER_MODERATE, emptySet())
    }
}

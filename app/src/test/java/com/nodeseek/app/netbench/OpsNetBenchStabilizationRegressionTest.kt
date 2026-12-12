package com.nodeseek.app.netbench

import com.nodeseek.app.data.netbench.AndroidOsTracerouteKernelOps
import com.nodeseek.app.data.netbench.DirectNetworkRequestLease
import com.nodeseek.app.data.netbench.IcmpErrQueueParser
import com.nodeseek.app.data.netbench.Iperf3ClientRunner
import com.nodeseek.app.data.netbench.NetBenchNetworkBridge
import com.nodeseek.app.data.netbench.NetBenchSocketChannel
import com.nodeseek.app.data.netbench.NetBenchTargetResolver
import com.nodeseek.app.data.netbench.ResolvedNetworkBinding
import com.nodeseek.app.data.netbench.TraceroutePosixSyscalls
import com.nodeseek.app.data.netbench.TracerouteProbeProtocol
import com.nodeseek.app.domain.netbench.IpFamily
import com.nodeseek.app.domain.netbench.Iperf3Config
import com.nodeseek.app.domain.netbench.Iperf3Direction
import com.nodeseek.app.domain.netbench.NetBenchNetworkSelector
import com.nodeseek.app.domain.netbench.NetBenchTransportKind
import com.nodeseek.app.domain.netbench.NetworkDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileDescriptor
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlin.concurrent.thread

class OpsNetBenchStabilizationRegressionTest {

    @Test
    fun `DirectNetworkRequestLease uses 120s default TTL and renew extends active lease past initial expiry`() {
        assertEquals(120_000L, DirectNetworkRequestLease.DEFAULT_LEASE_TTL_MS)

        val released = AtomicInteger(0)
        val lease = DirectNetworkRequestLease<String>(leaseTtlMs = 150L)
        assertFalse("Renew on idle lease must return false", lease.renew())

        lease.acquire("cellular-req") { released.incrementAndGet() }
        assertTrue(lease.isHeld)

        // Renew repeatedly over 240ms (> initial 150ms TTL) -> lease must stay held
        repeat(3) {
            Thread.sleep(80L)
            assertTrue(lease.renew(150L))
        }
        assertEquals("Renewed lease must NOT expire mid-benchmark", 0, released.get())
        assertTrue(lease.isHeld)

        // After stopping renewals, lease expires cleanly
        Thread.sleep(260L)
        assertEquals(1, released.get())
        assertFalse(lease.isHeld)
    }

    @Test
    fun `AndroidOsTracerouteKernelOps exits poll loops promptly on cancelFlag across ICMP UDP TCP and breaks drainPendingErrors early`() {
        val pollCalls = AtomicInteger(0)
        val closedFds = AtomicInteger(0)
        val errQueueCalls = AtomicInteger(0)

        val fakeSyscalls = object : TraceroutePosixSyscalls {
            override fun ensureSupportedRuntime(sdkInt: Int): Boolean = true
            override fun openNonBlockingIcmpSocket(ipFamily: IpFamily): FileDescriptor = FileDescriptor()
            override fun openNonBlockingUdpSocket(ipFamily: IpFamily): FileDescriptor = FileDescriptor()
            override fun openNonBlockingTcpSocket(ipFamily: IpFamily): FileDescriptor = FileDescriptor()
            override fun enableRecverr(fd: FileDescriptor, ipFamily: IpFamily) = Unit
            override fun setTtl(fd: FileDescriptor, ipFamily: IpFamily, ttl: Int) = Unit
            override fun connectNonBlocking(fd: FileDescriptor, address: InetAddress, port: Int): Boolean = false
            override fun sendTo(fd: FileDescriptor, packet: ByteArray, address: InetAddress) = Unit
            override fun pollEvents(fd: FileDescriptor, timeoutMs: Int): Int {
                pollCalls.incrementAndGet()
                Thread.sleep(10L)
                return 0
            }

            override fun recvEchoReply(fd: FileDescriptor, buffer: ByteArray): Int = -1
            override fun recvErrQueue(fd: FileDescriptor, ipFamily: IpFamily): IcmpErrQueueParser.ParsedErrQueueMessage? {
                errQueueCalls.incrementAndGet()
                return null
            }

            override fun closeQuietly(fd: FileDescriptor) {
                closedFds.incrementAndGet()
            }
        }

        val ops = AndroidOsTracerouteKernelOps(sdkInt = 34, syscalls = fakeSyscalls)
        val target = InetAddress.getByName("198.51.100.1")

        // 1. drainPendingErrors (invoked by sendEchoWithTtl) breaks immediately on first null instead of looping 8 times
        ops.sendEchoWithTtl(FileDescriptor(), target, IpFamily.IPV4, ttl = 1, identifier = 1, sequence = 1)
        assertEquals("drainPendingErrors must break immediately when errqueue is empty", 1, errQueueCalls.get())

        // 2. ICMP, UDP, and TCP poll loops exit within 1-2 poll ticks when cancelFlag flips true and close FD
        for (proto in listOf(TracerouteProbeProtocol.ICMP, TracerouteProbeProtocol.UDP, TracerouteProbeProtocol.TCP)) {
            val cancelFlag = AtomicBoolean(false)
            pollCalls.set(0)
            val prevClosed = closedFds.get()
            val canceller = thread(isDaemon = true) {
                Thread.sleep(25L)
                cancelFlag.set(true)
            }
            val startMs = System.currentTimeMillis()
            val thrown = runCatching {
                ops.probeHopCancellable(
                    targetAddress = target,
                    ipFamily = IpFamily.IPV4,
                    ttl = 2,
                    identifier = 42,
                    sequence = 2,
                    timeoutMs = 5_000,
                    channel = null,
                    protocol = proto,
                    targetPort = 443,
                    cancelFlag = cancelFlag,
                )
            }.exceptionOrNull()
            canceller.join(1_000L)
            val elapsedMs = System.currentTimeMillis() - startMs

            assertTrue("Expected CancellationException for $proto, got $thrown", thrown is CancellationException)
            assertTrue("$proto probe must exit far before 5000ms timeout (took ${elapsedMs}ms)", elapsedMs < 800L)
            assertEquals("$proto probe must close its FileDescriptor on cancel", prevClosed + 1, closedFds.get())
        }
    }

    @Test
    fun `Iperf3ClientRunner checks cancellation during stream creation and widens upload drain window`() = runBlocking {
        assertTrue(
            "Upload post-TEST_END drain grace must exceed legacy 300ms to prevent slow-link RST",
            Iperf3ClientRunner.UPLOAD_POST_TEST_END_GRACE_TIMEOUT_MS >= 1_500L,
        )

        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val firstStreamAccepted = CountDownLatch(1)
        val allowSecondAccept = CountDownLatch(1)
        val acceptedDataStreams = AtomicInteger(0)
        val leaseRenewCount = AtomicInteger(0)

        val serverThread = thread(isDaemon = true) {
            runCatching {
                server.soTimeout = 5_000
                val ctrl = server.accept()
                ctrl.soTimeout = 5_000
                val ctrlIn = DataInputStream(ctrl.getInputStream())
                val ctrlOut = DataOutputStream(ctrl.getOutputStream())
                val cookie = ByteArray(37)
                ctrlIn.readFully(cookie)
                ctrlOut.writeByte(Iperf3ClientRunner.STATE_PARAM_EXCHANGE.toInt())
                ctrlOut.flush()
                val paramLen = ctrlIn.readInt()
                ctrlIn.readFully(ByteArray(paramLen))
                ctrlOut.writeByte(Iperf3ClientRunner.STATE_CREATE_STREAMS.toInt())
                ctrlOut.flush()

                // Accept 1st data stream, then hold before accepting remaining streams while client cancels
                val s1 = server.accept()
                acceptedDataStreams.incrementAndGet()
                s1.getInputStream().read(ByteArray(37))
                firstStreamAccepted.countDown()
                allowSecondAccept.await(3, TimeUnit.SECONDS)
                runCatching { s1.close() }
                runCatching { ctrl.close() }
            }
        }

        val bridge = object : NetBenchNetworkBridge {
            override fun inspectCurrentNetworks(): ResolvedNetworkBinding {
                val ch = object : NetBenchSocketChannel {
                    override val networkId = "loopback-1"
                    override val transportLabel = "Wi-Fi"
                    override val isVpn = false
                    override val isDirectPhysical = true
                    override val bypassSystemHttpProxy = true
                    override val socketFactory: SocketFactory = SocketFactory.getDefault()
                    override fun createSocket(): Socket = Socket()
                    override fun resolveAllByName(hostname: String): List<InetAddress> =
                        listOf(InetAddress.getByName("127.0.0.1"))
                }
                val desc = NetworkDescriptor<NetBenchSocketChannel>(
                    token = ch,
                    networkId = "loopback-1",
                    isVpn = false,
                    hasInternet = true,
                    isValidated = true,
                    isActiveDefault = true,
                    transports = setOf(NetBenchTransportKind.WIFI),
                    interfaceName = "wlan0",
                )
                return ResolvedNetworkBinding(NetBenchNetworkSelector.selectNetworkPlan(listOf(desc)), ch, ch)
            }

            override fun renewDirectLease() {
                leaseRenewCount.incrementAndGet()
            }
        }

        val runner = Iperf3ClientRunner(
            resolver = NetBenchTargetResolver(networkBridge = bridge, ioDispatcher = Dispatchers.IO),
            networkBridge = bridge,
            ioDispatcher = Dispatchers.IO,
        )

        try {
            val job = launch(Dispatchers.IO) {
                runner.run(
                    Iperf3Config(
                        target = "127.0.0.1",
                        port = server.localPort,
                        durationSec = 2,
                        omitSec = 0,
                        direction = Iperf3Direction.UPLOAD,
                        parallelStreams = 4,
                    ),
                ).collect { }
            }
            assertTrue(firstStreamAccepted.await(3, TimeUnit.SECONDS))
            job.cancel()
            allowSecondAccept.countDown()
            job.join()

            assertTrue("Expected direct lease renewal during stream setup", leaseRenewCount.get() >= 1)
            assertTrue("Cancelled stream setup must stop early (<4 streams)", acceptedDataStreams.get() < 4)
        } finally {
            allowSecondAccept.countDown()
            runCatching { server.close() }
            serverThread.join(2_000L)
        }
    }
}

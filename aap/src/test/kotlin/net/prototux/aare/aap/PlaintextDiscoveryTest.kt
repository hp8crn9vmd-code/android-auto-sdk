package net.prototux.aare.aap

import aap_protobuf.service.control.message.ServiceDiscoveryResponseOuterClass.ServiceDiscoveryResponse
import net.prototux.aare.aap.sim.HeadUnitSimulator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** A plaintext response must not open a session after TLS authentication. */
class PlaintextDiscoveryTest {
    private var hu: HeadUnitSimulator? = null

    @After
    fun tearDown() { hu?.stop() }

    @Test
    fun rejectsPlaintextDiscoveryAfterTls() {
        val server = ServerSocket(0)
        val huSocket = Socket("127.0.0.1", server.localPort)
        val phoneSocket = server.accept()
        server.close()
        val running = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val closeReason = AtomicReference<String>()
        val simulator = HeadUnitSimulator(SocketTransport(huSocket), protocolMinor = 5, plaintextDiscovery = true)
        hu = simulator
        val id = loopbackPhone
        AapSession(
            SocketTransport(phoneSocket),
            PhoneIdentity(id.certificate, id.keyPair.private),
            PhoneDescription(deviceName = "Test phone", label = "AARE"),
            options = SessionOptions(pins = pinPeer(simulator.huCert.certificate), peerKey = "loopback"),
            callbacks = object : AapSession.Callbacks {
                override fun onServiceDiscovery(session: AapSession, response: ServiceDiscoveryResponse) = emptyList<ServiceChannel>()
                override fun onRunning(session: AapSession) = running.countDown()
                override fun onClosed(session: AapSession, reason: String, error: Throwable?) {
                    closeReason.set(reason)
                    closed.countDown()
                }
            },
        ).start()
        simulator.start()
        assertTrue("TLS should complete and discovery should start", simulator.discoveryRequest.await(5, TimeUnit.SECONDS))
        assertTrue("session should close", closed.await(15, TimeUnit.SECONDS))
        assertEquals("no service discovery response", closeReason.get())
        assertFalse("plaintext discovery opened the session", running.count == 0L)
    }
}

package auto.phone.sdk

import net.prototux.aare.aap.PhoneDescription
import net.prototux.aare.aap.PhoneIdentity
import net.prototux.aare.aap.SocketTransport
import net.prototux.aare.aap.Transport
import net.prototux.aare.aap.loopbackPhone
import net.prototux.aare.aap.pinPeer
import net.prototux.aare.aap.sim.HeadUnitSimulator
import java.io.Closeable
import java.net.ServerSocket
import java.net.Socket

/** A session connected to the simulated head unit over a local socket. */
internal class SimulatedCar(
    listener: ProjectionListener,
    config: (HeadUnitSimulator) -> ProjectionConfig = ::pinnedConfig,
    unit: (Transport) -> HeadUnitSimulator = { HeadUnitSimulator(it) },
) : Closeable {
    val hu: HeadUnitSimulator
    val session: ProjectionSession
    private val phoneSocket: Socket

    init {
        ServerSocket(0).use { server ->
            phoneSocket = Socket("127.0.0.1", server.localPort)
            hu = unit(SocketTransport(server.accept()))
        }
        session = ProjectionSession.start(Routes.custom { SocketTransport(phoneSocket) }, config(hu), listener)
        hu.start()
    }

    override fun close() {
        session.close()
        hu.stop()
        phoneSocket.close()
    }

    companion object {
        val identity = PhoneIdentity(loopbackPhone.certificate, loopbackPhone.keyPair.private)

        fun pinnedConfig(hu: HeadUnitSimulator) = ProjectionConfig(
            identity, PhoneDescription("Test phone", "SDK"), pins = pinPeer(hu.huCert.certificate), peerKey = "loopback",
        )
    }
}

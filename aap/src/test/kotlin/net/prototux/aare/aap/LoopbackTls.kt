package net.prototux.aare.aap

import net.prototux.aare.aap.cert.SelfSignedCertificate
import java.security.cert.X509Certificate

internal val loopbackPhone = SelfSignedCertificate.generate("Loopback phone")

internal fun pinPeer(certificate: X509Certificate): PinStore =
    MemoryPinStore().apply { add("loopback", fingerprint(certificate)) }

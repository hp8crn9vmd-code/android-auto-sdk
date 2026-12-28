package net.prototux.aare.aap

import net.prototux.aare.aap.cert.SelfSignedCertificate
import java.security.cert.X509Certificate

val loopbackPhone = SelfSignedCertificate.generate("Loopback phone")

fun pinPeer(certificate: X509Certificate): PinStore =
    MemoryPinStore().apply { add("loopback", fingerprint(certificate)) }

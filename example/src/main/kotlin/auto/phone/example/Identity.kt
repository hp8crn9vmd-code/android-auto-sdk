package auto.phone.example

import android.content.Context
import net.prototux.aare.aap.PhoneIdentity
import net.prototux.aare.aap.cert.SelfSignedCertificate
import net.prototux.aare.aap.fingerprint
import java.security.KeyFactory
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec

/**
 * A self-signed identity made on this phone, for a bench head unit that pins it. A car on the road refuses it:
 * supply the identity you are authorized to use, and keep its key in Android Keystore or your own secure storage.
 */
internal object Identity {
    private const val CERTIFICATE = "bench-certificate.der"
    private const val KEY = "bench-key.der"

    fun pin(context: Context): String = fingerprint(get(context).certificate)

    @Synchronized
    fun get(context: Context): PhoneIdentity {
        val certificate = context.getFileStreamPath(CERTIFICATE)
        val key = context.getFileStreamPath(KEY)
        if (!certificate.exists() || !key.exists()) {
            val made = SelfSignedCertificate.generate("Android Auto SDK example")
            key.writeBytes(made.keyPair.private.encoded)
            certificate.writeBytes(made.certificate.encoded)
        }
        val parsed = certificate.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) } as X509Certificate
        return PhoneIdentity(parsed, KeyFactory.getInstance(parsed.publicKey.algorithm).generatePrivate(PKCS8EncodedKeySpec(key.readBytes())))
    }
}

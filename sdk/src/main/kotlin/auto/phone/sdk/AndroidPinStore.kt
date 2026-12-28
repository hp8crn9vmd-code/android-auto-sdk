package auto.phone.sdk

import android.content.Context
import net.prototux.aare.aap.PinStore

/**
 * Persists approved head-unit certificate fingerprints in app-private preferences.
 * Acquire and verify a fingerprint out of band before calling [add].
 */
class AndroidPinStore(context: Context) : PinStore {
    private val preferences = context.applicationContext.getSharedPreferences(
        "android-auto-peer-pins", Context.MODE_PRIVATE,
    )

    override fun get(peerKey: String): Set<String> = synchronized(preferences) {
        preferences.getStringSet(peerKey, null)?.toSet().orEmpty()
    }

    override fun add(peerKey: String, sha256: String) {
        require(peerKey.isNotBlank() && FINGERPRINT.matches(sha256))
        synchronized(preferences) {
            check(preferences.edit().putStringSet(peerKey, get(peerKey) + sha256).commit()) {
                "could not save the head-unit fingerprint"
            }
        }
    }

    /** Forgets the approved fingerprints for this peer. Also end any currently authorized session. */
    fun forget(peerKey: String) {
        synchronized(preferences) {
            check(preferences.edit().remove(peerKey).commit()) {
                "could not remove the head-unit fingerprints"
            }
        }
    }

    private companion object {
        val FINGERPRINT = Regex("[a-f0-9]{64}")
    }
}

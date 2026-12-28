// Drives the example app on a running emulator from a simulated head unit on this computer. It checks what unit
// tests cannot: TLS on Android, consent, the virtual display, GL, the encoder and playback capture.
import aap_protobuf.service.control.message.AudioFocusRequestTypeOuterClass.AudioFocusRequestType
import aap_protobuf.service.control.message.UpdateUiConfigRequestOuterClass.UpdateUiConfigRequest
import aap_protobuf.service.media.shared.message.InsetsOuterClass.Insets
import aap_protobuf.service.media.shared.message.UiConfigOuterClass.UiConfig
import net.prototux.aare.aap.MemoryPinStore
import net.prototux.aare.aap.SocketTransport
import net.prototux.aare.aap.cert.SelfSignedCertificate
import net.prototux.aare.aap.fingerprint
import net.prototux.aare.aap.sim.HeadUnitSimulator
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.system.exitProcess

const val APP = "auto.phone.example"
const val TAG = "AutoExample"
const val PORT = 5277
const val WIDTH = 1280
const val HEIGHT = 720

/** Multiplies every wait, for an emulator without hardware acceleration. */
val patience = System.getenv("EMULATOR_PATIENCE")?.toLong() ?: 1L

fun run(vararg command: String): ByteArray {
    val process = ProcessBuilder(*command).redirectErrorStream(true).start()
    process.outputStream.close()
    val killer = thread(isDaemon = true) { if (!process.waitFor(60 * patience, TimeUnit.SECONDS)) process.destroyForcibly() }
    val output = process.inputStream.readBytes()
    killer.join()
    return output
}

fun adb(vararg args: String) = run("adb", *args).decodeToString()
fun appLog() = adb("logcat", "-d", "-v", "brief", "-s", "$TAG:V").lines()

fun waitFor(what: String, seconds: Long = 30, ready: () -> Boolean) {
    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds * patience)
    while (!ready()) {
        check(System.nanoTime() < end) { "$what: not within ${seconds * patience} s" }
        Thread.sleep(250)
    }
}

fun waitLog(text: String) = waitFor("\"$text\" in the app's log") { appLog().any { text in it } }

/** The H.264 stream of one connection. */
class Recording : OutputStream() {
    private val bytes = ByteArrayOutputStream()
    val keyFrames = AtomicInteger()

    override fun write(value: Int) = error("the simulator writes whole messages")

    override fun write(data: ByteArray, offset: Int, length: Int) {
        synchronized(bytes) { bytes.write(data, offset, length) }
        for (i in offset until offset + length - 3) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte() && (data[i + 3].toInt() and 31) == 5) {
                keyFrames.incrementAndGet()
                return
            }
        }
    }

    /** The newest picture's brightness, decoded by ffmpeg, an independent decoder. */
    fun picture(): Picture {
        val stream = File.createTempFile("projection", ".h264")
        val pictures = File.createTempFile("projection", ".gray")
        try {
            stream.writeBytes(synchronized(bytes) { bytes.toByteArray() })
            val log = run("ffmpeg", "-v", "error", "-y", "-f", "h264", "-i", stream.path, "-f", "rawvideo", "-pix_fmt", "gray", pictures.path)
            val size = WIDTH * HEIGHT
            val count = (pictures.length() / size).toInt()
            check(count > 0) { "ffmpeg decoded no picture: ${log.decodeToString()}" }
            pictures.inputStream().use {
                it.skipNBytes((count - 1L) * size)
                return Picture(it.readNBytes(size))
            }
        } finally {
            stream.delete()
            pictures.delete()
        }
    }
}

class Picture(private val gray: ByteArray) {
    /** The part of the area, in percent, that is brighter than the black around the phone's screen. */
    fun bright(x: IntRange, y: IntRange): Int {
        var bright = 0
        for (row in y) for (column in x) if ((gray[row * WIDTH + column].toInt() and 0xff) > 90) bright++
        return bright * 100 / (x.count() * y.count())
    }
}

fun margins(top: Int, bottom: Int): UiConfig = UiConfig.newBuilder()
    .setMargins(Insets.newBuilder().setTop(top).setBottom(bottom))
    .setContentInsets(Insets.newBuilder().setLeft(80)).build()

/** Accepts the app's connections; each gets a new simulated head unit with the same certificate. */
class Bench(phonePin: String) : AutoCloseable {
    class Link(val hu: HeadUnitSimulator, val video: Recording)

    val links = LinkedBlockingQueue<Link>()
    val certificate = SelfSignedCertificate.generate("Emulator test head unit")
    private val server = ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"))

    init {
        adb("reverse", "tcp:$PORT", "tcp:$PORT")
        check("tcp:$PORT" in adb("reverse", "--list")) { "adb reverse did not take the port" }
        thread(isDaemon = true) {
            try {
                while (true) {
                    val video = Recording()
                    val hu = HeadUnitSimulator(
                        SocketTransport(server.accept()), WIDTH, HEIGHT, videoOut = video, videoUiConfig = margins(60, 60),
                        huCert = certificate, phonePins = MemoryPinStore().apply { add("loopback", phonePin) },
                    )
                    hu.start()
                    links += Link(hu, video)
                }
            } catch (_: IOException) {
            }
        }
    }

    fun next(step: String): Link {
        val link = checkNotNull(links.poll(60 * patience, TimeUnit.SECONDS)) { "$step: the app did not connect" }
        waitFor("$step: 30 video frames", 60) {
            check(link.hu.closed.count > 0) { "$step: the app closed the link (${link.hu.error})" }
            link.hu.videoFrames.get() >= 30
        }
        println("$step: ${link.hu.videoFrames.get()} frames, protocol and TLS up")
        return link
    }

    override fun close() = server.close()
}

/** Taps the button of the consent dialog that has one of these labels. */
fun consent(vararg labels: String) {
    val node = Regex("""<node [^>]*text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)]\[(\d+),(\d+)]"""")
    waitFor("a consent dialog with ${labels.toList()}", 60) {
        adb("shell", "uiautomator", "dump", "/sdcard/consent.xml")
        val button = node.findAll(adb("shell", "cat", "/sdcard/consent.xml"))
            .firstOrNull { match -> labels.any { it.equals(match.groupValues[1], ignoreCase = true) } } ?: return@waitFor false
        val (left, top, right, bottom) = button.groupValues.drop(2).map { it.toInt() }
        adb("shell", "input", "tap", "${(left + right) / 2}", "${(top + bottom) / 2}")
        true
    }
}

fun launch(vararg extras: String) = adb("shell", "am", "start", "-W", "-n", "$APP/.MainActivity", *extras)
fun stop() = adb("shell", "am", "force-stop", APP)

// Columns of the phone's upright screen in the content area, which is 1200 wide from the 80th column.
val INSIDE = 600..760
val BESIDE = 0..400

fun checkPicture(link: Bench.Link, step: String, top: Int, height: Int) {
    fun row(percent: Int) = top + height * percent / 100
    var seen = ""
    waitFor("$step: the phone's screen in its place") {
        val picture = link.video.picture()
        val screen = picture.bright(INSIDE, row(17)..row(88))
        val edge = picture.bright(INSIDE, row(90)..row(92)) // Just above the phone's navigation bar.
        val above = if (top > 4) picture.bright(0 until WIDTH, 0 until top - 3) else 0
        val below = picture.bright(0 until WIDTH, top + height + 3 until HEIGHT)
        val beside = picture.bright(BESIDE, 0 until HEIGHT)
        seen = "screen $screen% bright, lower edge $edge%, above $above%, below $below%, beside $beside%"
        println("  $seen")
        screen > 70 && edge > 70 && above == 0 && below == 0 && beside == 0
    }
    println("$step: in place")
}

fun main() {
    val api = adb("shell", "getprop", "ro.build.version.sdk").trim()
    println("Emulator API $api")
    adb("shell", "settings", "put", "system", "accelerometer_rotation", "0")
    adb("shell", "pm", "grant", APP, "android.permission.RECORD_AUDIO")
    adb("logcat", "-c")
    launch()
    waitLog("phone pin ")
    val pin = appLog().first { "phone pin " in it }.substringAfter("phone pin ").trim()
    stop()

    Bench(pin).use { bench ->
        val extras = arrayOf("--ei", "port", "$PORT", "--es", "carPin", fingerprint(bench.certificate.certificate))
        launch(*extras)
        waitLog("consent requested")
        consent("Cancel")
        waitLog("consent denied")
        Thread.sleep(3_000)
        check(bench.links.isEmpty()) { "the app connected without consent" }
        println("Consent denied: nothing captured, no connection")
        stop()

        adb("logcat", "-c")
        launch(*extras)
        waitLog("consent requested")
        consent("Start now", "Start", "Share screen")
        var link = bench.next("Consent granted")
        checkPicture(link, "Margins", top = 60, height = 600)

        val screen = link.hu.let { hu ->
            hu.tap(680, 360) // The middle of the content area, on a panel that covers the 600 visible rows.
            waitLog("touch ACTION_DOWN at ")
            appLog().first { "touch ACTION_DOWN at " in it }.substringAfter(" at ").trim()
        }
        val (x, y, width, height) = Regex("\\d+").findAll(screen).map { it.value.toInt() }.toList()
        check(abs(x - width / 2) <= 3 && abs(y - height / 2) <= 3) { "a touch in the middle arrived at $screen" }
        link.hu.tap(100, 360)
        waitLog("touch ACTION_DOWN beside the screen")
        println("Touch: the middle arrives at $screen")

        check(link.hu.navPositions.poll(30, TimeUnit.SECONDS)?.stepDistance?.distance?.meters == 350) { "no guidance" }
        check(link.hu.tracks.poll(30, TimeUnit.SECONDS)?.song == "Test tone") { "no track" }
        println("Guidance and track: received")

        waitFor("sound from the phone") { link.hu.audioChunks.get() > 20 }
        check(link.hu.audioFocusRequests.poll() == AudioFocusRequestType.AUDIO_FOCUS_GAIN) { "sound without audio focus" }
        println("Sound: ${link.hu.audioChunks.get()} messages after the car gave focus")

        link.hu.updateUiConfig(UpdateUiConfigRequest.newBuilder().setUiConfig(margins(0, 180)).build())
        check(link.hu.uiConfigReplies.poll(30 * patience, TimeUnit.SECONDS)?.margins?.bottom == 180) { "the layout change was not confirmed" }
        checkPicture(link, "Margins changed while streaming", top = 0, height = 540)

        val old = link.hu
        old.stop()
        link = bench.next("Reconnect with the same consent")
        checkPicture(link, "Margins after the reconnect", top = 60, height = 600)
        waitFor("sound after the reconnect") { link.hu.audioChunks.get() > 20 }

        adb("shell", "input", "tap", "${width / 2}", "${height / 2}")
        waitLog("demo stopped")
        waitFor("audio focus given back after silence") { AudioFocusRequestType.AUDIO_FOCUS_RELEASE in link.hu.audioFocusRequests }
        println("Silence: the car got its audio focus back")
        waitFor("a still screen") { val before = link.hu.videoFrames.get(); Thread.sleep(3_000); link.hu.videoFrames.get() - before <= 3 }
        link.hu.requestFocusNative()
        waitFor("the stream stops for the car's own screen") { link.hu.videoStops.get() > 0 }
        val keyFrames = link.video.keyFrames.get()
        link.hu.requestFocusProjected()
        waitFor("a key frame from a still screen", 10) { link.video.keyFrames.get() > keyFrames }
        println("Still screen: a key frame came when the car showed the projection again")

        val log = appLog()
        check(log.none { "capture failed" in it }) { "capture failed" }
        stop()
        waitFor("the link closes with the app") { link.hu.closed.count == 0L }
    }
    val crashes = adb("logcat", "-d", "-v", "brief").lines().filter { "FATAL EXCEPTION" in it || "ANR in $APP" in it }
    check(crashes.isEmpty()) { crashes.joinToString("\n") }
    println("Emulator test PASS (API $api)")
    exitProcess(0)
}

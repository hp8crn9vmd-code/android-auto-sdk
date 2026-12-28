package auto.phone.sdk

import aap_protobuf.service.navigationstatus.message.NavigationCueOuterClass.NavigationCue
import aap_protobuf.service.navigationstatus.message.NavigationCurrentPositionOuterClass.NavigationCurrentPosition
import aap_protobuf.service.navigationstatus.message.NavigationDestinationDistanceOuterClass.NavigationDestinationDistance
import aap_protobuf.service.navigationstatus.message.NavigationDestinationOuterClass.NavigationDestination
import aap_protobuf.service.navigationstatus.message.NavigationDistanceOuterClass.NavigationDistance
import aap_protobuf.service.navigationstatus.message.NavigationDistanceOuterClass.NavigationDistance.DistanceUnits
import aap_protobuf.service.navigationstatus.message.NavigationManeuverOuterClass.NavigationManeuver
import aap_protobuf.service.navigationstatus.message.NavigationManeuverOuterClass.NavigationManeuver.NavigationType
import aap_protobuf.service.navigationstatus.message.NavigationNextTurnDistanceEventOuterClass.NavigationNextTurnDistanceEvent
import aap_protobuf.service.navigationstatus.message.NavigationNextTurnEventOuterClass.NavigationNextTurnEvent
import aap_protobuf.service.navigationstatus.message.NavigationNextTurnEventOuterClass.NavigationNextTurnEvent.NextTurnEnum
import aap_protobuf.service.navigationstatus.message.NavigationNextTurnEventOuterClass.NavigationNextTurnEvent.TurnSide
import aap_protobuf.service.navigationstatus.message.NavigationRoadOuterClass.NavigationRoad
import aap_protobuf.service.navigationstatus.message.NavigationStateOuterClass.NavigationState
import aap_protobuf.service.navigationstatus.message.NavigationStepDistanceOuterClass.NavigationStepDistance
import aap_protobuf.service.navigationstatus.message.NavigationStepOuterClass.NavigationStep
import com.google.protobuf.ByteString
import java.util.Locale

/** A distance in the unit it is shown in, such as 1.2 [DistanceUnits.KILOMETERS_P1] (one decimal) or 350 [DistanceUnits.METERS]. */
data class TravelDistance(val value: Double, val unit: DistanceUnits) {
    init {
        require(value.isFinite() && value >= 0)
    }

    val meters: Int get() = (value * when (unit) {
        DistanceUnits.KILOMETERS, DistanceUnits.KILOMETERS_P1 -> 1000.0
        DistanceUnits.MILES, DistanceUnits.MILES_P1 -> 1609.344
        DistanceUnits.FEET -> 0.3048
        DistanceUnits.YARDS -> 0.9144
        else -> 1.0
    }).toInt()

    internal fun text(): String = when (unit) {
        DistanceUnits.KILOMETERS_P1, DistanceUnits.MILES_P1 -> String.format(Locale.ROOT, "%.1f", value)
        else -> value.toLong().toString()
    }
}

/** What is left of the route. [arrivalTime] is text for the driver, such as "14:35". */
data class Arrival(
    val address: String = "",
    val distance: TravelDistance? = null,
    val seconds: Long? = null,
    val arrivalTime: String = "",
)

/** What the car's instrument cluster takes. The image size is null if it draws turns by itself. */
data class NavigationDisplay(val imageWidth: Int?, val imageHeight: Int?)

/**
 * The next turn for the car's instrument cluster. [road] is the road to turn into and [instruction] the text to
 * show. [turnImage] is a PNG, used only by a cluster whose [NavigationDisplay] has an image size.
 */
class Guidance(
    val maneuver: NavigationType,
    val road: String = "",
    val instruction: String = "",
    val distance: TravelDistance? = null,
    val secondsToTurn: Long? = null,
    val roundaboutExit: Int = 0,
    val roundaboutAngle: Int = 0,
    val currentRoad: String = "",
    val arrival: Arrival? = null,
    val turnImage: ByteArray? = null,
) {
    init {
        require(turnImage == null || isPng(turnImage)) { "the turn image must be a PNG of at most $MAX_IMAGE bytes" }
    }

    /*
     * Cars from protocol 1.6 on read the state and position, older ones the turn and distance events.
     * The conversion follows AARE's NavStatusBridge (GPL-3.0, see README.md).
     */
    internal fun state(): NavigationState = NavigationState.newBuilder().apply {
        val turn = NavigationManeuver.newBuilder().setType(plainFerry(maneuver))
        if (roundaboutExit > 0) turn.setRoundaboutExitNumber(roundaboutExit)
        if (roundaboutAngle > 0) turn.setRoundaboutExitAngle(roundaboutAngle)
        val step = NavigationStep.newBuilder().setManeuver(turn)
        if (road.isNotEmpty()) step.setRoad(NavigationRoad.newBuilder().setName(road))
        if (instruction.isNotEmpty()) step.setCue(NavigationCue.newBuilder().addAlternateText(instruction))
        addSteps(step)
        arrival?.let { addDestinations(NavigationDestination.newBuilder().setAddress(it.address)) }
    }.build()

    internal fun position(): NavigationCurrentPosition = NavigationCurrentPosition.newBuilder().apply {
        if (distance != null || secondsToTurn != null) {
            val step = NavigationStepDistance.newBuilder()
            distance?.let { step.setDistance(message(it)) }
            secondsToTurn?.let { step.setTimeToStepSeconds(it.coerceAtLeast(0)) }
            setStepDistance(step)
        }
        arrival?.let {
            val left = NavigationDestinationDistance.newBuilder().setEstimatedTimeAtArrival(it.arrivalTime)
            it.distance?.let { distance -> left.setDistance(message(distance)) }
            it.seconds?.let { seconds -> left.setTimeToArrivalSeconds(seconds.coerceAtLeast(0)) }
            addDestinationDistances(left)
        }
        this@Guidance.currentRoad.takeIf { it.isNotEmpty() }?.let { setCurrentRoad(NavigationRoad.newBuilder().setName(it)) }
    }.build()

    internal fun turnEvent(withImage: Boolean): NavigationNextTurnEvent = NavigationNextTurnEvent.newBuilder().apply {
        setRoad(this@Guidance.road.ifEmpty { instruction })
        setEvent(turnKind(maneuver))
        setTurnSide(turnSide(maneuver))
        if (roundaboutExit > 0) setTurnNumber(roundaboutExit)
        if (roundaboutAngle > 0) setTurnAngle(roundaboutAngle)
        if (withImage) turnImage?.let { setImage(ByteString.copyFrom(it)) }
    }.build()

    internal fun distanceEvent(): NavigationNextTurnDistanceEvent? = distance?.let {
        NavigationNextTurnDistanceEvent.newBuilder()
            .setDistanceMeters(it.meters)
            .setTimeToTurnSeconds((secondsToTurn ?: 0).coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
            .setDisplayDistanceE3((it.value * 1000).toInt())
            .setDisplayDistanceUnit(NavigationNextTurnDistanceEvent.DistanceUnits.forNumber(it.unit.number))
            .build()
    }

    private fun message(distance: TravelDistance) = NavigationDistance.newBuilder()
        .setMeters(distance.meters).setDisplayValue(distance.text()).setDisplayUnits(distance.unit)
}

/** Cars know the ferries without a side; the sided ones came later. */
private fun plainFerry(type: NavigationType): NavigationType = when (type) {
    NavigationType.FERRY_BOAT_LEFT, NavigationType.FERRY_BOAT_RIGHT -> NavigationType.FERRY_BOAT
    NavigationType.FERRY_TRAIN_LEFT, NavigationType.FERRY_TRAIN_RIGHT -> NavigationType.FERRY_TRAIN
    else -> type
}

/** Clockwise roundabouts, driven on the left, turn left; the others turn right. */
internal fun turnSide(type: NavigationType): TurnSide = when {
    type.name.endsWith("_LEFT") || type.name.contains("_CW") -> TurnSide.LEFT
    type.name.endsWith("_RIGHT") || type.name.contains("_CCW") -> TurnSide.RIGHT
    else -> TurnSide.UNSPECIFIED
}

internal fun turnKind(type: NavigationType): NextTurnEnum = when (type) {
    NavigationType.UNKNOWN -> NextTurnEnum.UNKNOWN
    NavigationType.DEPART -> NextTurnEnum.DEPART
    NavigationType.NAME_CHANGE -> NextTurnEnum.NAME_CHANGE
    NavigationType.KEEP_LEFT, NavigationType.KEEP_RIGHT,
    NavigationType.TURN_SLIGHT_LEFT, NavigationType.TURN_SLIGHT_RIGHT -> NextTurnEnum.SLIGHT_TURN
    NavigationType.TURN_NORMAL_LEFT, NavigationType.TURN_NORMAL_RIGHT -> NextTurnEnum.TURN
    NavigationType.TURN_SHARP_LEFT, NavigationType.TURN_SHARP_RIGHT -> NextTurnEnum.SHARP_TURN
    NavigationType.U_TURN_LEFT, NavigationType.U_TURN_RIGHT -> NextTurnEnum.U_TURN
    NavigationType.ON_RAMP_SLIGHT_LEFT, NavigationType.ON_RAMP_SLIGHT_RIGHT,
    NavigationType.ON_RAMP_NORMAL_LEFT, NavigationType.ON_RAMP_NORMAL_RIGHT,
    NavigationType.ON_RAMP_SHARP_LEFT, NavigationType.ON_RAMP_SHARP_RIGHT,
    NavigationType.ON_RAMP_U_TURN_LEFT, NavigationType.ON_RAMP_U_TURN_RIGHT -> NextTurnEnum.ON_RAMP
    NavigationType.OFF_RAMP_SLIGHT_LEFT, NavigationType.OFF_RAMP_SLIGHT_RIGHT,
    NavigationType.OFF_RAMP_NORMAL_LEFT, NavigationType.OFF_RAMP_NORMAL_RIGHT -> NextTurnEnum.OFF_RAMP
    NavigationType.FORK_LEFT, NavigationType.FORK_RIGHT -> NextTurnEnum.FORK
    NavigationType.MERGE_LEFT, NavigationType.MERGE_RIGHT, NavigationType.MERGE_SIDE_UNSPECIFIED -> NextTurnEnum.MERGE
    NavigationType.ROUNDABOUT_ENTER_AND_EXIT_CW, NavigationType.ROUNDABOUT_ENTER_AND_EXIT_CW_WITH_ANGLE,
    NavigationType.ROUNDABOUT_ENTER_AND_EXIT_CCW, NavigationType.ROUNDABOUT_ENTER_AND_EXIT_CCW_WITH_ANGLE ->
        NextTurnEnum.ROUNDABOUT_ENTER_AND_EXIT
    NavigationType.ROUNDABOUT_ENTER_CW, NavigationType.ROUNDABOUT_ENTER_CCW -> NextTurnEnum.ROUNDABOUT_ENTER
    NavigationType.ROUNDABOUT_EXIT_CW, NavigationType.ROUNDABOUT_EXIT_CCW -> NextTurnEnum.ROUNDABOUT_EXIT
    NavigationType.STRAIGHT -> NextTurnEnum.STRAIGHT
    NavigationType.FERRY_BOAT, NavigationType.FERRY_BOAT_LEFT, NavigationType.FERRY_BOAT_RIGHT -> NextTurnEnum.FERRY_BOAT
    NavigationType.FERRY_TRAIN, NavigationType.FERRY_TRAIN_LEFT, NavigationType.FERRY_TRAIN_RIGHT -> NextTurnEnum.FERRY_TRAIN
    NavigationType.DESTINATION, NavigationType.DESTINATION_STRAIGHT,
    NavigationType.DESTINATION_LEFT, NavigationType.DESTINATION_RIGHT -> NextTurnEnum.DESTINATION
}

internal const val MAX_IMAGE = 1024 * 1024
private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

internal fun isPng(image: ByteArray): Boolean =
    image.size in PNG_SIGNATURE.size..MAX_IMAGE && PNG_SIGNATURE.indices.all { image[it] == PNG_SIGNATURE[it] }

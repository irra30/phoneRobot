package com.robolink.mavlink

data class VehicleState(
    val lastHeartbeatMs: Long = 0,
    val type: Int = 0,
    val autopilot: Int = 0,
    val armed: Boolean = false,
    val customMode: Long = 0,
    val systemStatus: Int = 0,
    val rollDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val yawDeg: Float = 0f,
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    val altMsl: Float = 0f,
    val altRel: Float = 0f,
    val groundSpeed: Float = 0f,
    val airSpeed: Float = 0f,
    val climb: Float = 0f,
    val heading: Int = 0,
    val throttle: Int = 0,
    val batteryV: Float = 0f,
    val batteryA: Float = -1f,
    val batteryPct: Int = -1,
    val gpsFix: Int = 0,
    val sats: Int = 0,
    val hdop: Float = 0f,
) {
    val hasPosition get() = lat != 0.0 || lon != 0.0
    val vehicleClass get() = VehicleClass.of(type)
    val modeName get() = FlightModes.name(this)
    val gpsFixName get() = when (gpsFix) {
        0, 1 -> "NO FIX"; 2 -> "2D"; 3 -> "3D"; 4 -> "DGPS"; 5 -> "RTK F"; 6 -> "RTK"; else -> "?"
    }
}

enum class VehicleClass {
    COPTER, PLANE, ROVER, SUB, UNKNOWN;

    companion object {
        fun of(type: Int) = when (type) {
            2, 3, 4, 13, 14, 15, 29 -> COPTER
            1, 16, 19, 20, 21, 22, 23, 24, 25 -> PLANE
            10, 11 -> ROVER
            12 -> SUB
            else -> UNKNOWN
        }
    }
}

/** p2/p3 are param2/param3 of MAV_CMD_DO_SET_MODE (param1 = custom mode flag). */
data class FlightMode(val name: String, val p2: Float, val p3: Float = 0f)

object FlightModes {
    private const val AP_ARDUPILOT = 3
    private const val AP_PX4 = 12

    private val copter = mapOf(
        0 to "STABILIZE", 1 to "ACRO", 2 to "ALT_HOLD", 3 to "AUTO", 4 to "GUIDED", 5 to "LOITER",
        6 to "RTL", 7 to "CIRCLE", 9 to "LAND", 11 to "DRIFT", 13 to "SPORT", 14 to "FLIP",
        15 to "AUTOTUNE", 16 to "POSHOLD", 17 to "BRAKE", 18 to "THROW", 20 to "GUIDED_NOGPS",
        21 to "SMART_RTL", 23 to "FOLLOW", 24 to "ZIGZAG", 27 to "AUTO_RTL",
    )
    private val rover = mapOf(
        0 to "MANUAL", 1 to "ACRO", 3 to "STEERING", 4 to "HOLD", 5 to "LOITER", 6 to "FOLLOW",
        7 to "SIMPLE", 10 to "AUTO", 11 to "RTL", 12 to "SMART_RTL", 15 to "GUIDED", 16 to "INITIALISING",
    )
    private val plane = mapOf(
        0 to "MANUAL", 1 to "CIRCLE", 2 to "STABILIZE", 3 to "TRAINING", 4 to "ACRO", 5 to "FBWA",
        6 to "FBWB", 7 to "CRUISE", 8 to "AUTOTUNE", 10 to "AUTO", 11 to "RTL", 12 to "LOITER",
        13 to "TAKEOFF", 15 to "GUIDED", 17 to "QSTABILIZE", 18 to "QHOVER", 19 to "QLOITER",
        20 to "QLAND", 21 to "QRTL",
    )
    private val sub = mapOf(0 to "STABILIZE", 1 to "ACRO", 2 to "ALT_HOLD", 3 to "AUTO", 4 to "GUIDED", 7 to "CIRCLE", 9 to "SURFACE", 16 to "POSHOLD", 19 to "MANUAL")

    private val px4 = listOf(
        FlightMode("MANUAL", 1f), FlightMode("STABILIZED", 7f), FlightMode("ALTITUDE", 2f),
        FlightMode("POSITION", 3f), FlightMode("HOLD", 4f, 3f), FlightMode("MISSION", 4f, 4f),
        FlightMode("RETURN", 4f, 5f), FlightMode("LAND", 4f, 6f), FlightMode("TAKEOFF", 4f, 2f),
        FlightMode("ACRO", 5f), FlightMode("OFFBOARD", 6f),
    )

    private fun apTable(v: VehicleState) = when (v.vehicleClass) {
        VehicleClass.ROVER -> rover
        VehicleClass.PLANE -> plane
        VehicleClass.SUB -> sub
        else -> copter
    }

    fun name(v: VehicleState): String = when (v.autopilot) {
        AP_PX4 -> {
            val main = ((v.customMode shr 16) and 0xff).toFloat()
            val subm = ((v.customMode shr 24) and 0xff).toFloat()
            px4.firstOrNull { it.p2 == main && (main != 4f || it.p3 == subm) }?.name ?: "PX4 ${v.customMode}"
        }
        0 -> "—"
        else -> apTable(v)[v.customMode.toInt()] ?: "MODE ${v.customMode}"
    }

    /** Modes shown in the quick-select menu. */
    fun quick(v: VehicleState): List<FlightMode> {
        if (v.autopilot == AP_PX4) return px4
        val wanted = when (v.vehicleClass) {
            VehicleClass.ROVER -> listOf("MANUAL", "HOLD", "LOITER", "GUIDED", "AUTO", "RTL", "SMART_RTL", "ACRO", "STEERING")
            VehicleClass.PLANE -> listOf("MANUAL", "FBWA", "CRUISE", "LOITER", "AUTO", "RTL", "GUIDED", "QHOVER", "QLOITER", "QLAND", "QRTL")
            VehicleClass.SUB -> listOf("MANUAL", "STABILIZE", "ALT_HOLD", "POSHOLD", "AUTO", "SURFACE")
            else -> listOf("STABILIZE", "ALT_HOLD", "LOITER", "POSHOLD", "GUIDED", "AUTO", "RTL", "SMART_RTL", "LAND", "BRAKE")
        }
        val t = apTable(v)
        return wanted.mapNotNull { name -> t.entries.firstOrNull { it.value == name }?.let { FlightMode(name, it.key.toFloat()) } }
    }

    fun find(v: VehicleState, vararg names: String): FlightMode? =
        names.firstNotNullOfOrNull { n -> quick(v).firstOrNull { it.name == n } }
}

package com.dogecoding.android_embedded.inertia.components.compact_field_stream

/**
 * Provisional CompactFieldStream vocabulary mirroring
 * `Inertia/src/Components/CompactFieldStream/Vocabulary.h`.
 *
 * Numeric values and ordering MUST stay wire-exact with the C++ header.
 */
enum class CfsConcept(val id: ULong, val displayName: String) {
    ID(0uL, "Id"),
    DEVICE(1uL, "Device"),
    FIRMWARE(2uL, "Firmware"),
    VERSION(3uL, "Version"),
    BOOT(4uL, "Boot"),
    ODOMETER(5uL, "Odometer"),
    BODY(6uL, "Body"),
    INSTALLATION(7uL, "Installation"),
    START_DATE(8uL, "StartDate"),
    MOTOR(9uL, "Motor"),
    BATTERY(10uL, "Battery"),
    SENSOR(11uL, "Sensor"),
    CONTROLLER(12uL, "Controller"),
    OUTPUT(13uL, "Output"),
    ERROR(14uL, "Error"),
    SAMPLE(15uL, "Sample"),
    ACCELEROMETER(16uL, "Accelerometer"),
    GYROSCOPE(17uL, "Gyroscope"),
    MAGNETOMETER(18uL, "Magnetometer"),
    CHARGE(19uL, "Charge"),
    COMMAND(20uL, "Command"),
    DASHBOARD(21uL, "Dashboard"),
    TELEMETRY(22uL, "Telemetry"),
    ACCELERATOR(23uL, "Accelerator"),
    BRAKE(24uL, "Brake"),
    STEERING(25uL, "Steering"),
    ORIENTATION(26uL, "Orientation"),
    ANGULAR_VELOCITY(27uL, "AngularVelocity"),
    CPU(28uL, "Cpu"),
    IMU(29uL, "Imu"),
    OPTICAL_FLOW(30uL, "OpticalFlow"),
    LOG(31uL, "Log"),
    CELL(32uL, "Cell"),
    CELL_GROUP(33uL, "CellGroup"),
    MODULE(34uL, "Module"),
    COOLANT(35uL, "Coolant"),
    INVERTER(36uL, "Inverter"),
    GRID(37uL, "Grid"),
    LOAD(38uL, "Load"),
    SHUNT(39uL, "Shunt"),
    DUCT(40uL, "Duct"),
    FILTER(41uL, "Filter"),
    DAMPER(42uL, "Damper"),
    VALVE(43uL, "Valve"),
    PUMP(44uL, "Pump"),
    AIR_QUALITY(45uL, "AirQuality"),
    GAS(46uL, "Gas"),
    LIQUID_LEVEL(47uL, "LiquidLevel"),
    FLOW(48uL, "Flow"),
    STATE_OF_CHARGE(49uL, "StateOfCharge"),
    STATE_OF_HEALTH(50uL, "StateOfHealth"),
    STATE_OF_FUNCTION(51uL, "StateOfFunction"),
    CYCLE(52uL, "Cycle"),
    VOLTAGE_SPREAD(53uL, "VoltageSpread"),
    CARBON_DIOXIDE(54uL, "CarbonDioxide"),
    CARBON_MONOXIDE(55uL, "CarbonMonoxide"),
    VOLATILE_ORGANIC_COMPOUNDS(56uL, "VolatileOrganicCompounds"),
    PARTICULATE_MATTER(57uL, "ParticulateMatter"),
    OPENING(58uL, "Opening");

    companion object {
        private val byId: Map<ULong, CfsConcept> = entries.associateBy { it.id }

        fun fromId(id: ULong): CfsConcept? = byId[id]
    }
}

enum class CfsNumeric(
    val code: Int,
    val displayName: String,
    val fixedComponentCount: Int = 0,
    val isLengthDelimited: Boolean = false,
    val prefersSignedDisplay: Boolean = false,
) {
    UTF8(4, "Utf8", isLengthDelimited = true),
    BYTE_ARRAY(5, "ByteArray", isLengthDelimited = true),
    VERSION(6, "Version"),
    VERSION_MAJOR(7, "VersionMajor"),
    VERSION_MINOR(8, "VersionMinor"),
    COUNTER(9, "Counter"),
    DATE_TIME(10, "DateTime"),
    UPTIME(11, "Uptime"),
    INDEX(12, "Index"),
    DISTANCE_METERS(13, "DistanceMeters"),
    DISTANCE_MILLIMETERS(14, "DistanceMillimeters"),
    HEIGHT_METERS(15, "HeightMeters"),
    HEIGHT_MILLIMETERS(16, "HeightMillimeters"),
    TEMPERATURE(17, "Temperature"),
    POSITION_IN_VEHICLE(18, "PositionInVehicle"),
    QUALITY(19, "Quality"),
    CODE(20, "Code"),
    STATUS(21, "Status"),
    VALIDITY(22, "Validity"),
    FRACTION_UNSIGNED_8(23, "FractionUnsigned8"),
    FRACTION_UNSIGNED_16(24, "FractionUnsigned16"),
    FRACTION_UNSIGNED_32(25, "FractionUnsigned32"),
    VOLTAGE_VOLTS(26, "VoltageVolts"),
    VOLTAGE_MILLIVOLTS(27, "VoltageMillivolts"),
    CURRENT(28, "Current", prefersSignedDisplay = true),
    POWER(29, "Power", prefersSignedDisplay = true),
    ENERGY(30, "Energy"),
    TEMPERATURE_DIFFERENCE(31, "TemperatureDifference", prefersSignedDisplay = true),
    TEMPERATURE_KELVIN(32, "TemperatureKelvin"),
    TEMPERATURE_CENTI_KELVIN(33, "TemperatureCentiKelvin"),
    TEMPERATURE_DIFFERENCE_KELVIN(34, "TemperatureDifferenceKelvin", prefersSignedDisplay = true),
    TEMPERATURE_DIFFERENCE_CENTI_KELVIN(
        35,
        "TemperatureDifferenceCentiKelvin",
        prefersSignedDisplay = true,
    ),
    ABSOLUTE_PRESSURE(36, "AbsolutePressure"),
    DIFFERENTIAL_PRESSURE(37, "DifferentialPressure", prefersSignedDisplay = true),
    RELATIVE_HUMIDITY(38, "RelativeHumidity"),
    DURATION(39, "Duration"),
    FREQUENCY(40, "Frequency"),
    ANGLE(41, "Angle", prefersSignedDisplay = true),
    VELOCITY(42, "Velocity", prefersSignedDisplay = true),
    ACCELERATION(43, "Acceleration", prefersSignedDisplay = true),
    SPECIFIC_FORCE(44, "SpecificForce", prefersSignedDisplay = true),
    TIMESTAMP(45, "Timestamp"),
    FRACTION_SIGNED_8(46, "FractionSigned8", prefersSignedDisplay = true),
    FRACTION_SIGNED_16(47, "FractionSigned16", prefersSignedDisplay = true),
    FRACTION_SIGNED_32(48, "FractionSigned32", prefersSignedDisplay = true),
    ENABLED(49, "Enabled"),
    EFFORT(50, "Effort", prefersSignedDisplay = true),
    ANGULAR_VELOCITY(51, "AngularVelocity", prefersSignedDisplay = true),
    VECTOR2_XY(52, "Vector2XY", fixedComponentCount = 2),
    VECTOR3_XYZ(53, "Vector3XYZ", fixedComponentCount = 3),
    VECTOR4_XYZW(54, "Vector4XYZW", fixedComponentCount = 4),
    EULER_ROLL_PITCH_YAW(55, "EulerRollPitchYaw", fixedComponentCount = 3, prefersSignedDisplay = true),
    QUATERNION_XYZW(56, "QuaternionXYZW", fixedComponentCount = 4, prefersSignedDisplay = true),
    RESISTANCE_MILLIOHMS(57, "ResistanceMilliohms"),
    RESISTANCE_MICROOHMS(58, "ResistanceMicroohms"),
    IMPEDANCE_MILLIOHMS(59, "ImpedanceMilliohms"),
    VOLTAGE_DIFFERENCE_MILLIVOLTS(60, "VoltageDifferenceMillivolts", prefersSignedDisplay = true),
    FLOW_LITERS_PER_MINUTE(61, "FlowLitersPerMinute"),
    FLOW_CUBIC_METERS_PER_HOUR(62, "FlowCubicMetersPerHour"),
    CONCENTRATION_PARTS_PER_MILLION(63, "ConcentrationPartsPerMillion"),
    CONCENTRATION_MICROGRAMS_PER_CUBIC_METER(64, "ConcentrationMicrogramsPerCubicMeter"),
    LEVEL_MILLIMETERS(65, "LevelMillimeters");

    companion object {
        private val byCode: Map<Int, CfsNumeric> = entries.associateBy { it.code }

        fun fromCode(code: Int): CfsNumeric? = byCode[code]
    }
}

object CompactFieldStreamVocabulary {

    fun isLengthDelimited(code: Int): Boolean =
        code == CfsNumeric.UTF8.code || code == CfsNumeric.BYTE_ARRAY.code

    fun fixedComponentCount(code: Int): Int =
        CfsNumeric.fromCode(code)?.fixedComponentCount ?: 0
}

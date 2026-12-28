package com.dogecoding.android_embedded.inertia.components.compact_field_stream

/**
 * CompactFieldStream v1 structural context vocabulary mirroring
 * `Inertia/src/Components/CompactFieldStream/Vocabulary.h`.
 *
 * Concept ID wire-cost tiers:
 * - `0..127` (1-byte ULEB128): hot core (odometry, devices, channels, power, buses, kinematics)
 * - `128..4095` (2-byte ULEB128): extended standard concepts (HVAC, environment, air quality)
 * - `4096..16383` (2-byte ULEB128): consumer private concepts
 *
 * Numeric values MUST stay wire-exact with the C++ header.
 */
enum class CfsConcept(val id: ULong, val displayName: String) {
    // --- 1-byte ULEB128 hot core (0..127) ---

    // Device, identity & auto-descriptive odometry (0..25)
    ID(0uL, "Id"),
    DEVICE(1uL, "Device"),
    HARDWARE(2uL, "Hardware"),
    SERIAL(3uL, "Serial"),
    FIRMWARE(4uL, "Firmware"),
    VERSION(5uL, "Version"),
    INSTALLATION(6uL, "Installation"),
    START(7uL, "Start"),
    ODOMETER(8uL, "Odometer"),
    BOOT(9uL, "Boot"),
    UPTIME(10uL, "Uptime"),
    ACTIVE_TIME(11uL, "ActiveTime"),
    IDLE_TIME(12uL, "IdleTime"),
    SESSION(13uL, "Session"),
    CYCLE(14uL, "Cycle"),
    RESET(15uL, "Reset"),
    WATCHDOG(16uL, "Watchdog"),
    CONFIG(17uL, "Config"),
    CALIBRATION(18uL, "Calibration"),
    DIAGNOSTIC(19uL, "Diagnostic"),
    HEALTH(20uL, "Health"),
    STATISTICS(21uL, "Statistics"),
    LOG(22uL, "Log"),
    SAMPLE(23uL, "Sample"),
    EVENT(24uL, "Event"),
    TELEMETRY(25uL, "Telemetry"),

    // Qualifiers, extremes & faults (26..46)
    COMMAND(26uL, "Command"),
    DASHBOARD(27uL, "Dashboard"),
    MIN(28uL, "Min"),
    MAX(29uL, "Max"),
    AVERAGE(30uL, "Average"),
    DELTA(31uL, "Delta"),
    SPREAD(32uL, "Spread"),
    SETPOINT(33uL, "Setpoint"),
    LIMIT(34uL, "Limit"),
    THRESHOLD(35uL, "Threshold"),
    ACTUAL(36uL, "Actual"),
    NOMINAL(37uL, "Nominal"),
    STATE(38uL, "State"),
    MODE(39uL, "Mode"),
    ENABLED(40uL, "Enabled"),
    QUALITY(41uL, "Quality"),
    EFFORT(42uL, "Effort"),
    WARNING(43uL, "Warning"),
    FAULT(44uL, "Fault"),
    ERROR(45uL, "Error"),
    ALARM(46uL, "Alarm"),

    // Channels, lighting, power, BMS & actuators (47..84)
    CHANNEL(47uL, "Channel"),
    OUTPUT(48uL, "Output"),
    INPUT(49uL, "Input"),
    ZONE(50uL, "Zone"),
    LIGHT(51uL, "Light"),
    LED(52uL, "Led"),
    DRIVER(53uL, "Driver"),
    DIMMER(54uL, "Dimmer"),
    COLOR(55uL, "Color"),
    POWER(56uL, "Power"),
    SUPPLY(57uL, "Supply"),
    BATTERY(58uL, "Battery"),
    CELL(59uL, "Cell"),
    CELL_GROUP(60uL, "CellGroup"),
    MODULE(61uL, "Module"),
    CHARGE(62uL, "Charge"),
    CHARGER(63uL, "Charger"),
    INVERTER(64uL, "Inverter"),
    GRID(65uL, "Grid"),
    LOAD(66uL, "Load"),
    SHUNT(67uL, "Shunt"),
    STATE_OF_CHARGE(68uL, "StateOfCharge"),
    STATE_OF_HEALTH(69uL, "StateOfHealth"),
    STATE_OF_FUNCTION(70uL, "StateOfFunction"),
    VOLTAGE_SPREAD(71uL, "VoltageSpread"),
    IMPEDANCE(72uL, "Impedance"),
    MOTOR(73uL, "Motor"),
    CONTROLLER(74uL, "Controller"),
    ACCELERATOR(75uL, "Accelerator"),
    BRAKE(76uL, "Brake"),
    STEERING(77uL, "Steering"),
    RELAY(78uL, "Relay"),
    SWITCH(79uL, "Switch"),
    BUTTON(80uL, "Button"),
    FAN(81uL, "Fan"),
    HEATER(82uL, "Heater"),
    PUMP(83uL, "Pump"),
    VALVE(84uL, "Valve"),

    // Compute, buses & core sensing / kinematics (85..127)
    CPU(85uL, "Cpu"),
    MEMORY(86uL, "Memory"),
    STORAGE(87uL, "Storage"),
    BUS(88uL, "Bus"),
    LINK(89uL, "Link"),
    RADIO(90uL, "Radio"),
    BLE(91uL, "Ble"),
    WIFI(92uL, "Wifi"),
    UART(93uL, "Uart"),
    CAN(94uL, "Can"),
    I2C(95uL, "I2c"),
    SPI(96uL, "Spi"),
    OPTICAL(97uL, "Optical"),
    PACKET(98uL, "Packet"),
    SENSOR(99uL, "Sensor"),
    IMU(100uL, "Imu"),
    ACCELEROMETER(101uL, "Accelerometer"),
    GYROSCOPE(102uL, "Gyroscope"),
    MAGNETOMETER(103uL, "Magnetometer"),
    BAROMETER(104uL, "Barometer"),
    GNSS(105uL, "Gnss"),
    ENCODER(106uL, "Encoder"),
    OPTICAL_FLOW(107uL, "OpticalFlow"),
    ORIENTATION(108uL, "Orientation"),
    POSITION(109uL, "Position"),
    VELOCITY(110uL, "Velocity"),
    ACCELERATION(111uL, "Acceleration"),
    END(112uL, "End"),
    TIMESTAMP(113uL, "Timestamp"),
    STATUS(114uL, "Status"),
    BODY(115uL, "Body"),
    POSE(116uL, "Pose"),
    SPECIFIC_FORCE(117uL, "SpecificForce"),
    ANGULAR_VELOCITY(118uL, "AngularVelocity"),
    GRAVITY(119uL, "Gravity"),
    FORCE(120uL, "Force"),
    TORQUE(121uL, "Torque"),
    WRENCH(122uL, "Wrench"),
    ALTITUDE(123uL, "Altitude"),
    DEPTH(124uL, "Depth"),
    HEADING(125uL, "Heading"),
    RANGE(126uL, "Range"),
    PULSE(127uL, "Pulse"),

    // --- 2-byte ULEB128 extended standard concepts (128..4095) ---

    // Extended hardware & sensing (128..132)
    ANCHOR(128uL, "Anchor"),
    SOLAR(129uL, "Solar"),
    PROXIMITY(130uL, "Proximity"),
    CONTACT(131uL, "Contact"),
    VIBRATION(132uL, "Vibration"),

    // HVAC, fluid, access & environment (133..153)
    COMPRESSOR(133uL, "Compressor"),
    DAMPER(134uL, "Damper"),
    DUCT(135uL, "Duct"),
    FILTER(136uL, "Filter"),
    COOLANT(137uL, "Coolant"),
    OPENING(138uL, "Opening"),
    DOOR(139uL, "Door"),
    WINDOW(140uL, "Window"),
    LOCK(141uL, "Lock"),
    FLOW(142uL, "Flow"),
    LIQUID_LEVEL(143uL, "LiquidLevel"),
    HUMIDITY(144uL, "Humidity"),
    DEW_POINT(145uL, "DewPoint"),
    ABSOLUTE_PRESSURE(146uL, "AbsolutePressure"),
    DIFFERENTIAL_PRESSURE(147uL, "DifferentialPressure"),
    ILLUMINANCE(148uL, "Illuminance"),
    SOUND(149uL, "Sound"),
    WIND(150uL, "Wind"),
    AIRSPEED(151uL, "Airspeed"),
    OCCUPANCY(152uL, "Occupancy"),
    LEAK(153uL, "Leak"),

    // Air quality & core gases (154..159)
    AIR_QUALITY(154uL, "AirQuality"),
    GAS(155uL, "Gas"),
    CARBON_DIOXIDE(156uL, "CarbonDioxide"),
    CARBON_MONOXIDE(157uL, "CarbonMonoxide"),
    VOLATILE_ORGANIC_COMPOUNDS(158uL, "VolatileOrganicCompounds"),
    PARTICULATE_MATTER(159uL, "ParticulateMatter");

    companion object {
        private val byId: Map<ULong, CfsConcept> = entries.associateBy { it.id }

        fun fromId(id: ULong): CfsConcept? = byId[id]
    }
}

/**
 * CompactFieldStream v1 field vocabulary partitioned by [CfsWireBand].
 *
 * Every standard entry commits to an explicit wire shape, signedness ([isSigned]), unit
 * ([unitSymbol]), and integer fixed-point scale ([decimalPlaces] or [fractionDenominator]).
 * Codes `192..255` are reserved for consumer scalars.
 */
enum class CfsNumeric(
    val code: Int,
    val displayName: String,
    val isSigned: Boolean = false,
    val unitSymbol: String? = null,
    val decimalPlaces: Int = 0,
    val fractionDenominator: ULong = 0uL,
) {
    // --- Band 8..15: Length-delimited bytes ---
    UTF8(8, "Utf8"),
    BYTE_ARRAY(9, "ByteArray"),
    LOG_ENTRIES(10, "LogEntries"),

    // --- Band 16..23: Fixed 2-component layouts ---
    VECTOR2_XY(16, "Vector2XY", isSigned = true),
    GEO_LAT_LON_E7(17, "GeoLatLonE7", isSigned = true, unitSymbol = "°", decimalPlaces = 7),
    PULSE_PERIOD_HIGH_US(18, "PulsePeriodHighUs", isSigned = false, unitSymbol = "µs"),
    RANGE_MIN_MAX(19, "RangeMinMax", isSigned = true),

    // --- Band 24..31: Fixed 3-component layouts ---
    VECTOR3_XYZ(24, "Vector3XYZ", isSigned = true),
    EULER_CENTI_DEG_RPY(25, "EulerCentiDegRPY", isSigned = true, unitSymbol = "°", decimalPlaces = 2),
    ACCEL_MM_PER_S2_XYZ(26, "AccelMmPerS2XYZ", isSigned = true, unitSymbol = "mm/s²"),
    GYRO_MRAD_PER_S_XYZ(27, "GyroMradPerSXYZ", isSigned = true, unitSymbol = "mrad/s"),
    MAG_NANO_TESLA_XYZ(28, "MagNanoTeslaXYZ", isSigned = true, unitSymbol = "nT"),
    DATE_YMD(29, "DateYMD", isSigned = false),
    RGB_888(30, "Rgb888", isSigned = false),

    // --- Band 32..39: Fixed 4-component layouts ---
    VECTOR4_XYZW(32, "Vector4XYZW", isSigned = true),
    QUATERNION_Q15_XYZW(33, "QuaternionQ15XYZW", isSigned = true, fractionDenominator = 32768uL),
    RGBA_8888(34, "Rgba8888", isSigned = false),
    DATE_TIME_YMD_SECONDS(35, "DateTimeYmdSeconds", isSigned = false),

    // --- Band 40..191: Standard single-varint scalars ---

    // Primitives, identity, control & normalized fractions (40..63)
    UNSIGNED(40, "Unsigned", isSigned = false),
    SIGNED(41, "Signed", isSigned = true),
    BOOL(42, "Bool", isSigned = false),
    COUNTER(43, "Counter", isSigned = false),
    INDEX(44, "Index", isSigned = false),
    CODE(45, "Code", isSigned = false),
    STATUS(46, "Status", isSigned = false),
    FLAGS(47, "Flags", isSigned = false),
    VERSION(48, "Version", isSigned = false),
    VERSION_MAJOR(49, "VersionMajor", isSigned = false),
    VERSION_MINOR(50, "VersionMinor", isSigned = false),
    VERSION_PATCH(51, "VersionPatch", isSigned = false),
    FRACTION_UNSIGNED_8(52, "FractionUnsigned8", isSigned = false, fractionDenominator = 255uL),
    FRACTION_UNSIGNED_16(53, "FractionUnsigned16", isSigned = false, fractionDenominator = 65535uL),
    FRACTION_UNSIGNED_32(54, "FractionUnsigned32", isSigned = false, fractionDenominator = 4294967295uL),
    FRACTION_SIGNED_8(55, "FractionSigned8", isSigned = true, fractionDenominator = 128uL),
    FRACTION_SIGNED_16(56, "FractionSigned16", isSigned = true, fractionDenominator = 32768uL),
    FRACTION_SIGNED_32(57, "FractionSigned32", isSigned = true, fractionDenominator = 2147483648uL),

    // Time & duration (64..75)
    DURATION_SECONDS(64, "DurationSeconds", isSigned = false, unitSymbol = "s"),
    DURATION_MILLISECONDS(65, "DurationMilliseconds", isSigned = false, unitSymbol = "ms"),
    DURATION_MICROSECONDS(66, "DurationMicroseconds", isSigned = false, unitSymbol = "µs"),
    UNIX_TIMESTAMP_SECONDS(67, "UnixTimestampSeconds", isSigned = true, unitSymbol = "s"),
    UNIX_TIMESTAMP_MILLISECONDS(68, "UnixTimestampMilliseconds", isSigned = true, unitSymbol = "ms"),

    // Geometry, kinematics & mechanics (76..99)
    LENGTH_METERS(76, "LengthMeters", isSigned = true, unitSymbol = "m"),
    LENGTH_MILLIMETERS(77, "LengthMillimeters", isSigned = true, unitSymbol = "mm"),
    LENGTH_MICROMETERS(78, "LengthMicrometers", isSigned = true, unitSymbol = "µm"),
    ANGLE_CENTI_DEGREES(79, "AngleCentiDegrees", isSigned = true, unitSymbol = "°", decimalPlaces = 2),
    ANGLE_MILLIRADIANS(80, "AngleMilliradians", isSigned = true, unitSymbol = "mrad"),
    VELOCITY_MILLIMETERS_PER_SECOND(81, "VelocityMillimetersPerSecond", isSigned = true, unitSymbol = "mm/s"),
    ANGULAR_VELOCITY_MILLIRAD_PER_SECOND(
        82,
        "AngularVelocityMilliradPerSecond",
        isSigned = true,
        unitSymbol = "mrad/s",
    ),
    ROTATIONAL_SPEED_RPM(83, "RotationalSpeedRpm", isSigned = true, unitSymbol = "rpm"),
    ACCELERATION_MILLIMETERS_PER_SECOND_SQ(
        84,
        "AccelerationMillimetersPerSecondSq",
        isSigned = true,
        unitSymbol = "mm/s²",
    ),
    FORCE_MILLINEWTONS(85, "ForceMillinewtons", isSigned = true, unitSymbol = "mN"),
    TORQUE_MILLINEWTON_METERS(86, "TorqueMillinewtonMeters", isSigned = true, unitSymbol = "mN·m"),
    MASS_GRAMS(87, "MassGrams", isSigned = false, unitSymbol = "g"),
    DENSITY_GRAMS_PER_CUBIC_METER(88, "DensityGramsPerCubicMeter", isSigned = false, unitSymbol = "g/m³"),

    // Electrical, power & energy (100..123)
    VOLTAGE_MILLIVOLTS(100, "VoltageMillivolts", isSigned = true, unitSymbol = "mV"),
    VOLTAGE_MICROVOLTS(101, "VoltageMicrovolts", isSigned = true, unitSymbol = "µV"),
    CURRENT_MILLIAMPS(102, "CurrentMilliamps", isSigned = true, unitSymbol = "mA"),
    CURRENT_MICROAMPS(103, "CurrentMicroamps", isSigned = true, unitSymbol = "µA"),
    POWER_MILLIWATTS(104, "PowerMilliwatts", isSigned = true, unitSymbol = "mW"),
    ENERGY_MILLIJOULES(105, "EnergyMillijoules", isSigned = true, unitSymbol = "mJ"),
    ENERGY_MILLIWATT_HOURS(106, "EnergyMilliwattHours", isSigned = true, unitSymbol = "mWh"),
    CHARGE_MILLIAMP_HOURS(107, "ChargeMilliampHours", isSigned = true, unitSymbol = "mAh"),
    RESISTANCE_MILLIOHMS(108, "ResistanceMilliohms", isSigned = false, unitSymbol = "mΩ"),
    RESISTANCE_MICROOHMS(109, "ResistanceMicroohms", isSigned = false, unitSymbol = "µΩ"),
    CAPACITANCE_MICROFARADS(110, "CapacitanceMicrofarads", isSigned = false, unitSymbol = "µF"),
    FREQUENCY_HERTZ(111, "FrequencyHertz", isSigned = false, unitSymbol = "Hz"),
    FREQUENCY_MILLIHERTZ(112, "FrequencyMillihertz", isSigned = false, unitSymbol = "mHz"),

    // Thermal, fluid, optical, acoustic & chemical (124..155)
    TEMPERATURE_CENTI_KELVIN(
        124,
        "TemperatureCentiKelvin",
        isSigned = false,
        unitSymbol = "K",
        decimalPlaces = 2,
    ),
    TEMPERATURE_DELTA_CENTI_KELVIN(
        125,
        "TemperatureDeltaCentiKelvin",
        isSigned = true,
        unitSymbol = "K",
        decimalPlaces = 2,
    ),
    PRESSURE_PASCALS(126, "PressurePascals", isSigned = true, unitSymbol = "Pa"),
    VOLUME_MILLILITERS(127, "VolumeMilliliters", isSigned = false, unitSymbol = "mL"),
    FLOW_MILLILITERS_PER_MINUTE(128, "FlowMillilitersPerMinute", isSigned = true, unitSymbol = "mL/min"),
    FLOW_LITERS_PER_MINUTE(129, "FlowLitersPerMinute", isSigned = true, unitSymbol = "L/min"),
    FLOW_CUBIC_METERS_PER_HOUR(130, "FlowCubicMetersPerHour", isSigned = true, unitSymbol = "m³/h"),
    MASS_FLOW_MILLIGRAMS_PER_SECOND(131, "MassFlowMilligramsPerSecond", isSigned = true, unitSymbol = "mg/s"),
    CONCENTRATION_PPM(132, "ConcentrationPpm", isSigned = false, unitSymbol = "ppm"),
    CONCENTRATION_PPB(133, "ConcentrationPpb", isSigned = false, unitSymbol = "ppb"),
    CONCENTRATION_MICROGRAMS_PER_CUBIC_METER(
        134,
        "ConcentrationMicrogramsPerCubicMeter",
        isSigned = false,
        unitSymbol = "µg/m³",
    ),
    ACIDITY_MILLI_PH(135, "AcidityMilliPh", isSigned = false, unitSymbol = "pH", decimalPlaces = 3),
    CONDUCTIVITY_MICRO_SIEMENS_PER_CM(
        136,
        "ConductivityMicroSiemensPerCm",
        isSigned = false,
        unitSymbol = "µS/cm",
    ),
    ILLUMINANCE_LUX(137, "IlluminanceLux", isSigned = false, unitSymbol = "lx"),
    IRRADIANCE_MILLIWATTS_PER_SQUARE_METER(
        138,
        "IrradianceMilliwattsPerSquareMeter",
        isSigned = false,
        unitSymbol = "mW/m²",
    ),
    SOUND_LEVEL_DECI_DECIBELS(
        139,
        "SoundLevelDeciDecibels",
        isSigned = true,
        unitSymbol = "dB",
        decimalPlaces = 1,
    ),
    COLOR_TEMPERATURE_KELVIN(140, "ColorTemperatureKelvin", isSigned = false, unitSymbol = "K"),

    // RF, comms & computing diagnostics (156..175)
    SIGNAL_STRENGTH_DECI_DBM(
        156,
        "SignalStrengthDeciDbm",
        isSigned = true,
        unitSymbol = "dBm",
        decimalPlaces = 1,
    ),
    SNR_DECI_DB(157, "SnrDeciDb", isSigned = true, unitSymbol = "dB", decimalPlaces = 1),
    BYTE_COUNT(158, "ByteCount", isSigned = false, unitSymbol = "B"),
    BITRATE_BPS(159, "BitrateBps", isSigned = false, unitSymbol = "bit/s");

    val fixedComponentCount: Int
        get() = CfsWireBand.fixedLayoutComponentCount(code)

    val isLengthDelimited: Boolean
        get() = CfsWireBand.isLengthDelimitedCode(code)

    val prefersSignedDisplay: Boolean
        get() = isSigned

    companion object {
        private val byCode: Map<Int, CfsNumeric> = entries.associateBy { it.code }

        fun fromCode(code: Int): CfsNumeric? = byCode[code]
    }
}

object CompactFieldStreamVocabulary {

    fun isLengthDelimited(code: Int): Boolean = CfsWireBand.isLengthDelimitedCode(code)

    fun fixedComponentCount(code: Int): Int = CfsWireBand.fixedLayoutComponentCount(code)

    fun isScalar(code: Int): Boolean = CfsWireBand.isScalarCode(code)
}

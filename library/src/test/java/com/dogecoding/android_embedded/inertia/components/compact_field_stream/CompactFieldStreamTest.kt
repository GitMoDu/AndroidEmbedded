package com.dogecoding.android_embedded.inertia.components.compact_field_stream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalUnsignedTypes::class)
class CompactFieldStreamTest {

    private fun bytesOf(vararg values: Int): ByteArray =
        ByteArray(values.size) { index -> (values[index] and 0xFF).toByte() }

    @Test
    fun vocabularyWireBandInvariants() {
        assertEquals(CfsConcept.entries.size, CfsConcept.entries.map { it.id }.toSet().size)
        assertEquals(CfsNumeric.entries.size, CfsNumeric.entries.map { it.code }.toSet().size)
        for (concept in CfsConcept.entries) {
            assertFalse("Standard concept ${concept.name} must not fall in consumer tiers", CfsWireBand.isConsumerConceptId(concept.id))
            val inShortStandard = concept.id <= CfsWireBand.STANDARD_CONCEPT_SHORT_END
            val inExtendedStandard = concept.id in CfsWireBand.STANDARD_CONCEPT_BEGIN..CfsWireBand.STANDARD_CONCEPT_END
            assertTrue("Standard concept ${concept.name} must lie in a standard concept tier", inShortStandard || inExtendedStandard)
        }
        assertFalse(CfsWireBand.isConsumerConceptId(CfsWireBand.STANDARD_CONCEPT_SHORT_END))
        assertFalse(CfsWireBand.isConsumerConceptId(CfsWireBand.STANDARD_CONCEPT_BEGIN))
        assertFalse(CfsWireBand.isConsumerConceptId(CfsWireBand.STANDARD_CONCEPT_END))
        assertTrue(CfsWireBand.isConsumerConceptId(CfsWireBand.CONSUMER_CONCEPT_BEGIN))

        // Hot core concepts fit in 1-byte ULEB128 (0..127); extended/gas concepts live in 2-byte tier.
        assertTrue(CfsConcept.ODOMETER.id <= CfsWireBand.STANDARD_CONCEPT_SHORT_END)
        assertTrue(CfsConcept.START.id <= CfsWireBand.STANDARD_CONCEPT_SHORT_END)
        assertTrue(CfsConcept.END.id <= CfsWireBand.STANDARD_CONCEPT_SHORT_END)
        assertTrue(CfsConcept.LIGHT.id <= CfsWireBand.STANDARD_CONCEPT_SHORT_END)
        assertTrue(CfsConcept.LED.id <= CfsWireBand.STANDARD_CONCEPT_SHORT_END)
        assertTrue(CfsConcept.BUS.id <= CfsWireBand.STANDARD_CONCEPT_SHORT_END)
        assertTrue(CfsConcept.CAN.id <= CfsWireBand.STANDARD_CONCEPT_SHORT_END)
        assertTrue(CfsConcept.IMU.id <= CfsWireBand.STANDARD_CONCEPT_SHORT_END)
        assertTrue(CfsConcept.PULSE.id == CfsWireBand.STANDARD_CONCEPT_SHORT_END)
        assertTrue(CfsConcept.ANCHOR.id == CfsWireBand.STANDARD_CONCEPT_BEGIN)
        assertTrue(CfsConcept.CARBON_DIOXIDE.id in CfsWireBand.STANDARD_CONCEPT_BEGIN..CfsWireBand.STANDARD_CONCEPT_END)
        assertTrue(CfsConcept.PARTICULATE_MATTER.id in CfsWireBand.STANDARD_CONCEPT_BEGIN..CfsWireBand.STANDARD_CONCEPT_END)

        for (numeric in CfsNumeric.entries) {
            assertFalse("Numeric ${numeric.name} must not fall in Meta band", CfsWireBand.isMetaCode(numeric.code))
            assertFalse("Standard numeric ${numeric.name} must not fall in Consumer band", CfsWireBand.isConsumerScalarCode(numeric.code))
        }
        assertEquals(2, CfsNumeric.VECTOR2_XY.fixedComponentCount)
        assertEquals(2, CfsNumeric.GEO_LAT_LON_E7.fixedComponentCount)
        assertEquals(3, CfsNumeric.EULER_CENTI_DEG_RPY.fixedComponentCount)
        assertEquals(3, CfsNumeric.DATE_YMD.fixedComponentCount)
        assertEquals(4, CfsNumeric.QUATERNION_Q15_XYZW.fixedComponentCount)
        assertEquals(4, CfsNumeric.DATE_TIME_YMD_SECONDS.fixedComponentCount)
        assertTrue(CompactFieldStreamVocabulary.isScalar(CfsNumeric.COUNTER.code))
        assertTrue(CompactFieldStreamVocabulary.isScalar(CfsWireBand.CONSUMER_SCALAR_BEGIN))
        assertFalse(CompactFieldStreamVocabulary.isScalar(CfsNumeric.UTF8.code))
    }

    @Test
    fun batteryAndFlowGoldenVectorRoundTrip() {
        val expected = bytesOf(1, 3, 59, 108, 0xE8, 0x07, 3, 68, 52, 0xFF, 1, 1, 1, 129, 60)

        val encoder = CompactFieldStreamEncoder()
        assertEquals(CfsResult.SUCCESS, encoder.writeVersion(1uL))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.CELL))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.RESISTANCE_MILLIOHMS, 1000uL))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.STATE_OF_CHARGE))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.FRACTION_UNSIGNED_8, 255uL))
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.FLOW_LITERS_PER_MINUTE, 60uL))
        assertEquals(CfsResult.SUCCESS, encoder.finish())

        assertArrayEquals(expected, encoder.toByteArray())

        val parsed = CompactFieldStreamDocument.parse(expected)
        assertTrue(parsed is CompactFieldStreamDocument.ParseResult.Valid)
        val doc = (parsed as CompactFieldStreamDocument.ParseResult.Valid).document
        assertEquals(1uL, doc.version)
        assertEquals(2, doc.children.size)

        val cell = doc.findFirstStructure(CfsConcept.CELL)
        assertNotNull(cell)
        assertEquals(1000uL, cell!!.findFirstNumeric(CfsNumeric.RESISTANCE_MILLIOHMS)?.asUnsigned())
        val soc = cell.findFirstStructure(CfsConcept.STATE_OF_CHARGE)
        assertNotNull(soc)
        assertEquals(255uL, soc!!.findFirstNumeric(CfsNumeric.FRACTION_UNSIGNED_8)?.asUnsigned())

        val flow = doc.children[1] as CompactFieldStreamDocument.CfsNode.Numeric
        assertEquals(CfsNumeric.FLOW_LITERS_PER_MINUTE, flow.vocabulary)
        assertEquals(60uL, flow.asUnsigned())
    }

    @Test
    fun lampOdometryGoldenVectorRoundTrip() {
        val expected = bytesOf(
            0x01, 0x03, 0x08, 0x03, 0x09, 0x2B, 0x2A, 0x01, 0x40, 0x78,
            0xC8, 0x1E, 0x03, 0x30, 0x7C, 0xB0, 0xEA, 0x01, 0x01, 0x01,
        )

        val encoder = CompactFieldStreamEncoder()
        assertEquals(CfsResult.SUCCESS, encoder.writeVersion(1uL))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.ODOMETER))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.BOOT))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.COUNTER, 42uL))
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.DURATION_SECONDS, 120uL))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(200, 30uL))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.OUTPUT))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.TEMPERATURE_CENTI_KELVIN, 30000uL))
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.finish())

        assertArrayEquals(expected, encoder.toByteArray())

        val parsed = CompactFieldStreamDocument.parse(expected) as CompactFieldStreamDocument.ParseResult.Valid
        val odometer = parsed.document.findFirstStructure(CfsConcept.ODOMETER)!!
        assertEquals(
            42uL,
            odometer.findFirstStructure(CfsConcept.BOOT)!!
                .findFirstNumeric(CfsNumeric.COUNTER)?.asUnsigned(),
        )
        assertEquals(120uL, odometer.findFirstNumeric(CfsNumeric.DURATION_SECONDS)?.asUnsigned())
        val customField = odometer.children[2] as CompactFieldStreamDocument.CfsNode.Numeric
        assertEquals(200, customField.code)
        assertEquals(30uL, customField.asUnsigned())
        assertEquals(
            30000uL,
            odometer.findFirstStructure(CfsConcept.OUTPUT)!!
                .findFirstNumeric(CfsNumeric.TEMPERATURE_CENTI_KELVIN)?.asUnsigned(),
        )
    }

    @Test
    fun droneOdometryGoldenVectorWithStructureSeparator() {
        val expected = bytesOf(
            0x01, 0x03, 0x08, 0x03, 0x09, 0x2B, 0x07, 0x01, 0x03, 0x49, 0x2C,
            0x01, 0xC9, 0x64, 0x7C, 0xB0, 0xEA, 0x01, 0x02, 0x03, 0x49, 0x2C,
            0x02, 0xC9, 0xC8, 0x01, 0x7C, 0x98, 0xF2, 0x01, 0x01, 0x01, 0x01,
        )

        val encoder = CompactFieldStreamEncoder()
        assertEquals(CfsResult.SUCCESS, encoder.writeVersion(1uL))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.ODOMETER))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.BOOT))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.COUNTER, 7uL))
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())

        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.MOTOR))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.INDEX, 1uL))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(201, 100uL))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.TEMPERATURE_CENTI_KELVIN, 30000uL))
        assertEquals(CfsResult.SUCCESS, encoder.nextStructure())

        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.MOTOR))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.INDEX, 2uL))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(201, 200uL))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.TEMPERATURE_CENTI_KELVIN, 31000uL))
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())

        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.finish())

        assertArrayEquals(expected, encoder.toByteArray())

        val parsed = CompactFieldStreamDocument.parse(expected) as CompactFieldStreamDocument.ParseResult.Valid
        val odometer = parsed.document.findFirstStructure(CfsConcept.ODOMETER)!!
        // Children: Boot, Motor#1, Anonymous structure opened by StructureSeparator containing Motor#2
        assertEquals(3, odometer.children.size)
        val firstMotor = odometer.children[1] as CompactFieldStreamDocument.CfsNode.Structure
        assertEquals(CfsConcept.MOTOR, firstMotor.concept)
        assertEquals(1uL, firstMotor.findFirstNumeric(CfsNumeric.INDEX)?.asUnsigned())

        val separatedGroup = odometer.children[2] as CompactFieldStreamDocument.CfsNode.Structure
        assertEquals(null, separatedGroup.conceptId)
        val secondMotor = separatedGroup.findFirstStructure(CfsConcept.MOTOR)!!
        assertEquals(2uL, secondMotor.findFirstNumeric(CfsNumeric.INDEX)?.asUnsigned())
        assertEquals(31000uL, secondMotor.findFirstNumeric(CfsNumeric.TEMPERATURE_CENTI_KELVIN)?.asUnsigned())
    }

    @Test
    fun schemaExampleWithSignedNegativeValueMatchesInertiaBytes() {
        val expected = bytesOf(1, 3, 1, 43, 42, 3, 73, 44, 2, 124, 0xF7, 0xE8, 1, 125, 0x83, 0x7F, 1, 1)

        val encoder = CompactFieldStreamEncoder()
        assertEquals(CfsResult.SUCCESS, encoder.writeVersion(1uL))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.DEVICE))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.COUNTER, 42uL))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.MOTOR))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.INDEX, 2uL))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.TEMPERATURE_CENTI_KELVIN, 29815uL))
        assertEquals(CfsResult.SUCCESS, encoder.writeSigned(CfsNumeric.TEMPERATURE_DELTA_CENTI_KELVIN, -125L))
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.finish())

        assertArrayEquals(expected, encoder.toByteArray())

        val parsed = CompactFieldStreamDocument.parse(expected) as CompactFieldStreamDocument.ParseResult.Valid
        val motor = parsed.document
            .findFirstStructure(CfsConcept.DEVICE)!!
            .findFirstStructure(CfsConcept.MOTOR)!!
        assertEquals(29815uL, motor.findFirstNumeric(CfsNumeric.TEMPERATURE_CENTI_KELVIN)?.asUnsigned())
        assertEquals(-125L, motor.findFirstNumeric(CfsNumeric.TEMPERATURE_DELTA_CENTI_KELVIN)?.asSigned())
        val pretty = parsed.document.formatPretty()
        assertTrue(pretty.contains("TemperatureCentiKelvin = 298.15 K (25.00 °C)"))
        assertTrue(pretty.contains("TemperatureDeltaCentiKelvin = -1.25 K"))
    }

    @Test
    fun bufferedOutputTelemetryGoldenVectorMatchesInertiaBytes() {
        val expected = bytesOf(1, 3, 8, 43, 42, 64, 0xAC, 2, 1, 124, 0xF7, 0xE8, 1)

        val encoder = CompactFieldStreamEncoder()
        assertEquals(CfsResult.SUCCESS, encoder.writeVersion(1uL))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.ODOMETER))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.COUNTER, 42uL))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.DURATION_SECONDS, 300uL))
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.TEMPERATURE_CENTI_KELVIN, 29815uL))
        assertEquals(CfsResult.SUCCESS, encoder.finish())

        assertArrayEquals(expected, encoder.toByteArray())

        val parsed = CompactFieldStreamDocument.parse(expected) as CompactFieldStreamDocument.ParseResult.Valid
        val pretty = parsed.document.formatPretty()
        assertTrue(pretty.contains("CFS v1"))
        assertTrue(pretty.contains("Odometer {"))
        assertTrue(pretty.contains("Counter = 42"))
        assertTrue(pretty.contains("DurationSeconds = 300 s"))
        assertTrue(pretty.contains("TemperatureCentiKelvin = 298.15 K (25.00 °C)"))
    }

    @Test
    fun textByteArrayAndLayoutsRoundTripWithUnitFormatting() {
        val encoder = CompactFieldStreamEncoder()
        assertEquals(CfsResult.SUCCESS, encoder.writeVersion(1uL))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.IMU))
        assertEquals(CfsResult.SUCCESS, encoder.writeText("IMU-α"))
        assertEquals(CfsResult.SUCCESS, encoder.writeText(""))
        assertEquals(CfsResult.SUCCESS, encoder.writeByteArray(bytesOf(0xDE, 0xAD, 0xBE, 0xEF)))
        assertEquals(CfsResult.SUCCESS, encoder.writeByteArray(ByteArray(0)))
        assertEquals(
            CfsResult.SUCCESS,
            encoder.writeSignedLayout(CfsNumeric.EULER_CENTI_DEG_RPY, longArrayOf(-120L, 0L, 981L)),
        )
        assertEquals(
            CfsResult.SUCCESS,
            encoder.writeUnsignedLayout(CfsNumeric.DATE_YMD, ulongArrayOf(2026uL, 12uL, 20uL)),
        )
        assertEquals(
            CfsResult.SUCCESS,
            encoder.writeSignedLayout(CfsNumeric.QUATERNION_Q15_XYZW, longArrayOf(0L, 0L, 0L, 32768L)),
        )
        assertEquals(
            CfsResult.SUCCESS,
            encoder.writeSignedLayout(CfsNumeric.GEO_LAT_LON_E7, longArrayOf(377749000L, -1224194000L)),
        )
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.BOOL, 1uL))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.FLAGS, 0xA5uL))
        assertEquals(CfsResult.SUCCESS, encoder.writeSigned(CfsNumeric.SIGNAL_STRENGTH_DECI_DBM, -725L))
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.finish())

        val bytes = encoder.toByteArray()
        val parsed = CompactFieldStreamDocument.parse(bytes) as CompactFieldStreamDocument.ParseResult.Valid
        val imu = parsed.document.findFirstStructure(CfsConcept.IMU)!!

        assertEquals("IMU-α", (imu.children[0] as CompactFieldStreamDocument.CfsNode.Text).text)
        assertEquals("", (imu.children[1] as CompactFieldStreamDocument.CfsNode.Text).text)
        assertArrayEquals(
            bytesOf(0xDE, 0xAD, 0xBE, 0xEF),
            (imu.children[2] as CompactFieldStreamDocument.CfsNode.Bytes).data,
        )
        assertArrayEquals(
            ByteArray(0),
            (imu.children[3] as CompactFieldStreamDocument.CfsNode.Bytes).data,
        )
        assertArrayEquals(
            longArrayOf(-120L, 0L, 981L),
            imu.findFirstLayout(CfsNumeric.EULER_CENTI_DEG_RPY)?.asSignedComponents(),
        )
        assertTrue(
            ulongArrayOf(2026uL, 12uL, 20uL).contentEquals(
                imu.findFirstLayout(CfsNumeric.DATE_YMD)?.asUnsignedComponents(),
            ),
        )
        assertArrayEquals(
            longArrayOf(0L, 0L, 0L, 32768L),
            imu.findFirstLayout(CfsNumeric.QUATERNION_Q15_XYZW)?.asSignedComponents(),
        )

        val pretty = parsed.document.formatPretty()
        assertTrue(pretty.contains("Utf8 = \"IMU-α\""))
        assertTrue(pretty.contains("ByteArray[4] = DE AD BE EF"))
        assertTrue(pretty.contains("EulerCentiDegRPY = [-1.20°, 0.00°, 9.81°]"))
        assertTrue(pretty.contains("DateYMD = 2026-12-20"))
        assertTrue(pretty.contains("QuaternionQ15XYZW = [0.0000, 0.0000, 0.0000, 1.0000]"))
        assertTrue(pretty.contains("GeoLatLonE7 = [37.7749000°, -122.4194000°]"))
        assertTrue(pretty.contains("Bool = true"))
        assertTrue(pretty.contains("Flags = 0xA5"))
        assertTrue(pretty.contains("SignalStrengthDeciDbm = -72.5 dBm"))
    }

    @Test
    fun wireBandUnknownCodesAreSkippableAndReservedMetaRejected() {
        val stream = bytesOf(
            1,
            14, 2, 0xCA, 0xFE, // unknown Bytes code (8..15)
            23, 1, 2, // unknown Layout2 code (16..23)
            31, 3, 4, 5, // unknown Layout3 code (24..31)
            39, 6, 7, 8, 9, // unknown Layout4 code (32..39)
            190, 7, // unknown StandardScalar code (40..191)
            250, 42, // ConsumerScalar code (192..255)
        )

        val parsed = CompactFieldStreamDocument.parse(stream) as CompactFieldStreamDocument.ParseResult.Valid
        val doc = parsed.document
        assertEquals(6, doc.children.size)

        val unknownBytes = doc.children[0] as CompactFieldStreamDocument.CfsNode.Bytes
        assertEquals(14, unknownBytes.code)
        assertArrayEquals(bytesOf(0xCA, 0xFE), unknownBytes.data)

        val l2 = doc.children[1] as CompactFieldStreamDocument.CfsNode.Layout
        assertEquals(23, l2.code)
        assertEquals(2, l2.componentCount)

        val l3 = doc.children[2] as CompactFieldStreamDocument.CfsNode.Layout
        assertEquals(31, l3.code)
        assertEquals(3, l3.componentCount)

        val l4 = doc.children[3] as CompactFieldStreamDocument.CfsNode.Layout
        assertEquals(39, l4.code)
        assertEquals(4, l4.componentCount)

        val s1 = doc.children[4] as CompactFieldStreamDocument.CfsNode.Numeric
        assertEquals(190, s1.code)
        assertEquals(7uL, s1.asUnsigned())

        val s2 = doc.children[5] as CompactFieldStreamDocument.CfsNode.Numeric
        assertEquals(250, s2.code)
        assertEquals(42uL, s2.asUnsigned())

        val pretty = doc.formatPretty()
        assertTrue(pretty.contains("Bytes#14[2] = CA FE"))
        assertTrue(pretty.contains("Layout#23 = [1, 2]"))
        assertTrue(pretty.contains("Field#190 = 7"))
        assertTrue(pretty.contains("Field#250 = 42"))

        // Reserved meta codes 4..7 must be rejected by decoder and encoder.
        for (reservedMeta in CfsMeta.ENUM_COUNT..CfsWireBand.META_END) {
            val bad = CompactFieldStreamDocument.parse(bytesOf(1, reservedMeta, 0))
            assertTrue(bad is CompactFieldStreamDocument.ParseResult.Invalid)
            assertEquals(CfsResult.INVALID_ARGUMENT, (bad as CompactFieldStreamDocument.ParseResult.Invalid).result)

            val enc = CompactFieldStreamEncoder()
            assertEquals(CfsResult.SUCCESS, enc.writeVersion(1uL))
            assertEquals(CfsResult.INVALID_ARGUMENT, enc.writeUnsigned(reservedMeta, 0uL))
            assertEquals(CfsResult.INVALID_ARGUMENT, enc.writeSigned(reservedMeta, 0L))
            assertEquals(CfsResult.INVALID_ARGUMENT, enc.writeBytes(reservedMeta, byteArrayOf(1)))
            assertEquals(CfsResult.INVALID_ARGUMENT, enc.writeUnsignedLayout(reservedMeta, ulongArrayOf(1uL, 2uL)))
        }
    }

    @Test
    fun encoderErrorHandlingAndFixedCapacityAtomicity() {
        val encoder = CompactFieldStreamEncoder(fixedCapacity = 4)

        // Cannot write before version
        assertEquals(CfsResult.INVALID_STATE, encoder.beginStructure(CfsConcept.DEVICE))
        assertEquals(CfsResult.INVALID_STATE, encoder.finish())

        assertEquals(CfsResult.SUCCESS, encoder.writeVersion(1uL))
        // Cannot write version twice
        assertEquals(CfsResult.INVALID_STATE, encoder.writeVersion(1uL))
        // Root-level End/Separator invalid
        assertEquals(CfsResult.INVALID_STRUCTURE, encoder.endStructure())
        assertEquals(CfsResult.INVALID_STRUCTURE, encoder.nextStructure())
        // Invalid scalar codes (meta, length-delimited, or layout)
        assertEquals(CfsResult.INVALID_ARGUMENT, encoder.writeUnsigned(CfsMeta.STRUCTURE_BEGIN.code, 1uL))
        assertEquals(CfsResult.INVALID_ARGUMENT, encoder.writeUnsigned(CfsNumeric.UTF8, 1uL))
        assertEquals(CfsResult.INVALID_ARGUMENT, encoder.writeUnsigned(CfsNumeric.VECTOR3_XYZ, 1uL))
        // Wrong layout component count
        assertEquals(
            CfsResult.INVALID_ARGUMENT,
            encoder.writeSignedLayout(CfsNumeric.VECTOR3_XYZ, longArrayOf(1L, 2L)),
        )
        // Over-length text (>255 bytes)
        assertEquals(CfsResult.VALUE_OUT_OF_RANGE, encoder.writeText("A".repeat(256)))

        // Fixed capacity atomicity: 1 byte used (version), 3 bytes remaining.
        // Writing UTF8 "AB" needs 4 bytes -> BUFFER_TOO_SMALL, size stays 1.
        assertEquals(CfsResult.BUFFER_TOO_SMALL, encoder.writeText("AB"))
        assertEquals(1, encoder.encodedSize)

        // Open structure (uses 1 byte -> 2 used), cannot finish while open
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure())
        assertEquals(CfsResult.INVALID_STRUCTURE, encoder.finish())
        assertFalse(encoder.isFinished)

        // Close structure (3 used), finish succeeds, then further writes fail
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.finish())
        assertTrue(encoder.isFinished)
        assertEquals(CfsResult.INVALID_STATE, encoder.writeUnsigned(CfsNumeric.COUNTER, 1uL))
    }

    @Test
    fun decoderRejectsMalformedInputsAndPreservesState() {
        // Empty input -> truncated version
        val emptyParse = CompactFieldStreamDocument.parse(ByteArray(0))
        assertTrue(emptyParse is CompactFieldStreamDocument.ParseResult.Invalid)
        assertEquals(CfsResult.TRUNCATED, (emptyParse as CompactFieldStreamDocument.ParseResult.Invalid).result)

        // Unclosed structure -> TRUNCATED on END
        val unclosed = bytesOf(0x01, 0x00)
        val unclosedParse = CompactFieldStreamDocument.parse(unclosed) as CompactFieldStreamDocument.ParseResult.Invalid
        assertEquals(CfsResult.TRUNCATED, unclosedParse.result)

        // Root-level STRUCTURE_END -> INVALID_STRUCTURE
        val extraEnd = bytesOf(0x01, 0x01)
        val extraEndParse = CompactFieldStreamDocument.parse(extraEnd) as CompactFieldStreamDocument.ParseResult.Invalid
        assertEquals(CfsResult.INVALID_STRUCTURE, extraEndParse.result)

        // Root-level STRUCTURE_SEPARATOR -> INVALID_STRUCTURE
        val extraSep = bytesOf(0x01, 0x02)
        val extraSepParse = CompactFieldStreamDocument.parse(extraSep) as CompactFieldStreamDocument.ParseResult.Invalid
        assertEquals(CfsResult.INVALID_STRUCTURE, extraSepParse.result)

        // Truncated UTF-8 payload
        val truncText = bytesOf(0x01, CfsNumeric.UTF8.code, 5, 'A'.code, 'B'.code)
        val truncTextParse = CompactFieldStreamDocument.parse(truncText) as CompactFieldStreamDocument.ParseResult.Invalid
        assertEquals(CfsResult.TRUNCATED, truncTextParse.result)

        // Calling next() before readVersion() -> INVALID_STATE
        val decoder = CompactFieldStreamDecoder(bytesOf(0x01))
        assertEquals(CfsResult.INVALID_STATE, decoder.next().result)
        assertEquals(CfsResult.SUCCESS, decoder.readVersion().result)
        assertEquals(CfsResult.INVALID_STATE, decoder.readVersion().result)
        assertEquals(CfsResult.END, decoder.next().result)
    }

    @Test
    fun integerFixedPointFormattingDateTimeAndConsumerConcept() {
        val encoder = CompactFieldStreamEncoder()
        assertEquals(CfsResult.SUCCESS, encoder.writeVersion(1uL))
        // 2-byte consumer concept (4096 = 0x80 0x20 in ULEB128)
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsWireBand.CONSUMER_CONCEPT_BEGIN))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.START))
        assertEquals(
            CfsResult.SUCCESS,
            encoder.writeUnsignedLayout(
                CfsNumeric.DATE_TIME_YMD_SECONDS,
                ulongArrayOf(2026uL, 3uL, 15uL, 52205uL),
            ),
        )
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.FRACTION_UNSIGNED_8, 255uL))
        assertEquals(CfsResult.SUCCESS, encoder.writeSigned(CfsNumeric.FRACTION_SIGNED_16, -16384L))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.TEMPERATURE_CENTI_KELVIN, 0uL))
        assertEquals(CfsResult.SUCCESS, encoder.writeSigned(CfsNumeric.TEMPERATURE_DELTA_CENTI_KELVIN, -5L))
        assertEquals(
            CfsResult.SUCCESS,
            encoder.writeSignedLayout(CfsNumeric.QUATERNION_Q15_XYZW, longArrayOf(-16384L, 0L, 16384L, 32768L)),
        )
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.finish())

        val bytes = encoder.toByteArray()
        // Version(1), StructureBeginId(3), ConceptId(4096 -> 0x80 0x20)
        assertEquals(0x01.toByte(), bytes[0])
        assertEquals(0x03.toByte(), bytes[1])
        assertEquals(0x80.toByte(), bytes[2])
        assertEquals(0x20.toByte(), bytes[3])

        val parsed = CompactFieldStreamDocument.parse(bytes) as CompactFieldStreamDocument.ParseResult.Valid
        val pretty = parsed.document.formatPretty()
        assertTrue(pretty.contains("Concept#4096 {"))
        assertTrue(pretty.contains("Start {"))
        assertTrue(pretty.contains("DateTimeYmdSeconds = 2026-03-15 14:30:05"))
        assertTrue(pretty.contains("FractionUnsigned8 = 100.0% (255)"))
        assertTrue(pretty.contains("FractionSigned16 = -50.0% (-16384)"))
        assertTrue(pretty.contains("TemperatureCentiKelvin = 0.00 K (-273.15 °C)"))
        assertTrue(pretty.contains("TemperatureDeltaCentiKelvin = -0.05 K"))
        assertTrue(pretty.contains("QuaternionQ15XYZW = [-0.5000, 0.0000, 0.5000, 1.0000]"))
    }
}

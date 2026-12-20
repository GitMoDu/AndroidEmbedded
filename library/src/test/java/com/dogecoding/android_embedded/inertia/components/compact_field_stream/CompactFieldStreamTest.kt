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
    fun batteryAndFlowGoldenVectorRoundTrip() {
        val expected = bytesOf(1, 3, 32, 57, 0xE8, 0x07, 3, 49, 23, 0xFF, 1, 1, 1, 61, 60)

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
            0x01, 0x03, 0x05, 0x03, 0x04, 0x09, 0x2A, 0x01, 0x0B, 0x78,
            0xC8, 0x1E, 0x03, 0x0D, 0x21, 0xB0, 0xEA, 0x01, 0x01, 0x01,
        )

        val encoder = CompactFieldStreamEncoder()
        assertEquals(CfsResult.SUCCESS, encoder.writeVersion(1uL))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.ODOMETER))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.BOOT))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.COUNTER, 42uL))
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.UPTIME, 120uL))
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
        assertEquals(120uL, odometer.findFirstNumeric(CfsNumeric.UPTIME)?.asUnsigned())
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
            0x01, 0x03, 0x05, 0x03, 0x04, 0x09, 0x07, 0x01, 0x03, 0x09, 0x0C,
            0x01, 0xC9, 0x64, 0x21, 0xB0, 0xEA, 0x01, 0x02, 0x03, 0x09, 0x0C,
            0x02, 0xC9, 0xC8, 0x01, 0x21, 0x98, 0xF2, 0x01, 0x01, 0x01, 0x01,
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
        val expected = bytesOf(1, 3, 1, 9, 42, 3, 9, 12, 2, 33, 0xF7, 0xE8, 1, 35, 0x83, 0x7F, 1, 1)

        val encoder = CompactFieldStreamEncoder()
        assertEquals(CfsResult.SUCCESS, encoder.writeVersion(1uL))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.DEVICE))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.COUNTER, 42uL))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.MOTOR))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.INDEX, 2uL))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.TEMPERATURE_CENTI_KELVIN, 29815uL))
        assertEquals(CfsResult.SUCCESS, encoder.writeSigned(CfsNumeric.TEMPERATURE_DIFFERENCE_CENTI_KELVIN, -125L))
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.finish())

        assertArrayEquals(expected, encoder.toByteArray())

        val parsed = CompactFieldStreamDocument.parse(expected) as CompactFieldStreamDocument.ParseResult.Valid
        val motor = parsed.document
            .findFirstStructure(CfsConcept.DEVICE)!!
            .findFirstStructure(CfsConcept.MOTOR)!!
        assertEquals(29815uL, motor.findFirstNumeric(CfsNumeric.TEMPERATURE_CENTI_KELVIN)?.asUnsigned())
        assertEquals(-125L, motor.findFirstNumeric(CfsNumeric.TEMPERATURE_DIFFERENCE_CENTI_KELVIN)?.asSigned())
        assertTrue(parsed.document.formatPretty().contains("TemperatureDifferenceCentiKelvin = -125"))
    }

    @Test
    fun bufferedOutputTelemetryGoldenVectorMatchesInertiaBytes() {
        val expected = bytesOf(1, 3, 5, 9, 42, 11, 0xAC, 2, 1, 33, 0xF7, 0xE8, 1)

        val encoder = CompactFieldStreamEncoder()
        assertEquals(CfsResult.SUCCESS, encoder.writeVersion(1uL))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.ODOMETER))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.COUNTER, 42uL))
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.UPTIME, 300uL))
        assertEquals(CfsResult.SUCCESS, encoder.endStructure())
        assertEquals(CfsResult.SUCCESS, encoder.writeUnsigned(CfsNumeric.TEMPERATURE_CENTI_KELVIN, 29815uL))
        assertEquals(CfsResult.SUCCESS, encoder.finish())

        assertArrayEquals(expected, encoder.toByteArray())

        val parsed = CompactFieldStreamDocument.parse(expected) as CompactFieldStreamDocument.ParseResult.Valid
        val pretty = parsed.document.formatPretty()
        assertTrue(pretty.contains("CFS v1"))
        assertTrue(pretty.contains("Odometer {"))
        assertTrue(pretty.contains("Counter = 42"))
        assertTrue(pretty.contains("Uptime = 300"))
        assertTrue(pretty.contains("TemperatureCentiKelvin = 29815"))
    }

    @Test
    fun textByteArrayAndLayoutsRoundTrip() {
        val encoder = CompactFieldStreamEncoder()
        assertEquals(CfsResult.SUCCESS, encoder.writeVersion(1uL))
        assertEquals(CfsResult.SUCCESS, encoder.beginStructure(CfsConcept.IMU))
        assertEquals(CfsResult.SUCCESS, encoder.writeText("IMU-α"))
        assertEquals(CfsResult.SUCCESS, encoder.writeText(""))
        assertEquals(CfsResult.SUCCESS, encoder.writeByteArray(bytesOf(0xDE, 0xAD, 0xBE, 0xEF)))
        assertEquals(CfsResult.SUCCESS, encoder.writeByteArray(ByteArray(0)))
        assertEquals(
            CfsResult.SUCCESS,
            encoder.writeSignedLayout(CfsNumeric.EULER_ROLL_PITCH_YAW, longArrayOf(-120L, 0L, 981L)),
        )
        assertEquals(
            CfsResult.SUCCESS,
            encoder.writeUnsignedLayout(CfsNumeric.VECTOR2_XY, ulongArrayOf(640uL, 480uL)),
        )
        assertEquals(
            CfsResult.SUCCESS,
            encoder.writeSignedLayout(CfsNumeric.QUATERNION_XYZW, longArrayOf(-10L, 20L, -30L, 1000L)),
        )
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
            (imu.children[4] as CompactFieldStreamDocument.CfsNode.Layout).asSignedComponents(),
        )
        assertTrue(
            ulongArrayOf(640uL, 480uL).contentEquals(
                (imu.children[5] as CompactFieldStreamDocument.CfsNode.Layout).asUnsignedComponents(),
            ),
        )
        assertArrayEquals(
            longArrayOf(-10L, 20L, -30L, 1000L),
            (imu.children[6] as CompactFieldStreamDocument.CfsNode.Layout).asSignedComponents(),
        )

        val pretty = parsed.document.formatPretty()
        assertTrue(pretty.contains("Utf8 = \"IMU-α\""))
        assertTrue(pretty.contains("ByteArray[4] = DE AD BE EF"))
        assertTrue(pretty.contains("EulerRollPitchYaw = [-120, 0, 981]"))
        assertTrue(pretty.contains("Vector2XY = [640, 480]"))
        assertTrue(pretty.contains("QuaternionXYZW = [-10, 20, -30, 1000]"))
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
        // Invalid scalar codes (meta or length-delimited or layout)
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
}

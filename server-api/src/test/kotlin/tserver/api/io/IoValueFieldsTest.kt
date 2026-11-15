package tserver.api.io

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class IoValueFieldsTest {
    private fun record(value: IoValue): IoValue = IoValue.Record(mapOf("field" to value))

    @Test fun textIsNotTrimmedCoercedOrGivenADefault() {
        for (value in listOf("", " 能量 ", "玩家🚀")) assertEquals(value, record(IoValue.Text(value)).requireText("field"))
        for (value in listOf(IoValue.Null, IoValue.Number(1.0), IoValue.Bool(true))) {
            val error = assertThrows(IllegalArgumentException::class.java) { record(value).requireText("field") }
            assertTrue(error.message!!.contains("field"))
        }
    }

    @Test fun missingAndNonRecordInputsGiveFieldSpecificErrors() {
        for (input in listOf(IoValue.Null, IoValue.Text("value"), IoValue.Record(emptyMap()))) {
            val error = assertThrows(IllegalArgumentException::class.java) { input.requireText("field") }
            assertTrue(error.message!!.contains("field"))
        }
    }

    @Test fun finiteNumbersKeepFractionAndSign() {
        for (value in listOf(-1.5, 0.0, 0.25, Double.MAX_VALUE)) assertEquals(value, record(IoValue.Number(value)).requireNumber("field"))
    }

    @Test fun numbersRejectNonFiniteAndWrongTypes() {
        for (value in listOf(IoValue.Number(Double.NaN), IoValue.Number(Double.POSITIVE_INFINITY),
            IoValue.Number(Double.NEGATIVE_INFINITY), IoValue.Text("1"), IoValue.Null)) {
            val error = assertThrows(IllegalArgumentException::class.java) { record(value).requireNumber("field") }
            assertTrue(error.message!!.contains("field"))
        }
    }

    @Test fun longAcceptsExactlyRepresentableSafeIntegers() {
        for (value in listOf(-9_007_199_254_740_991L, -1L, 0L, 500L, 86_400_000L, 9_007_199_254_740_991L)) {
            assertEquals(value, record(IoValue.Number(value.toDouble())).requireLong("field"))
        }
    }

    @Test fun longNeverTruncatesFractionsOrSaturatesUnsafeNumbers() {
        for (value in listOf(0.5, -0.5, Double.NaN, Double.POSITIVE_INFINITY, 9_007_199_254_740_992.0,
            -9_007_199_254_740_992.0, Long.MAX_VALUE.toDouble(), Long.MIN_VALUE.toDouble())) {
            val error = assertThrows(IllegalArgumentException::class.java) { record(IoValue.Number(value)).requireLong("field") }
            assertTrue(error.message!!.contains("field"))
        }
    }
}

package dev.finalish.ui.viewer

import org.junit.Assert.assertEquals
import org.junit.Test

class OfficeColumnNameTest {
    @Test fun `excel column names follow standard A-Z AA-ZZ AAA sequence`() {
        assertEquals("A", excelColumnName(0))
        assertEquals("B", excelColumnName(1))
        assertEquals("Z", excelColumnName(25))
        assertEquals("AA", excelColumnName(26))
        assertEquals("AB", excelColumnName(27))
        assertEquals("AZ", excelColumnName(51))
        assertEquals("BA", excelColumnName(52))
        assertEquals("ZZ", excelColumnName(701))
        assertEquals("AAA", excelColumnName(702))
    }
}

package com.carlog.app

import com.carlog.app.data.escapeCsvCell
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class CsvEscapingTest {
    @Test
    fun escapesRfc4180QuotesCommasNewlinesAndNeutralizesFormulas() {
        assertThat(escapeCsvCell(null)).isEqualTo("")
        assertThat(escapeCsvCell(42.5)).isEqualTo("42.5")
        assertThat(escapeCsvCell(-3.25)).isEqualTo("-3.25")
        assertThat(escapeCsvCell(true)).isEqualTo("true")

        assertThat(escapeCsvCell("HPCL, Hyderabad")).isEqualTo("\"HPCL, Hyderabad\"")
        assertThat(escapeCsvCell("Pump \"A\"")).isEqualTo("\"Pump \"\"A\"\"\"")
        assertThat(escapeCsvCell("line1\nline2")).isEqualTo("\"line1\nline2\"")

        assertThat(escapeCsvCell("=CMD|' /C calc'!A0")).isEqualTo("'=CMD|' /C calc'!A0")
        assertThat(escapeCsvCell("+1+2")).isEqualTo("'+1+2")
        assertThat(escapeCsvCell("-1+2")).isEqualTo("'-1+2")
        assertThat(escapeCsvCell("@SUM(1,2)")).isEqualTo("\"'@SUM(1,2)\"")
        assertThat(escapeCsvCell("  =SUM(A1:A2)")).isEqualTo("'  =SUM(A1:A2)")
    }
}

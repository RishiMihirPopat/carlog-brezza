package com.carlog.app

import com.carlog.app.data.buildGpxDocument
import com.carlog.model.GpsSample
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class GpxExportTest {

    @Test
    fun buildsValidGpx11WithXmlEscapingAndSkipsNonFinite() {
        val points = listOf(
            GpsSample(
                tSec = 1_700_000_000.0,
                lat = 17.431612,
                lon = 78.407123,
                speedMps = 14.52,
                altitudeM = 558.4,
                accuracyM = 5f,
            ),
            GpsSample(
                tSec = 1_700_000_001.0,
                lat = Double.NaN,
                lon = 78.407200,
                speedMps = 15.0,
                altitudeM = 559.0,
                accuracyM = 5f,
            ),
            GpsSample(
                tSec = 1_700_000_002.0,
                lat = 17.432100,
                lon = 78.406900,
                speedMps = null,
                altitudeM = null,
                accuracyM = 6f,
            ),
        )

        val gpx = buildGpxDocument(tripName = """Brezza <ZDi+> & "ORR" 'Run'""", points = points)

        assertThat(gpx).contains("""<gpx version="1.1" creator="CarLog Brezza" xmlns="http://www.topografix.com/GPX/1/1">""")
        assertThat(gpx).contains("<name>Brezza &lt;ZDi+&gt; &amp; &quot;ORR&quot; &apos;Run&apos;</name>")
        assertThat(gpx).contains("""<trkpt lat="17.431612" lon="78.407123">""")
        assertThat(gpx).contains("<ele>558.4</ele>")
        assertThat(gpx).contains("<extensions><speed>14.52</speed></extensions>")
        assertThat(gpx).contains("""<trkpt lat="17.432100" lon="78.406900">""")
        assertThat(gpx).doesNotContain("NaN")
        assertThat(gpx.split("<trkpt ").size - 1).isEqualTo(2)
    }
}

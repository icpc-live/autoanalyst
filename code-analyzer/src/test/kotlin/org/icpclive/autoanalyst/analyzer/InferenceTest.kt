package org.icpclive.autoanalyst.analyzer

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class InferenceTest {
    @Test fun legacyPrecedenceUsesLabelsButReturnsOpaqueIds() {
        val settings = Settings("test", Path.of("."), mapOf("cpp" to "cpp"), keywords = mapOf("bridges" to listOf("river", "bridge"), "tour" to listOf("tsp", "aaa")), decorations = listOf("solve"), teamDecorations = mapOf("2" to listOf("fox")))
        val engine = Inference(settings, mapOf("bridges" to "A", "tour" to "B"))
        val cases = mapOf(
            "A/AAA.cpp" to "tour",
            "tsp/AA.cpp" to "bridges",
            "B/river.cpp" to "bridges",
            "B/river2.cpp" to "tour",
            "retry_bridge/B_2.cpp" to "tour",
            "solving_A.cpp" to "bridges",
            "retry_bridge/main.cpp" to "bridges",
            "brdge.cpp" to "bridges",
            "rivar/main.cpp" to "bridges",
            "solvefoxB.cpp" to "tour",
        )
        for ((path, expected) in cases)assertEquals(expected, engine.guess("2", path).problemId, path)
        for (path in listOf("solvefoxB.cpp", "ts.cpp", "A.txt", "main.cpp"))assertNull(engine.guess("1", path).problemId, path)
    }
}

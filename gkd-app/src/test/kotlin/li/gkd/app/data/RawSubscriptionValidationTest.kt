package li.gkd.app.data

import kotlinx.serialization.json.JsonObject
import li.songe.json5.Json5
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RawSubscriptionValidationTest {

    @Test
    fun malformedStringPatternFailsClosedAndInvalidatesGroup() {
        val matcher = RawSubscription.StringMatcher("[", null, null)
        assertFalse(matcher.isValid)
        assertFalse(matcher.match("anything"))

        val group = parseAppGroup(
            """
            {
              name: 'App rules', key: 1,
              rules: [],
              versionName: { pattern: '[' },
            }
            """.trimIndent(),
        )
        assertFalse(group.valid)
        assertNotNull(group.errorDesc)
    }

    @Test
    fun invalidPositionExpressionInvalidatesGroupAndInputParser() {
        val group = parseAppGroup(
            """
            {
              name: 'App rules', key: 1,
              rules: [{ position: { x: 'not-valid(', y: '20' } }],
            }
            """.trimIndent(),
        )
        assertFalse(group.valid)
        assertThrows(IllegalStateException::class.java) {
            SubscriptionInputParser.parse(
                """
                {
                  name: 'App rules', key: 1,
                  rules: [{ position: { x: 'not-valid(', y: '20' } }],
                }
                """.trimIndent(),
            ).parseAppGroup("app.id")
        }
    }

    @Test
    fun nullOptionalPositionCoordinateDoesNotInvalidateGroup() {
        val group = parseAppGroup(
            """
            {
              name: 'App rules', key: 1,
              rules: [{ position: { x: '1', y: '2', left: null } }],
            }
            """.trimIndent(),
        )

        assertTrue(group.valid)
        assertNotNull(group.rules[0].position)
    }

    @Test
    fun malformedExplicitPositionAndSwipeObjectsDoNotDisappear() {
        assertThrows(IllegalStateException::class.java) {
            parseAppGroup("{ name: 'App rules', key: 1, rules: [{ position: 'bad' }] }")
        }
        assertThrows(IllegalStateException::class.java) {
            parseAppGroup("{ name: 'App rules', key: 1, rules: [{ swipeArg: 'bad' }] }")
        }
        assertThrows(IllegalStateException::class.java) {
            parseAppGroup("{ name: 'App rules', key: 1, rules: [{ swipeArg: { start: 'bad', duration: 500 } }] }")
        }
    }

    @Test
    fun invalidSwipeEndAndUnsafeDurationAreRejected() {
        val invalidEndGroup = parseAppGroup(
            """
            {
              name: 'App rules', key: 1,
              rules: [{ swipeArg: { start: { x: '1', y: '2' }, end: { x: 'bad(', y: '4' }, duration: 500 } }],
            }
            """.trimIndent(),
        )
        assertFalse(invalidEndGroup.valid)

        val tooLongGroup = parseAppGroup(
            """
            {
              name: 'App rules', key: 1,
              rules: [{ swipeArg: { start: { x: '1', y: '2' }, duration: 60001 } }],
            }
            """.trimIndent(),
        )
        assertFalse(tooLongGroup.valid)

        val zeroDurationGroup = parseAppGroup(
            """
            {
              name: 'App rules', key: 1,
              rules: [{ swipeArg: { start: { x: '1', y: '2' }, duration: 0 } }],
            }
            """.trimIndent(),
        )
        assertFalse(zeroDurationGroup.valid)
    }

    @Test
    fun validGesturesAndImplicitSelectionInputsRemainValid() {
        val group = parseAppGroup(
            """
            {
              name: 'App rules', key: 1,
              rules: [
                { position: { x: '1', y: '2' } },
                { swipeArg: { start: { x: '1', y: '2' }, end: null, duration: 60000 } },
              ],
            }
            """.trimIndent(),
        )

        assertTrue(group.valid)
        assertNotNull(group.rules[0].position)
        assertNull(group.rules[0].swipeArg)
        assertNull(group.rules[1].position)
        assertEquals(60_000L, group.rules[1].swipeArg?.duration)
        assertNull(group.rules[1].swipeArg?.end)
    }

    @Test
    fun failedExplicitCoordinateCalculationDoesNotFallBackToCenterOrSwipeStart() {
        val center = 50f to 60f
        val start = 10f to 20f

        assertNull(resolvePositionOrFallback(isExplicit = true, calculated = null, fallback = center))
        assertEquals(center, resolvePositionOrFallback(isExplicit = false, calculated = null, fallback = center))
        assertNull(resolvePositionOrFallback(isExplicit = true, calculated = null, fallback = start))
        assertEquals(start, resolvePositionOrFallback(isExplicit = false, calculated = null, fallback = start))
        assertNull(resolvePositionOrFallback(isExplicit = true, calculated = Float.NaN to 1f, fallback = center))
        assertNull(resolvePositionOrFallback(isExplicit = false, calculated = null, fallback = Float.POSITIVE_INFINITY to 1f))
        assertFalse(isFinitePosition(Float.NaN to 1f))
    }

    private fun parseAppGroup(source: String): RawSubscription.RawAppGroup =
        RawSubscription.parseAppGroup(Json5.parseToJsonElement(source) as JsonObject)
}

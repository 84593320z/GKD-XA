package li.gkd.app.data

import kotlinx.serialization.json.JsonObject
import li.songe.json5.Json5
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RawSubscriptionParseErrorTest {

    @Test
    fun stringArrayErrorsNameTheFieldAndTheActualType() {
        val nested = assertThrows(IllegalStateException::class.java) {
            parseAppGroup("{ name: 'g', key: 1, rules: [{ matches: ['a', ['b']] }] }")
        }
        assertEquals("matches[1] must be a string, but got array", nested.message)

        val nullItem = assertThrows(IllegalStateException::class.java) {
            parseAppGroup("{ name: 'g', key: 1, activityIds: ['a', null] }")
        }
        assertEquals("activityIds[1] must be a string, but got null", nullItem.message)

        val objectValue = assertThrows(IllegalStateException::class.java) {
            parseAppGroup("{ name: 'g', key: 1, excludeActivityIds: { a: 'secret' } }")
        }
        assertEquals(
            "excludeActivityIds must be a string or an array of strings, but got object",
            objectValue.message,
        )

        val editorError = assertThrows(IllegalStateException::class.java) {
            SubscriptionInputParser.parse("{ name: 'g', key: 1, rules: [{ matches: [{ a: 1 }] }] }")
                .parseAppGroup("app.id")
        }
        assertTrue(editorError.message.orEmpty().contains("matches[0] must be a string, but got object"))
    }

    @Test
    fun integerAndMatcherErrorsIdentifyTheActualFieldIndexAndType() {
        fun checkField(input: String, expected: String) {
            val error = assertThrows(IllegalStateException::class.java) {
                parseAppGroup("{name:'g', key:1, $input}")
            }
            assertEquals(expected, error.message)
        }
        checkField("scopeKeys:{hidden:'secret'}", "scopeKeys must be an integer or an array of integers, but got object")
        checkField("rules:[{preKeys:[0,null]}]", "preKeys[1] must be an integer, but got null")
        checkField("versionCode:[1]", "versionCode must be an object, but got array")
        checkField("versionName:false", "versionName must be an object, but got boolean")
        checkField("versionCode:{include:[1,{hidden:'secret'}]}", "versionCode.include[1] must be an integer, but got object")
        checkField("versionCode:{minimum:'secret'}", "versionCode.minimum must be an integer, but got string")
        checkField("versionName:{exclude:[[]]}", "versionName.exclude[0] must be a string, but got array")
    }

    @Test
    fun deeplyNestedSubscriptionFailsAsParseError() {
        val nestedInteger = "[".repeat(20_000) + "0" + "]".repeat(20_000)
        val source = """{id:1,name:'nested',version:1,globalGroups:[{key:1,name:'g',scopeKeys:$nestedInteger}]}"""
        val error = assertThrows(IllegalStateException::class.java) {
            RawSubscription.parse(source)
        }
        assertEquals("scopeKeys[0] must be an integer, but got array", error.message)
    }

    private fun parseAppGroup(source: String): RawSubscription.RawAppGroup =
        RawSubscription.parseAppGroup(Json5.parseToJsonElement(source) as JsonObject)
}

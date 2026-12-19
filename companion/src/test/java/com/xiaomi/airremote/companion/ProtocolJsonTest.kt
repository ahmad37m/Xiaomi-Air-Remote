package com.xiaomi.airremote.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Shared vectors for the protocol JSON parser/serializer. MUST stay
 * byte-identical to the copy in the other module except for the
 * package line, so phone and companion can never drift apart.
 */
class ProtocolJsonTest {
    @Test fun producerBodiesRoundTripByteIdentical() {
        // Shapes emitted by buildCommand, statusJson, file_list,
        // okJson/errorJson and withAck today.
        val bodies = listOf(
            "{\"cmd\":\"type\",\"seq\":7,\"id\":\"abc-123\"," +
                "\"ts\":1700000000000,\"text\":\"بحث شاهد\"}",
            "{\"cmd\":\"launch\",\"seq\":8,\"id\":\"x\",\"ts\":1," +
                "\"package\":\"net.mbc.shahidTV\"}",
            "{\"cmd\":\"volume_set\",\"seq\":9,\"id\":\"x\",\"ts\":1," +
                "\"percent\":48}",
            "{\"ack\":7,\"ok\":true,\"app\":\"mi-remote-companion\"," +
                "\"version\":\"1.0.11\",\"width\":1920,\"height\":1080," +
                "\"accessibility\":true,\"storageFreeMb\":-1," +
                "\"volume\":{\"index\":12,\"max\":25,\"percent\":48," +
                "\"muted\":false}}",
            "{\"ok\":true,\"files\":[{\"name\":\"movie.mp4\"," +
                "\"size\":123456,\"mime\":\"video/mp4\"}]}",
            "{\"ok\":false,\"error\":\"أمر غير صالح\"}",
            "{\"ok\":true}",
            "{}",
            "[]",
            "{\"a\":[1,true,false,null,\"x\"],\"b\":{}}",
        )
        for (body in bodies) {
            assertEquals(body, ProtocolJson.stringify(
                ProtocolJson.parse(body)!!
            ))
        }
    }

    @Test fun escapedStringsRoundTripByteIdentical() {
        // escape() output is a fixed point of parse+serialize.
        val originals = listOf(
            "بحث شاهد \"جديد\"",
            "back\\slash",
            "line\nbreak\ttab\rcarriage",
            "control\u0001\u001f end",
            "emoji 😀 و عربي",
            "",
        )
        for (original in originals) {
            val body = "{\"text\":\"" +
                ProtocolJson.escape(original) + "\"}"
            val parsed = ProtocolJson.parseObject(body)!!
            assertEquals(original, parsed.string("text"))
            assertEquals(body, ProtocolJson.stringify(parsed))
        }
    }

    @Test fun allJsonEscapesAreDecoded() {
        val obj = ProtocolJson.parseObject(
            "{\"a\":\"x\\/y\\b\\f\\n\\r\\t\\\"\\\\\"," +
                "\"b\":\"\\u0041\\u0633\"," +
                "\"c\":\"\\ud83d\\ude00\"}"
        )!!
        assertEquals("x/y\b\u000C\n\r\t\"\\", obj.string("a"))
        assertEquals("Aس", obj.string("b"))
        assertEquals("😀", obj.string("c"))
    }

    @Test fun numberLexemesPreservedButTypedStrictly() {
        val body = "{\"a\":48,\"b\":-0,\"c\":1e2,\"d\":48.0," +
            "\"e\":1700000000000,\"f\":-5}"
        val obj = ProtocolJson.parseObject(body)!!
        assertEquals(body, ProtocolJson.stringify(obj))
        assertEquals(48, obj.int("a"))
        assertEquals(1700000000000L, obj.long("e"))
        assertEquals(-5, obj.int("f"))
        // Fractions/exponents are numbers, not integers: the old
        // regex silently read 48 out of 48.0.
        assertNull(obj.long("c"))
        assertNull(obj.long("d"))
        assertEquals(100.0, (obj["c"] as ProtocolJson.Num)
            .toDoubleOrNull()!!, 0.0)
    }

    @Test fun malformedJsonRejectedWholesale() {
        val malformed = listOf(
            "",
            "not json",
            "{",
            "{\"cmd\":\"ping\",}",          // trailing comma
            "{\"cmd\":\"ping\"} garbage",   // trailing content
            "{cmd:\"ping\"}",               // unquoted key
            "{'cmd':'ping'}",              // single quotes
            "{\"cmd\":\"ping\" \"seq\":1}", // missing comma
            "{\"percent\":01}",             // leading zero
            "{\"percent\":+1}",
            "{\"percent\":.5}",
            "{\"percent\":NaN}",
            "{\"percent\":1.}",
            "{\"text\":\"bad\\xescape\"}",
            "{\"text\":\"bad\\u00zz\"}",
            "{\"text\":\"unterminated}",
            "{\"text\":\"raw\nnewline\"}",  // unescaped control
            "[1,2,]",
            "{\"a\":tru}",
            "{\"a\":nul}",
        )
        for (body in malformed) {
            assertNull(body, ProtocolJson.parse(body))
        }
    }

    @Test fun duplicateKeysRejectedAtAnyDepth() {
        // Parser-differential tampering: no side may pick a
        // different copy of cmd/id/sig than the other.
        assertNull(ProtocolJson.parse(
            "{\"cmd\":\"ping\",\"cmd\":\"launch\"}"
        ))
        assertNull(ProtocolJson.parse(
            "{\"cmd\":\"ping\",\"id\":\"a\",\"id\":\"b\"}"
        ))
        assertNull(ProtocolJson.parse(
            "{\"volume\":{\"index\":1,\"index\":2}}"
        ))
        assertNull(ProtocolJson.parse(
            "{\"files\":[{\"name\":\"a\",\"name\":\"b\"}]}"
        ))
    }

    @Test fun nestedOrEmbeddedFieldsCannotSpoofTopLevel() {
        // The old regex found these anywhere in the text.
        assertFalse(ProtocolJson.boolField(
            "{\"ok\":false,\"error\":\"\\\"ok\\\":true\"}", "ok"
        ))
        assertFalse(ProtocolJson.boolField(
            "{\"nested\":{\"ok\":true}}", "ok"
        ))
        assertNull(ProtocolJson.stringField(
            "{\"text\":\"\\\"cmd\\\":\\\"launch\\\"\"}", "cmd"
        ))
        assertNull(ProtocolJson.longField(
            "{\"volume\":{\"index\":12}}", "index"
        ))
        assertTrue(ProtocolJson.boolField(
            "{\"ok\":true,\"error\":\"\\\"ok\\\":false\"}", "ok"
        ))
    }

    @Test fun fieldHelpersAreTypeStrict() {
        val body = "{\"s\":\"48\",\"n\":48,\"b\":\"true\"," +
            "\"big\":99999999999999999999,\"neg\":-3}"
        assertNull(ProtocolJson.stringField(body, "n"))
        assertNull(ProtocolJson.longField(body, "s"))
        assertFalse(ProtocolJson.boolField(body, "b"))
        assertNull(ProtocolJson.longField(body, "big"))
        assertEquals(-3L, ProtocolJson.longField(body, "neg"))
        assertEquals("48", ProtocolJson.stringField(body, "s"))
        assertNull(ProtocolJson.stringField("[]", "s"))
        assertNull(ProtocolJson.stringField("garbage", "s"))
    }

    @Test fun whitespaceToleratedAndNormalized() {
        val obj = ProtocolJson.parseObject(
            "  { \"cmd\" : \"ping\" , \"seq\" : 5 }  "
        )!!
        assertEquals("ping", obj.string("cmd"))
        assertEquals(
            "{\"cmd\":\"ping\",\"seq\":5}",
            ProtocolJson.stringify(obj)
        )
    }

    @Test fun excessiveNestingRejectedNotStackOverflow() {
        val deep = "[".repeat(200) + "]".repeat(200)
        assertNull(ProtocolJson.parse(deep))
        val shallow = "[".repeat(10) + "1" + "]".repeat(10)
        assertEquals(shallow, ProtocolJson.stringify(
            ProtocolJson.parse(shallow)!!
        ))
    }

    @Test fun withoutAndWithPreserveOrder() {
        val obj = ProtocolJson.parseObject(
            "{\"cmd\":\"ping\",\"token\":\"leaked\",\"id\":1," +
                "\"sig\":\"old\",\"ts\":2}"
        )!!
        assertEquals(
            "{\"cmd\":\"ping\",\"id\":1,\"ts\":2}",
            ProtocolJson.stringify(obj.without("token", "sig"))
        )
        assertEquals(
            "{\"cmd\":\"ping\",\"token\":\"leaked\",\"id\":1," +
                "\"sig\":\"new\",\"ts\":2}",
            ProtocolJson.stringify(
                obj.with("sig", ProtocolJson.str("new"))
            )
        )
        assertEquals(
            "{\"cmd\":\"ping\",\"token\":\"leaked\",\"id\":1," +
                "\"sig\":\"old\",\"ts\":2,\"seq\":3}",
            ProtocolJson.stringify(
                obj.with("seq", ProtocolJson.num(3))
            )
        )
    }
}

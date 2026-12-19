package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class BleCommandSignerTest {
    private fun expectedSig(token: String, canonicalBody: String): String {
        val key = MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8))
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(
            ("ble-v2\n" + canonicalBody).toByteArray(Charsets.UTF_8)
        ).joinToString("") { "%02x".format(it) }
    }

    @Test fun signsIdCmdTsAndNeverIncludesToken() {
        val signed = BleCommandSigner.sign(
            "{\"cmd\":\"ping\",\"id\":42,\"ts\":123456}",
            "secret-token"
        )!!
        assertFalse(signed.contains("secret-token"))
        assertFalse(signed.contains("\"token\""))
        assertTrue(signed.contains("\"id\":42"))
        assertTrue(signed.contains("\"ts\":123456"))
        assertTrue(
            signed.contains(
                "\"sig\":\"" +
                    expectedSig(
                        "secret-token",
                        "{\"cmd\":\"ping\",\"id\":42,\"ts\":123456}"
                    ) +
                    "\""
            )
        )
    }

    @Test fun quotedIdIsSignedByItsContents() {
        val signed = BleCommandSigner.sign(
            "{\"cmd\":\"key\",\"id\":\"abc\",\"ts\":99,\"text\":\"home\"}",
            "tok"
        )!!
        assertTrue(
            signed.contains(
                "\"sig\":\"" + expectedSig(
                        "tok",
                        "{\"cmd\":\"key\",\"id\":\"abc\",\"ts\":99," +
                            "\"text\":\"home\"}"
                    ) +
                    "\""
            )
        )
        assertTrue(signed.contains("\"text\":\"home\""))
    }

    @Test fun missingIdAndTsAreAddedBeforeSigning() {
        val signed = BleCommandSigner.sign(
            "{\"cmd\":\"ping\",\"seq\":5}", "tok"
        )!!
        val signedObj = ProtocolJson.parseObject(signed)!!
        val id = signedObj.long("id")!!
        val ts = signedObj.long("ts")!!
        assertTrue(
            signed.contains(
                "\"sig\":\"" + expectedSig(
                    "tok",
                    "{\"cmd\":\"ping\",\"seq\":5,\"id\":$id,\"ts\":$ts}"
                ) + "\""
            )
        )
    }

    @Test fun existingTokenAndSigFieldsAreStripped() {
        val signed = BleCommandSigner.sign(
            "{\"cmd\":\"ping\",\"id\":1,\"ts\":2," +
                "\"token\":\"leaked\",\"sig\":\"old\"}",
            "tok"
        )!!
        assertFalse(signed.contains("leaked"))
        assertFalse(signed.contains("\"old\""))
        assertEquals(
            1,
            ProtocolJson.parseObject(signed)!!.entries
                .count { it.first == "sig" }
        )
    }

    @Test fun signatureDependsOnCommandAndToken() {
        val body = "{\"cmd\":\"ping\",\"id\":1,\"ts\":2}"
        val a = BleCommandSigner.sign(body, "tok")!!
        assertEquals(a, BleCommandSigner.sign(body, "tok"))
        assertNotEquals(a, BleCommandSigner.sign(body, "other"))
        assertNotEquals(
            a,
            BleCommandSigner.sign(
                "{\"cmd\":\"volume_get\",\"id\":1,\"ts\":2}", "tok"
            )
        )
    }

    @Test fun tamperingWithAnyFieldChangesSignature() {
        val a = BleCommandSigner.sign(
            "{\"cmd\":\"launch\",\"id\":1,\"ts\":2," +
                "\"package\":\"net.mbc.shahidTV\"}", "tok"
        )!!
        val b = BleCommandSigner.sign(
            "{\"cmd\":\"launch\",\"id\":1,\"ts\":2," +
                "\"package\":\"com.evil.app\"}", "tok"
        )!!
        assertNotEquals(a, b)
    }

    @Test fun malformedInputRejected() {
        assertNull(BleCommandSigner.sign("not json", "tok"))
        assertNull(BleCommandSigner.sign("{\"id\":1}", "tok"))
        assertNull(
            BleCommandSigner.sign("{\"cmd\":\"ping\"}", "")
        )
        // Duplicate keys and a cmd that is not a top-level string
        // partially matched the historical regex; now rejected.
        assertNull(BleCommandSigner.sign(
            "{\"cmd\":\"ping\",\"cmd\":\"launch\"}", "tok"
        ))
        assertNull(BleCommandSigner.sign(
            "{\"nested\":{\"cmd\":\"ping\"}}", "tok"
        ))
        assertNull(BleCommandSigner.sign(
            "{\"cmd\":42,\"id\":1,\"ts\":2}", "tok"
        ))
        assertNull(BleCommandSigner.sign(
            "{\"cmd\":\"ping\",}", "tok"
        ))
    }

    @Test fun tokenAndSigStrippedWhateverTheirType() {
        // The regex strip only removed string/number values, so an
        // object-valued token would have travelled over BLE.
        val signed = BleCommandSigner.sign(
            "{\"cmd\":\"ping\",\"id\":1,\"ts\":2," +
                "\"token\":{\"leaked\":true},\"sig\":[\"old\"]}",
            "tok"
        )!!
        assertFalse(signed.contains("leaked"))
        assertFalse(signed.contains("old"))
        val obj = ProtocolJson.parseObject(signed)!!
        assertNull(obj["token"])
        assertEquals(
            expectedSig(
                "tok", "{\"cmd\":\"ping\",\"id\":1,\"ts\":2}"
            ),
            obj.string("sig")
        )
    }

    @Test fun canonicalBodyIsWhatCompanionRederives() {
        // Companion canonicalization: parse, drop sig, serialize.
        // It must reproduce exactly the text the signer signed, for
        // every producer shape, or verification would break.
        val bodies = listOf(
            "{\"cmd\":\"ping\"}",
            "{\"cmd\":\"type\",\"seq\":7,\"id\":\"abc\"," +
                "\"ts\":1700000000000,\"text\":\"بحث \\\"شاهد\\\"\\n\"}",
            "{\"cmd\":\"launch\",\"seq\":8,\"id\":\"abc\"," +
                "\"ts\":1700000000000," +
                "\"package\":\"net.mbc.shahidTV\"}",
            "{\"cmd\":\"mic_begin\",\"session\":\"s-1\"}",
        )
        for (body in bodies) {
            val signed = BleCommandSigner.sign(body, "tok")!!
            val obj = ProtocolJson.parseObject(signed)!!
            val canonical = ProtocolJson.stringify(obj.without("sig"))
            assertEquals(
                expectedSig("tok", canonical), obj.string("sig")
            )
        }
    }

    @Test fun tamperingAfterSigningInvalidatesSignature() {
        val signed = BleCommandSigner.sign(
            "{\"cmd\":\"launch\",\"seq\":1,\"id\":\"abc\",\"ts\":99," +
                "\"package\":\"net.mbc.shahidTV\",\"percent\":48}",
            "tok"
        )!!
        val obj = ProtocolJson.parseObject(signed)!!
        val sig = obj.string("sig")!!
        val tampered = listOf(
            obj.with("cmd", ProtocolJson.str("unpair")),
            obj.with("seq", ProtocolJson.num(2)),
            obj.with("id", ProtocolJson.str("evil")),
            obj.with("ts", ProtocolJson.num(100)),
            obj.with("package", ProtocolJson.str("com.evil.app")),
            obj.with("percent", ProtocolJson.num(100)),
            // Adding or removing a field is tampering too.
            obj.with("text", ProtocolJson.str("injected")),
            obj.without("percent"),
        )
        for (evil in tampered) {
            val canonical = ProtocolJson.stringify(
                evil.without("sig")
            )
            assertNotEquals(sig, expectedSig("tok", canonical))
        }
    }
}

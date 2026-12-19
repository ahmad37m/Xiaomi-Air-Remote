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
        val id = Regex("\"id\"\\s*:\\s*(\\d+)").find(signed)!!
            .groupValues[1]
        val ts = Regex("\"ts\"\\s*:\\s*(\\d+)").find(signed)!!
            .groupValues[1]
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
            1, Regex("\"sig\"").findAll(signed).count()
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
    }
}

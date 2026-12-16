package com.docintel.document.config

import com.docintel.document.support.TestIdentity
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.security.KeyPairGenerator
import java.util.Base64

class InternalIdentityPropertiesTest {

    @Test
    fun `reads every key of a comma-separated list`() {
        val value = TestIdentity.publicKeysProperty(TestIdentity.gatewayKey, TestIdentity.foreignKey)

        val keys = InternalIdentityProperties(" $value ,").verificationKeys

        assertEquals(
            listOf(TestIdentity.gatewayKey.toECPublicKey(), TestIdentity.foreignKey.toECPublicKey()),
            keys,
        )
    }

    @Test
    fun `does not start without a key`() {
        assertThrows(IllegalArgumentException::class.java) { InternalIdentityProperties("") }
        assertThrows(IllegalArgumentException::class.java) { InternalIdentityProperties(" , ") }
    }

    @Test
    fun `does not start with a key on another curve`() {
        val p384 = TestIdentity.publicKeysProperty(ECKeyGenerator(Curve.P_384).generate())

        val error = assertThrows(IllegalArgumentException::class.java) { InternalIdentityProperties(p384) }

        assertTrue(error.message!!.contains("is not a P-256 key"), error.message)
    }

    @Test
    fun `does not start with a secp256k1 key, which is 256 bits and not P-256`() {
        assertThrows(IllegalArgumentException::class.java) { InternalIdentityProperties(SECP256K1_PUBLIC_KEY) }
    }

    @Test
    fun `does not start with an RSA key or with text that is no key`() {
        val rsa = Base64.getEncoder().encodeToString(
            KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().public.encoded
        )

        assertThrows(IllegalArgumentException::class.java) { InternalIdentityProperties(rsa) }
        assertThrows(IllegalArgumentException::class.java) { InternalIdentityProperties("not-base64!") }
    }

    private companion object {
        /** SPKI DER of a throwaway secp256k1 public key (`openssl ecparam -name secp256k1`). */
        const val SECP256K1_PUBLIC_KEY =
            "MFYwEAYHKoZIzj0CAQYFK4EEAAoDQgAEirEb7HX+yQ0ceYtGEkFxcGTItkJkM/l+KKY+47b6wmQQz06HuzE8VvShLfdEm7V0DEHHo0OhOYxqEBbIvQvWsA=="
    }
}

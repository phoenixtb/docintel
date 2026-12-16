package com.docintel.admin.config

import com.docintel.admin.support.TestIdentity
import com.docintel.admin.support.TestServices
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

    // ---- Service keys --------------------------------------------------------------------------

    private val ownKey = TestServices.privateKeyProperty()

    @Test
    fun `reads the backends that may call this service and their keys`() {
        val value = " ${TestServices.publicKeysProperty("document-service")} ; ;${TestServices.publicKeysProperty("data-loader")};"

        val trusted = InternalServiceProperties(value, ownKey).trustedServices

        assertEquals(TestServices.trusted("document-service", "data-loader"), trusted)
    }

    @Test
    fun `does not start with one key listed for two backends`() {
        val key = TestServices.publicKeysProperty("data-loader").substringAfter('=')

        val error = assertThrows(IllegalArgumentException::class.java) {
            InternalServiceProperties("data-loader=$key;ingestion-service=$key", ownKey)
        }

        assertEquals("internal.service.public-keys lists one key for data-loader and ingestion-service", error.message)
    }

    @Test
    fun `an empty list means no backend may call this service`() {
        assertEquals(emptyMap<String, Any>(), InternalServiceProperties("", ownKey).trustedServices)
    }

    @Test
    fun `reads several keys of one backend while its key is rotated`() {
        val old = TestServices.publicKeysProperty("document-service")
        val new = TestServices.publicKeysProperty("data-loader").substringAfter('=')

        val trusted = InternalServiceProperties("$old,$new", ownKey).trustedServices

        assertEquals(
            listOf(TestServices.documentService.toECPublicKey(), TestServices.dataLoader.toECPublicKey()),
            trusted["document-service"],
        )
    }

    @Test
    fun `does not start with a malformed list of trusted backends`() {
        val key = TestServices.publicKeysProperty("document-service")
        for (value in listOf("document-service", "=abc", "admin-service=", "admin-service=not-base64!", "$key;$key")) {
            assertThrows(IllegalArgumentException::class.java, { InternalServiceProperties(value, ownKey) }, value)
        }
    }

    @Test
    fun `does not start without its own private key or with one that is no P-256 key`() {
        val p384 = Base64.getEncoder().encodeToString(ECKeyGenerator(Curve.P_384).generate().toECPrivateKey().encoded)

        assertThrows(IllegalArgumentException::class.java) { InternalServiceProperties("", "") }
        assertThrows(IllegalArgumentException::class.java) { InternalServiceProperties("", p384) }
    }

    @Test
    fun `does not quote a malformed private key in the error or in toString`() {
        val error = assertThrows(IllegalArgumentException::class.java) { InternalServiceProperties("", "c2VjcmV0LW1hdGVyaWFs") }

        assertTrue(!error.message!!.contains("c2VjcmV0"), error.message)
        assertEquals(null, error.cause)
        assertTrue(!InternalServiceProperties("", ownKey).toString().contains(ownKey))
    }

    private companion object {
        /** SPKI DER of a throwaway secp256k1 public key (`openssl ecparam -name secp256k1`). */
        const val SECP256K1_PUBLIC_KEY =
            "MFYwEAYHKoZIzj0CAQYFK4EEAAoDQgAEirEb7HX+yQ0ceYtGEkFxcGTItkJkM/l+KKY+47b6wmQQz06HuzE8VvShLfdEm7V0DEHHo0OhOYxqEBbIvQvWsA=="
    }
}

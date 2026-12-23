package cat.jordi.wakker.endolls

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/** TPAP, amb els vectors de l'RFC 9383 i els del crate tapo (tpap_spake2p.rs i tpap_cipher.rs). */
class TpapTest {
    private fun hex(s: String) = Tpap.deHex(s)
    private fun escalar(s: String) = BigInteger(1, hex(s)).mod(P256.N)

    @Test
    fun spake2pQuadraAmbElVectorDeLRfc9383() {
        val prova = Tpap.demostraAmb(
            escalar("bb8e1bbcf3c48f62c08db243652ae55d3e5586053fca77102994f23ad95491b3"),
            escalar("7e945f34d78785b8a3ef44d0df5a1a97d6b3b460409a345ca7830387a74b1dba"),
            escalar("d1232c8e8693d02368976c174e2088851b8365d0d79a9eee709c6a05a2fad539"),
            "SPAKE2+-P256-SHA256-HKDF-SHA256-HMAC-SHA256 Test Vectors".toByteArray(),
            "client".toByteArray(), "server".toByteArray(),
            hex("04c0f65da0d11927bdf5d560c69e1d7d939a05b0e88291887d679fcadea75810fb5cc1ca7494db39e82ff2f50665255d76173e09986ab46742c798a9a68437b048"),
        )
        assertArrayEquals(hex("04ef3bd051bf78a2234ec0df197f7828060fe9856503579bb1733009042c15c0c1de127727f418b5966afadfdd95a6e4591d171056b333dab97a79c7193e341727"), prova.part)
        assertArrayEquals(hex("926cc713504b9b4d76c9162ded04b5493e89109f6d89462cd33adc46fda27527"), prova.confirma)
        assertArrayEquals(hex("0c5f8ccd1413423a54f6c1fb26ff01534a87f893779c6e68666d772bfd91f3e7"), prova.clauCompartida)
        assertArrayEquals(hex("ccd53c7c1fa37b64a462b40db8be101cedcf838950162902054e644b400f1680"), prova.clauConfirmaEndoll)
        assertTrue(prova.comprova(hex("9747bcc4f8fe9f63defee53ac9b07876d907d55047e6ff2def2e7529089d3e68")))
        assertFalse(prova.comprova(prova.confirma))
    }

    @Test
    fun w0iW1SonLesDuesMeitatsDelPbkdf2() {
        val (w0, w1) = Tpap.w0w1("f3bbbd66a63d4bf1747940578ec3d0103530e21d", "0123456789abcdef".toByteArray(), 3000)
        assertArrayEquals(hex("f01588c03f935783a7c530a83ab1ade1a3261b13005521b6946dc5c7ad259f2c"), P256.a32(w0))
        assertArrayEquals(hex("de9bd4a17ba3b23e2a26fbf5ae94010c68f5e0e34388fe6ec227fcb45bd0b42e"), P256.a32(w1))
    }

    @Test
    fun laCredencialDelsEndollsEsElSha1DeLaContrasenya() {
        assertEquals("f3bbbd66a63d4bf1747940578ec3d0103530e21d", Tpap.sha1Hex("hunter2"))
        val extra = JSONObject("""{"type":"password_shadow","params":{"passwd_id":2}}""")
        assertEquals("f3bbbd66a63d4bf1747940578ec3d0103530e21d", Tpap.credencial(Tpap.sha1Hex("hunter2"), extra))
        for (e in listOf(null, JSONObject("""{"type":"password_shadow","params":{"passwd_id":4}}"""))) {
            assertTrue(runCatching { Tpap.credencial("x", e) }.exceptionOrNull() is TpapNoSuportat)
        }
    }

    @Test
    fun laXifraQuadraAmbLaDelCrate() {
        val sessio = SessioTpap("h", "http://h", false, ByteArray(32) { it.toByte() }, 0x01020304, 1000)
        val (cos, seq) = sessio.xifra("""{"method":"get_device_info"}""")
        assertEquals(0x01020304, seq)
        assertArrayEquals(hex("01020304c0331c1c36a5df4ce0c68e5a27b2667ebf842dc994a3fd24b9e860a60fab76d4b66b9b669d95cca10c012f13"), cos)
        assertEquals("""{"method":"get_device_info"}""", sessio.desxifra(cos, seq))
        // La resposta a una altra petició, o tocada, no es desxifra
        assertNull(sessio.desxifra(cos, seq + 1))
        assertNull(sessio.desxifra(cos.copyOf().also { it[10] = (it[10] + 1).toByte() }, seq))
        assertEquals(seq + 1, sessio.xifra("x").second)
    }

    @Test
    fun ccmQuadraAmbElVectorDeLRfc3610() {
        // RFC 3610, «Packet Vector #1» té un nonce de 13 bytes; aquest és el de NIST SP 800-38C, exemple 3 (nonce de 12,
        // etiqueta de 8), adaptat: amb etiqueta de 16 es comprova que xifrar i desxifrar tornen el mateix, i les vores
        val clau = hex("404142434445464748494a4b4c4d4e4f")
        val nonce = hex("101112131415161718191a1b")
        for (n in listOf(0, 1, 15, 16, 17, 100)) {
            val text = ByteArray(n) { it.toByte() }
            val x = Tpap.xifraCcm(clau, nonce, text)
            assertEquals(n + 16, x.size)
            assertArrayEquals(text, Tpap.desxifraCcm(clau, nonce, x))
        }
    }

    @Test
    fun unaPartQueNoEsDeLaCorbaEsRebutja() {
        val dolenta = byteArrayOf(4) + ByteArray(64) { 1 }
        assertTrue(runCatching { Tpap.demostra("c", ByteArray(16), 1, ByteArray(32), ByteArray(32), dolenta) }.isFailure)
        assertNull(P256.llegeix(dolenta))
        // Una part que treu la contrasenya i deixa l'infinit
        val (w0, _) = Tpap.w0w1("c", ByteArray(16), 1)
        val n = P256.llegeix(hex("03d8bbd6c639c62937b04d997f38c3770719c629d7014d49a24b4f98baa1292b49"))!!
        val trampa = P256.bytes(P256.mult(w0, n)!!)
        assertTrue(runCatching { Tpap.demostra("c", ByteArray(16), 1, ByteArray(32), ByteArray(32), trampa) }.isFailure)
    }

    @Test
    fun ladrecaDeLesPeticions() {
        assertEquals("http://192.168.1.100:80", Tpap.adreca("192.168.1.100", Tpap.InfoTpap(0, 80, listOf(2))))
        assertEquals("http://10.0.2.2:8081", Tpap.adreca("10.0.2.2:8081", Tpap.InfoTpap(0, 80, listOf(2))))
        assertEquals("https://192.168.1.5:443", Tpap.adreca("192.168.1.5", Tpap.InfoTpap(1, 443, listOf(2))))
        assertTrue(runCatching { Tpap.adreca("h", Tpap.InfoTpap(2, 4433, listOf(2))) }.exceptionOrNull() is TpapNoSuportat)
    }
}

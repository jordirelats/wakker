package cat.jordi.wakker.endolls

import org.json.JSONObject
import java.io.IOException
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * TPAP, el protocol dels Tapo de firmware 1.4 o més nou (des de l'octubre del 2025) quan a l'app de Tapo la «Compatibilitat
 * amb tercers» és apagada. Copiat del crate `tapo` (0.11.1 o més nou: tpap_protocol.rs, tpap_spake2p.rs, tpap_cipher.rs),
 * que es prova amb endolls de debò; les proves ([TpapTest]) fan servir els seus vectors i els de l'RFC 9383.
 *
 * - L'entrada és SPAKE2+ (RFC 9383) sobre P-256 amb SHA-256: `pake_register` (el nostre atzar → l'atzar, la sal, les
 *   iteracions i la part de l'endoll) i `pake_share` (la nostra part i la prova → la de l'endoll, el testimoni `stok` i la
 *   primera seqüència). La «contrasenya» és el sha1 en hexadecimal de la contrasenya del compte de Tapo
 *   (`password_shadow` 2), que és el que l'app desa ([Config.tapoTpap]); l'usuari sempre és «admin».
 * - Les peticions van xifrades amb AES-128-CCM (nonce de 12 bytes, etiqueta de 16) a `…/stok=<testimoni>/ds`, amb la
 *   seqüència al davant; la resposta torna amb la mateixa seqüència.
 * - Un endoll que rep massa contrasenyes dolentes es bloqueja una estona: l'app no hi torna a provar la mateixa en mitja hora.
 */
object Tpap {
    private val atzar = SecureRandom()
    private const val MAX_ITERACIONS = 100_000

    // --- Les peces criptogràfiques ---

    fun sha256(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run { parts.forEach(::update); digest() }

    fun hmac(clau: ByteArray, vararg dades: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        // HMAC amb una clau buida és el mateix que amb 32 zeros (Java no accepta la clau buida)
        init(SecretKeySpec(if (clau.isEmpty()) ByteArray(32) else clau, "HmacSHA256"))
        dades.forEach(::update)
        doFinal()
    }

    /** HKDF-SHA256 (RFC 5869). */
    fun hkdf(ikm: ByteArray, sal: ByteArray, info: ByteArray, llargada: Int): ByteArray {
        val prk = hmac(sal, ikm)
        val sortida = java.io.ByteArrayOutputStream()
        var t = ByteArray(0)
        var i = 1
        while (sortida.size() < llargada) {
            t = hmac(prk, t, info, byteArrayOf(i++.toByte()))
            sortida.write(t)
        }
        return sortida.toByteArray().copyOf(llargada)
    }

    /** PBKDF2-HMAC-SHA256. */
    fun pbkdf2(contrasenya: ByteArray, sal: ByteArray, iteracions: Int, llargada: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(contrasenya, "HmacSHA256")) }
        val sortida = java.io.ByteArrayOutputStream()
        var bloc = 1
        while (sortida.size() < llargada) {
            mac.update(sal)
            var u = mac.doFinal(byteArrayOf((bloc ushr 24).toByte(), (bloc ushr 16).toByte(), (bloc ushr 8).toByte(), bloc.toByte()))
            val t = u.copyOf()
            repeat(iteracions - 1) {
                u = mac.doFinal(u)
                for (k in t.indices) t[k] = (t[k].toInt() xor u[k].toInt()).toByte()
            }
            sortida.write(t)
            bloc++
        }
        return sortida.toByteArray().copyOf(llargada)
    }

    fun sha1Hex(text: String): String =
        MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun md5Hex(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    // --- AES-128-CCM (RFC 3610), amb un nonce de 12 bytes i una etiqueta de 16, sense dades associades ---

    private fun aes(clau: ByteArray) = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(clau, "AES")) }

    /** El bloc del comptador: la llargada del camp del comptador menys 1 (2), el nonce, i el número en 3 bytes. */
    private fun comptador(nonce: ByteArray, i: Int) = byteArrayOf(2) + nonce + byteArrayOf((i ushr 16).toByte(), (i ushr 8).toByte(), i.toByte())

    private fun macCcm(c: Cipher, nonce: ByteArray, text: ByteArray): ByteArray {
        // B0: les banderes (sense dades associades, etiqueta de 16: (16 - 2) / 2 = 7, comptador de 3 bytes: 3 - 1 = 2)
        val n = text.size
        var x = c.doFinal(byteArrayOf((7 shl 3 or 2).toByte()) + nonce + byteArrayOf((n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
        var i = 0
        while (i < n) {
            val bloc = ByteArray(16)
            System.arraycopy(text, i, bloc, 0, minOf(16, n - i))
            for (k in 0 until 16) bloc[k] = (bloc[k].toInt() xor x[k].toInt()).toByte()
            x = c.doFinal(bloc)
            i += 16
        }
        return x
    }

    private fun ctr(c: Cipher, nonce: ByteArray, dades: ByteArray): ByteArray {
        val sortida = ByteArray(dades.size)
        var i = 0
        var bloc = 1
        while (i < dades.size) {
            val s = c.doFinal(comptador(nonce, bloc++))
            for (k in 0 until minOf(16, dades.size - i)) sortida[i + k] = (dades[i + k].toInt() xor s[k].toInt()).toByte()
            i += 16
        }
        return sortida
    }

    fun xifraCcm(clau: ByteArray, nonce: ByteArray, text: ByteArray): ByteArray {
        require(nonce.size == 12 && text.size < (1 shl 24))
        val c = aes(clau)
        val t = macCcm(c, nonce, text)
        val s0 = c.doFinal(comptador(nonce, 0))
        return ctr(c, nonce, text) + ByteArray(16) { (t[it].toInt() xor s0[it].toInt()).toByte() }
    }

    /** El text, o null si l'etiqueta no quadra. */
    fun desxifraCcm(clau: ByteArray, nonce: ByteArray, xifrat: ByteArray): ByteArray? {
        if (nonce.size != 12 || xifrat.size < 16) return null
        val c = aes(clau)
        val text = ctr(c, nonce, xifrat.copyOfRange(0, xifrat.size - 16))
        val t = macCcm(c, nonce, text)
        val s0 = c.doFinal(comptador(nonce, 0))
        val esperada = ByteArray(16) { (t[it].toInt() xor s0[it].toInt()).toByte() }
        return if (MessageDigest.isEqual(esperada, xifrat.copyOfRange(xifrat.size - 16, xifrat.size))) text else null
    }

    // --- SPAKE2+ (RFC 9383), el costat de qui demostra que sap la contrasenya ---

    /** Els punts M i N que l'RFC 9383 dona per a P-256 (comprimits). */
    private val M by lazy { P256.llegeix(deHex("02886e2f97ace46e55ba9dd7242579f2993b64e16ef3dcab95afd497333d8fa12f"))!! }
    private val N by lazy { P256.llegeix(deHex("03d8bbd6c639c62937b04d997f38c3770719c629d7014d49a24b4f98baa1292b49"))!! }

    class Prova(val part: ByteArray, val confirma: ByteArray, val clauCompartida: ByteArray, internal val clauConfirmaEndoll: ByteArray) {
        /** Si l'endoll ha demostrat que també sap la contrasenya. */
        fun comprova(confirmaEndoll: ByteArray) = MessageDigest.isEqual(hmac(clauConfirmaEndoll, part), confirmaEndoll)
    }

    /** w0 i w1: les dues meitats (40 bytes cada una) del PBKDF2 de la credencial, reduïdes mòdul l'ordre del grup. */
    fun w0w1(credencial: String, sal: ByteArray, iteracions: Int): Pair<BigInteger, BigInteger> {
        val k = pbkdf2(credencial.toByteArray(Charsets.UTF_8), sal, iteracions, 80)
        return BigInteger(1, k.copyOfRange(0, 40)).mod(P256.N) to BigInteger(1, k.copyOfRange(40, 80)).mod(P256.N)
    }

    fun demostra(credencial: String, sal: ByteArray, iteracions: Int, atzarNostre: ByteArray, atzarEndoll: ByteArray, partEndoll: ByteArray): Prova {
        val (w0, w1) = w0w1(credencial, sal, iteracions)
        var x: BigInteger
        do { x = BigInteger(256, atzar) } while (x.signum() == 0 || x >= P256.N)
        val context = sha256("PAKE V1".toByteArray(), atzarNostre, atzarEndoll)
        return demostraAmb(w0, w1, x, context, ByteArray(0), ByteArray(0), partEndoll)
    }

    internal fun demostraAmb(
        w0: BigInteger, w1: BigInteger, x: BigInteger, context: ByteArray, idNostre: ByteArray, idEndoll: ByteArray, partEndoll: ByteArray,
    ): Prova {
        val part = P256.suma(P256.mult(x, P256.G), P256.mult(w0, M))!!
        val y = P256.llegeix(partEndoll) ?: throw IOException("La part de l'endoll (dev_share) no és un punt de la corba")
        val sensePas = P256.suma(y, P256.neg(P256.mult(w0, N)))
        val z = P256.mult(x, sensePas)
        val v = P256.mult(w1, sensePas)
        if (z == null || v == null) throw IOException("La part de l'endoll (dev_share) no deixa cap clau secreta")
        val partB = P256.bytes(part)
        val yB = P256.bytes(y)
        val tt = java.io.ByteArrayOutputStream()
        for (item in listOf(context, idNostre, idEndoll, P256.bytes(M), P256.bytes(N), partB, yB, P256.bytes(z), P256.bytes(v), P256.a32(w0))) {
            val n = item.size.toLong()
            for (k in 0 until 8) tt.write((n ushr (8 * k)).toInt() and 0xff)
            tt.write(item)
        }
        val principal = sha256(tt.toByteArray())
        val confirma = hkdf(principal, ByteArray(0), "ConfirmationKeys".toByteArray(), 64)
        val compartida = hkdf(principal, ByteArray(0), "SharedKey".toByteArray(), 32)
        return Prova(partB, hmac(confirma.copyOfRange(0, 32), yB), compartida, confirma.copyOfRange(32, 64))
    }

    /**
     * La credencial que demana l'endoll a `extra_crypt`. Els endolls demanen `password_shadow` 2: el sha1 de la contrasenya,
     * que és el que l'app desa. Les altres (la contrasenya tal qual, o sha256-crypt de les càmeres) l'app no les pot fer.
     */
    fun credencial(sha1Contrasenya: String, extra: JSONObject?): String {
        val tipus = extra?.optString("type")
        val id = extra?.optJSONObject("params")?.optInt("passwd_id", -1)
        if (tipus == "password_shadow" && id == 2) return sha1Contrasenya
        throw TpapNoSuportat("la contrasenya com a $tipus $id")
    }

    // --- La sessió ---

    /** Com vol l'endoll que s'hi entri: l'esquema i el port (el que respon a `discover`). */
    data class InfoTpap(val tls: Int, val port: Int, val pake: List<Int>)

    /**
     * Contrasenyes dolentes recents (endoll + credencial → fins quan no s'hi torna a provar) i endolls bloquejats (endoll →
     * fins quan no s'hi prova cap contrasenya), perquè l'endoll no es bloquegi ni allargui el bloqueig. Només dins del procés:
     * el que es queda és [Config.tapoTpapRebutjat].
     */
    private val dolentes = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, IOException>>()
    private val bloquejats = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private const val ESPERA_DOLENTA = 30 * 60L

    /** Pregunta a l'endoll si parla TPAP i com: null si no (un Tapo vell, o un que no respon a `discover`). */
    fun descobreix(host: String, tempsMs: Int): InfoTpap? {
        val c = postJson("http://$host/", JSONObject().put("method", "login").put("params", JSONObject().put("sub_method", "discover")), tempsMs)
        if (c.responseCode != 200) return null
        val r = runCatching { JSONObject(String(Klap.llegeixCos(c, 64 * 1024), Charsets.UTF_8)) }.getOrNull() ?: return null
        if (r.optInt("error_code", -1) == -2101) { bloquejats[host] = Klap.monoton() + ESPERA_DOLENTA; throw TapoBloquejat() }
        if (r.optInt("error_code", -1) != 0) return null
        val t = r.optJSONObject("result")?.optJSONObject("tpap") ?: return null
        val pake = t.optJSONArray("pake")?.let { a -> (0 until a.length()).map { a.optInt(it, -1) } } ?: emptyList()
        return InfoTpap(t.optInt("tls", 0), t.optInt("port", 80), pake)
    }

    /** L'adreça de les peticions: la de l'endoll amb el port que diu, tret que l'adreça ja en porti un (un port redirigit). */
    internal fun adreca(host: String, info: InfoTpap): String {
        val esquema = when (info.tls) {
            0 -> "http"
            1 -> "https"
            else -> throw TpapNoSuportat("tls ${info.tls}")
        }
        val ambPort = host.substringAfterLast(':', "").let { it.isNotEmpty() && it.all(Char::isDigit) }
        return if (ambPort) "$esquema://$host" else "$esquema://$host:${info.port}"
    }

    /** Entra a l'endoll amb el sha1 de la contrasenya del compte de Tapo: `pake_register` i `pake_share`. */
    fun obre(host: String, sha1Contrasenya: String, tempsMs: Int): SessioTpap {
        bloquejats[host]?.let { fins -> if (Klap.monoton() < fins) throw TapoBloquejat() else bloquejats.remove(host) }
        val info = descobreix(host, tempsMs) ?: throw NoParlaTpap()
        // Un endoll en mode de configuració (pake 0) no és d'aquest compte; l'app de Tapo fa servir la contrasenya del compte (2)
        if (2 !in info.pake || 0 in info.pake) throw TpapNoSuportat("pake ${info.pake}")
        val url = adreca(host, info)
        val clauDolenta = "$host|$sha1Contrasenya"
        dolentes[clauDolenta]?.let { (fins, error) -> if (Klap.monoton() < fins) throw error else dolentes.remove(clauDolenta) }

        val atzarNostre = ByteArray(32).also(atzar::nextBytes)
        val b64 = Base64.getEncoder()
        val reg = login(url, "pake_register", JSONObject()
            .put("username", md5Hex("admin"))
            .put("user_random", b64.encodeToString(atzarNostre))
            .put("cipher_suites", org.json.JSONArray().put(1))
            .put("encryption", org.json.JSONArray().put("aes_128_ccm"))
            .put("passcode_type", "userpw"), tempsMs, clauDolenta, host)
        if (reg.optInt("cipher_suites") != 1 || reg.optString("encryption") != "aes_128_ccm") throw TpapNoSuportat("${reg.optInt("cipher_suites")} ${reg.optString("encryption")}")
        val iteracions = (reg.opt("iterations") as? Number)?.toLong() ?: 0
        if (iteracions !in 1..MAX_ITERACIONS) throw IOException("L'endoll $host demana $iteracions iteracions")
        val dec = Base64.getDecoder()
        fun camp(nom: String) = runCatching { dec.decode(reg.getString(nom)) }.getOrElse { throw IOException("L'endoll $host respon sense $nom", it) }
        val atzarEndoll = camp("dev_random")
        if (atzarEndoll.size != 32) throw IOException("L'endoll $host respon un dev_random de ${atzarEndoll.size} bytes")
        val credencial = credencial(sha1Contrasenya, reg.optJSONObject("extra_crypt"))
        val prova = demostra(credencial, camp("dev_salt"), iteracions.toInt(), atzarNostre, atzarEndoll, camp("dev_share"))

        val share = login(url, "pake_share", JSONObject()
            .put("user_share", b64.encodeToString(prova.part))
            .put("user_confirm", b64.encodeToString(prova.confirma)), tempsMs, clauDolenta, host)
        val confirmaEndoll = runCatching { dec.decode(share.getString("dev_confirm")) }.getOrNull()
        if (confirmaEndoll == null || !prova.comprova(confirmaEndoll)) throw IOException("L'endoll $host no ha demostrat que sap la contrasenya")
        val testimoni = share.optString("stok").takeIf { it.isNotBlank() && it.all { c -> c.isLetterOrDigit() || c in "-_" } }
            ?: throw IOException("L'endoll $host respon sense un stok vàlid")
        val primera = (share.opt("start_seq") as? Number)?.toLong()?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }
            ?: throw IOException("L'endoll $host respon sense un start_seq vàlid")
        return SessioTpap(host, "$url/stok=$testimoni/ds", info.tls == 1, prova.clauCompartida, primera.toInt(), tempsMs)
    }

    private fun login(url: String, pas: String, params: JSONObject, tempsMs: Int, clauDolenta: String, host: String): JSONObject {
        val c = postJson("$url/", JSONObject().put("method", "login").put("params", params.put("sub_method", pas)), tempsMs)
        if (c.responseCode != 200) throw IOException("L'endoll respon ${c.responseCode} a $pas")
        val r = runCatching { JSONObject(String(Klap.llegeixCos(c, 64 * 1024), Charsets.UTF_8)) }
            .getOrElse { throw IOException("L'endoll respon a $pas amb una cosa que no és JSON", it) }
        when (val codi = r.optInt("error_code", -1)) {
            0 -> return r.optJSONObject("result") ?: throw IOException("L'endoll respon sense resultat a $pas")
            // La contrasenya no és la seva (a pake_share, una càmera ho diu amb el de sessió caducada); i l'endoll bloquejat
            -2203 -> CredencialsDolentes().also { dolentes[clauDolenta] = (Klap.monoton() + ESPERA_DOLENTA) to it }.let { throw it }
            -40401 -> if (pas == "pake_share") CredencialsDolentes().also { dolentes[clauDolenta] = (Klap.monoton() + ESPERA_DOLENTA) to it }.let { throw it }
                else throw ErrorEndoll(codi, "L'endoll respon $codi a $pas")
            -2101 -> { bloquejats[host] = Klap.monoton() + ESPERA_DOLENTA; throw TapoBloquejat() }
            -2201, -2202 -> throw TpapNoSuportat("error $codi a $pas")
            else -> throw ErrorEndoll(codi, "L'endoll respon $codi a $pas")
        }
    }

    private fun postJson(url: String, cos: JSONObject, tempsMs: Int): HttpURLConnection {
        val c = connexio(url, tempsMs)
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(cos.toString().toByteArray(Charsets.UTF_8)) }
        return c
    }

    /**
     * Una connexió a l'endoll. Amb `tls` 1 l'endoll té un certificat que no es pot verificar (com el crate tapo, no es
     * comprova): l'entrada SPAKE2+ ja demostra que a l'altra banda hi ha qui sap la contrasenya, i ho xifra tot.
     */
    internal fun connexio(url: String, tempsMs: Int): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        if (c is HttpsURLConnection) {
            c.sslSocketFactory = sslSenseVerificar
            c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
        }
        c.connectTimeout = tempsMs
        c.readTimeout = tempsMs
        return c
    }

    private val sslSenseVerificar by lazy {
        val tot = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(tot), SecureRandom()) }.socketFactory
    }

    fun deHex(hex: String): ByteArray = ByteArray(hex.length / 2) { i -> hex.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
}

/** Una sessió amb un Tapo que parla TPAP: la clau i el nonce de la clau compartida, i la seqüència, que puja a cada petició. */
class SessioTpap internal constructor(
    private val host: String, private val url: String, private val https: Boolean, clauCompartida: ByteArray, primeraSeq: Int, private val tempsMs: Int,
) : SessioTapo {
    private val clau = Tpap.hkdf(clauCompartida, "tp-kdf-salt-aes128-key".toByteArray(), "tp-kdf-info-aes128-key".toByteArray(), 16)
    private val nonceBase = Tpap.hkdf(clauCompartida, "tp-kdf-salt-aes128-iv".toByteArray(), "tp-kdf-info-aes128-iv".toByteArray(), 12)
    internal var seq = primeraSeq
    // No se sap quant dura: es torna a entrar quan l'endoll diu que ja no la coneix, i com a molt cada 12 hores
    private val caducaTs = Klap.monoton() + 12 * 3600

    override val caducada get() = Klap.monoton() >= caducaTs

    /** El nonce d'una seqüència: els 8 primers bytes del de la clau i la seqüència. */
    private fun nonce(s: Int) = nonceBase.copyOfRange(0, 8) + java.nio.ByteBuffer.allocate(4).putInt(s).array()

    /** Xifra un missatge amb la seqüència següent: la seqüència (4 bytes) i el text xifrat amb l'etiqueta. */
    fun xifra(missatge: String): Pair<ByteArray, Int> {
        val s = seq++
        return (java.nio.ByteBuffer.allocate(4).putInt(s).array() + Tpap.xifraCcm(clau, nonce(s), missatge.toByteArray(Charsets.UTF_8))) to s
    }

    /** Desxifra una resposta, que ha de venir amb la seqüència de la petició; null si no es pot. */
    fun desxifra(cos: ByteArray, s: Int): String? {
        if (cos.size < 4 + 16 || java.nio.ByteBuffer.wrap(cos, 0, 4).int != s) return null
        return Tpap.desxifraCcm(clau, nonce(s), cos.copyOfRange(4, cos.size))?.toString(Charsets.UTF_8)
    }

    override fun peticio(metode: String, params: JSONObject?): JSONObject {
        val (xifrat, s) = xifra(cosPeticio(metode, params).toString())
        val c = Tpap.connexio(url, tempsMs)
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/octet-stream")
        c.outputStream.use { it.write(xifrat) }
        val resposta = Klap.llegeixCos(c, 1024 * 1024)
        if (c.responseCode == 401 || c.responseCode == 403) throw SessioTancada()
        if (c.responseCode != 200) throw IOException("L'endoll $host respon ${c.responseCode}")
        val text = desxifra(resposta, s)
            // Un endoll que ja no coneix la sessió respon amb un error_code en JSON pla
            ?: if (runCatching { JSONObject(String(resposta, Charsets.UTF_8)).optInt("error_code", 0) != 0 }.getOrDefault(false)) throw SessioTancada()
            else throw IOException("No es pot desxifrar la resposta de l'endoll $host")
        return try {
            JSONObject(text)
        } catch (e: org.json.JSONException) {
            throw IOException("La resposta de l'endoll $host no és JSON", e)
        }
    }
}

/**
 * La corba P-256 (NIST, SEC 2), amb coordenades afins i BigInteger: només per a l'entrada de TPAP, unes quantes
 * multiplicacions per sessió. No és de temps constant, que aquí (un mòbil que parla amb un endoll de casa) no cal.
 */
internal object P256 {
    val P = BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
    private val A = P - BigInteger.valueOf(3)
    private val B = BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16)
    val N = BigInteger("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", 16)
    val G = Punt(
        BigInteger("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296", 16),
        BigInteger("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5", 16),
    )

    /** Un punt de la corba; el punt a l'infinit és null. */
    data class Punt(val x: BigInteger, val y: BigInteger)

    private fun esDeLaCorba(x: BigInteger, y: BigInteger) =
        x.signum() >= 0 && x < P && y.signum() >= 0 && y < P && y.multiply(y).mod(P) == x.pow(3).add(A.multiply(x)).add(B).mod(P)

    fun neg(p: Punt?): Punt? = p?.let { Punt(it.x, P.subtract(it.y).mod(P)) }

    fun doble(p: Punt?): Punt? {
        if (p == null || p.y.signum() == 0) return null
        val l = p.x.multiply(p.x).multiply(BigInteger.valueOf(3)).add(A).multiply(p.y.shiftLeft(1).modInverse(P)).mod(P)
        val x = l.multiply(l).subtract(p.x.shiftLeft(1)).mod(P)
        return Punt(x, l.multiply(p.x.subtract(x)).subtract(p.y).mod(P))
    }

    fun suma(p: Punt?, q: Punt?): Punt? {
        if (p == null) return q
        if (q == null) return p
        if (p.x == q.x) return if (p.y.add(q.y).mod(P).signum() == 0) null else doble(p)
        val l = q.y.subtract(p.y).multiply(q.x.subtract(p.x).modInverse(P)).mod(P)
        val x = l.multiply(l).subtract(p.x).subtract(q.x).mod(P)
        return Punt(x, l.multiply(p.x.subtract(x)).subtract(p.y).mod(P))
    }

    fun mult(k: BigInteger, p: Punt?): Punt? {
        var r: Punt? = null
        var q = p
        val e = k.mod(N)
        for (i in 0 until e.bitLength()) {
            if (e.testBit(i)) r = suma(r, q)
            q = doble(q)
        }
        return r
    }

    /** Un punt en SEC1 (sense comprimir, 04‖x‖y, o comprimit, 02/03‖x); null si no és de la corba o és l'infinit. */
    fun llegeix(b: ByteArray): Punt? {
        if (b.size == 65 && b[0] == 4.toByte()) {
            val x = BigInteger(1, b.copyOfRange(1, 33))
            val y = BigInteger(1, b.copyOfRange(33, 65))
            return if (esDeLaCorba(x, y)) Punt(x, y) else null
        }
        if (b.size == 33 && (b[0] == 2.toByte() || b[0] == 3.toByte())) {
            val x = BigInteger(1, b.copyOfRange(1, 33))
            if (x >= P) return null
            // P ≡ 3 (mod 4): l'arrel quadrada és la potència (P + 1) / 4
            val y2 = x.pow(3).add(A.multiply(x)).add(B).mod(P)
            var y = y2.modPow(P.add(BigInteger.ONE).shiftRight(2), P)
            if (y.multiply(y).mod(P) != y2) return null
            if (y.testBit(0) != (b[0] == 3.toByte())) y = P.subtract(y).mod(P)
            return Punt(x, y)
        }
        return null
    }

    fun a32(n: BigInteger): ByteArray {
        val b = n.toByteArray()
        return when {
            b.size == 32 -> b
            b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
            else -> ByteArray(32 - b.size) + b
        }
    }

    /** Sense comprimir: 04‖x‖y. */
    fun bytes(p: Punt): ByteArray = byteArrayOf(4) + a32(p.x) + a32(p.y)
}

/** L'endoll parla TPAP d'una manera que l'app no sap (una altra contrasenya, una altra xifra, un certificat verificat). */
class TpapNoSuportat(que: String) : IOException("TPAP no suportat: $que")

/** L'endoll no diu com s'hi entra per TPAP: potser ja torna a parlar KLAP (s'ha activat la compatibilitat amb tercers). */
class NoParlaTpap : IOException("L'endoll no respon al discover de TPAP")

/** L'endoll s'ha bloquejat després de massa contrasenyes dolentes. */
class TapoBloquejat : IOException("L'endoll s'ha bloquejat per massa intents")

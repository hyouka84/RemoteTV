package com.remotetv

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.*
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.*
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import javax.net.ssl.*
import javax.security.auth.x500.X500Principal

/** Android TV Remote protocol v2: pairing on 6467, control on 6466. */
class Tv {
    private var pairing: SSLSocket? = null
    @Volatile private var remote: SSLSocket? = null
    // Counters of the focused text field; the TV ignores text sent with stale values.
    @Volatile private var ime = 0L
    @Volatile private var field = 0L
    private var hasIme = false
    private var hasField = false
    var serverPin = ""
    val connected get() = remote != null

    private fun open(ip: String, port: Int): SSLSocket {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!ks.containsAlias("remotetv")) KeyPairGenerator.getInstance("RSA", "AndroidKeyStore").apply {
            initialize(KeyGenParameterSpec.Builder("remotetv", KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(2048).setCertificateSubject(X500Principal("CN=Remote TV"))
                .setDigests("NONE", "SHA-256", "SHA-384", "SHA-512")
                .setSignaturePaddings("PKCS1", "PSS").setEncryptionPaddings("NoPadding", "PKCS1Padding").build())
            generateKeyPair()
        }
        val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, null) }
        // The TV's certificate is self-signed; it is pinned after pairing.
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<X509Certificate>, a: String) {}
            override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {}
            override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
        }
        val ctx = SSLContext.getInstance("TLS").apply { init(km.keyManagers, arrayOf<TrustManager>(trust), null) }
        return (ctx.socketFactory.createSocket() as SSLSocket).apply {
            connect(InetSocketAddress(ip, port), 4000)
            soTimeout = 16000
            startHandshake()
        }
    }
    private fun pin(s: SSLSocket) =
        BigInteger(1, MessageDigest.getInstance("SHA-256").digest(s.session.peerCertificates[0].encoded)).toString(16)

    // Minimal protobuf
    private fun bytes(block: ByteArrayOutputStream.() -> Unit) = ByteArrayOutputStream().apply(block).toByteArray()
    private fun ByteArrayOutputStream.varint(value: Long) {
        var v = value
        while (v and 127L.inv() != 0L) { write((v and 127).toInt() or 128); v = v ushr 7 }
        write(v.toInt())
    }
    private fun num(f: Int, v: Long) = bytes { varint((f shl 3).toLong()); varint(v) }
    private fun msg(f: Int, vararg parts: ByteArray): ByteArray {
        val body = bytes { parts.forEach { write(it) } }
        return bytes { varint(((f shl 3) or 2).toLong()); varint(body.size.toLong()); write(body) }
    }
    private fun str(f: Int, s: String) = msg(f, s.toByteArray())
    private fun readVarint(i: InputStream): Long {
        var v = 0L
        for (shift in 0 until 64 step 7) {
            val b = i.read()
            if (b < 0) throw EOFException()
            v = v or ((b and 127).toLong() shl shift)
            if (b < 128) return v
        }
        throw IOException("bad varint")
    }
    private fun parse(data: ByteArray): Map<Int, Any> {
        val m = HashMap<Int, Any>()
        val i = ByteArrayInputStream(data)
        while (i.available() > 0) {
            val tag = readVarint(i).toInt()
            when (tag and 7) {
                0 -> m[tag ushr 3] = readVarint(i)
                2 -> {
                    val n = readVarint(i)
                    if (n > i.available()) throw IOException("bad length")
                    m[tag ushr 3] = ByteArray(n.toInt()).also { i.read(it, 0, it.size) }
                }
                else -> throw IOException("unsupported field")
            }
        }
        return m
    }
    private fun sub(m: Map<Int, Any>, f: Int): Map<Int, Any> = (m[f] as? ByteArray)?.let { parse(it) } ?: emptyMap()
    private fun read(s: SSLSocket): Map<Int, Any> {
        val n = readVarint(s.inputStream)
        if (n > 1 shl 20) throw IOException("frame too large")
        return parse(ByteArray(n.toInt()).also { DataInputStream(s.inputStream).readFully(it) })
    }
    @Synchronized private fun write(s: SSLSocket, vararg parts: ByteArray) {
        val body = bytes { parts.forEach { write(it) } }
        s.outputStream.write(bytes { varint(body.size.toLong()); write(body) })
        s.outputStream.flush()
    }

    private fun exchange(message: ByteArray, reply: Int) {
        val s = pairing ?: throw IOException("not pairing")
        write(s, num(1, 2), num(2, 200), message)
        val r = read(s)
        if (r[2] != 200L || reply !in r) throw IOException("pairing refused")
    }
    fun startPairing(ip: String) {
        close()
        pairing = open(ip, 6467)
        exchange(msg(10, str(1, "atvremote"), str(2, "Remote TV")), 11)
        val hex6 = num(1, 3) + num(2, 6)
        exchange(msg(20, msg(1, hex6), num(3, 1)), 20)
        exchange(msg(30, msg(1, hex6), num(2, 1)), 31)
    }
    private fun MessageDigest.key(c: Certificate) {
        val k = c.publicKey as RSAPublicKey
        for (n in listOf(k.modulus, k.publicExponent)) {
            val b = n.toByteArray()
            val skip = if (b[0].toInt() == 0) 1 else 0
            update(b, skip, b.size - skip)
        }
    }
    fun finishPairing(code: String) {
        val s = pairing
        if (s == null || !code.matches(Regex("[0-9a-fA-F]{6}"))) throw IOException("bad code")
        val d = MessageDigest.getInstance("SHA-256")
        d.key(s.session.localCertificates[0])
        d.key(s.session.peerCertificates[0])
        for (i in 2 until 6 step 2) d.update(code.substring(i, i + 2).toInt(16).toByte())
        val secret = d.digest()
        if ((secret[0].toInt() and 255) != code.substring(0, 2).toInt(16)) throw IOException("wrong code")
        exchange(msg(40, msg(1, secret)), 41)
        serverPin = pin(s)
        s.close()
        pairing = null
    }

    /** Blocks until the connection ends. */
    fun run(ip: String, expectedPin: String, ready: () -> Unit) {
        close()
        val s = open(ip, 6466)
        remote = s
        ime = 0; field = 0; hasIme = false; hasField = false
        try {
            if (pin(s) != expectedPin) throw IOException("unknown TV")
            while (true) {
                val m = read(s)
                when {
                    1 in m -> write(s, msg(1, num(1, 622), msg(2, num(3, 1), str(4, "1"), str(5, "com.remotetv"), str(6, "1.0"))))
                    2 in m -> { write(s, msg(2, num(1, 622))); ready() }
                    8 in m -> write(s, msg(9, num(1, parse(m[8] as ByteArray)[1] as Long? ?: 0L)))
                    // Protobuf omits zero values, so a missing counter means 0.
                    20 in m -> parse(m[20] as ByteArray).let {
                        ime = sub(it, 1)[1] as Long? ?: 0L
                        field = sub(it, 2)[1] as Long? ?: 0L
                        hasIme = ime != 0L; hasField = field != 0L
                    }
                    22 in m -> parse(m[22] as ByteArray).let {
                        if (2 in it) { field = sub(it, 2)[1] as Long? ?: 0L; hasField = true }
                    }
                    21 in m -> parse(m[21] as ByteArray).let {
                        if (!hasIme) ime = it[1] as Long? ?: 0L
                        if (!hasField) field = it[2] as Long? ?: 0L
                    }
                }
            }
        } finally {
            s.close()
            if (remote === s) remote = null
        }
    }
    fun key(code: Int) { remote?.let { write(it, msg(10, num(1, code.toLong()), num(2, 3))) } }
    fun text(t: String) {
        val s = remote ?: throw IOException("not connected")
        if (t.isEmpty()) return
        // Cursor goes after the inserted text (UTF-16 units, as Android counts them).
        val end = num(1, t.length.toLong()) + num(2, t.length.toLong())
        write(s, msg(21, num(1, ime), num(2, field), msg(3, num(1, 1), msg(2, end, str(3, t)))))
    }
    fun close() {
        try { pairing?.close(); remote?.close() } catch (e: IOException) {}
        pairing = null
        remote = null
    }
}

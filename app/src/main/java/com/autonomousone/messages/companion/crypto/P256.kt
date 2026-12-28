package com.autonomousone.messages.companion.crypto

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.X509EncodedKeySpec

/** P-256 public key handling. Off-curve and other-curve keys are refused here, whatever the provider does. */
internal object P256 {
    private val curve: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
    }

    fun fromSpki(der: ByteArray): PublicKey {
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der)) as ECPublicKey
        require(key.params.order == curve.order && key.params.curve == curve.curve) { "not P-256" }
        requireOnCurve(key.w)
        return key
    }

    /** Uncompressed point, `04 || X || Y`. */
    fun fromPoint(raw: ByteArray): PublicKey {
        require(raw.size == 65 && raw[0] == 4.toByte()) { "not an uncompressed point" }
        val point = ECPoint(BigInteger(1, raw.copyOfRange(1, 33)), BigInteger(1, raw.copyOfRange(33, 65)))
        requireOnCurve(point)
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, curve))
    }

    fun point(key: PublicKey): ByteArray {
        val w = (key as ECPublicKey).w
        return byteArrayOf(4) + fixed(w.affineX) + fixed(w.affineY)
    }

    /** A field element or scalar as exactly 32 bytes. */
    fun fixed(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return if (bytes.size >= 32) bytes.copyOfRange(bytes.size - 32, bytes.size)
        else ByteArray(32 - bytes.size) + bytes
    }

    /** ECDSA/SHA-256 over [data] with a DER signature, the form Android signs in. */
    fun verify(key: PublicKey, data: ByteArray, derSignature: ByteArray): Boolean =
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(key)
            update(data)
            verify(derSignature)
        }

    private fun requireOnCurve(point: ECPoint) {
        val p = (curve.curve.field as ECFieldFp).p
        val x = point.affineX
        val y = point.affineY
        require(point != ECPoint.POINT_INFINITY && x < p && y < p) { "point out of range" }
        val right = x.multiply(x).add(curve.curve.a).multiply(x).add(curve.curve.b).mod(p)
        require(y.multiply(y).mod(p) == right) { "point not on curve" }
    }
}

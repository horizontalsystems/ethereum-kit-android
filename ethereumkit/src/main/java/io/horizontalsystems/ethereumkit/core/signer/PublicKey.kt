package io.horizontalsystems.ethereumkit.core.signer

import io.horizontalsystems.ethereumkit.crypto.CryptoUtils
import io.horizontalsystems.ethereumkit.models.Address

/**
 * A point on secp256k1, read from a serialized public key.
 */
internal class PublicKey(data: ByteArray) {
    val compressed: ByteArray
    val address: Address

    init {
        // Only the two serializations of ISigner are read: the curve would also decode the point
        // at infinity and the hybrid form.
        val isCompressed = data.size == 33 && (data[0] == 0x02.toByte() || data[0] == 0x03.toByte())
        val isUncompressed = data.size == 65 && data[0] == 0x04.toByte()

        if (!isCompressed && !isUncompressed) {
            throw ExternalSigner.SignError.InvalidPublicKey()
        }

        val point = try {
            CryptoUtils.CURVE.curve.decodePoint(data).normalize()
        } catch (error: RuntimeException) {
            // A coordinate that is not below the field prime, or a point that is not on the curve.
            throw ExternalSigner.SignError.InvalidPublicKey()
        }

        if (point.isInfinity || !point.isValid) {
            throw ExternalSigner.SignError.InvalidPublicKey()
        }

        compressed = point.getEncoded(true)
        address = Address(CryptoUtils.sha3(point.getEncoded(false).copyOfRange(1, 65)).copyOfRange(12, 32))
    }
}

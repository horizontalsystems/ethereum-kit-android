package io.horizontalsystems.ethereumkit.core.signer

import io.horizontalsystems.ethereumkit.crypto.CryptoUtils
import io.horizontalsystems.ethereumkit.crypto.EIP712Encoder
import io.horizontalsystems.ethereumkit.crypto.TypedData
import java.math.BigInteger

class EthSigner(
    privateKey: BigInteger,
    @Suppress("UNUSED_PARAMETER") cryptoUtils: CryptoUtils,
    private val eip712Encoder: EIP712Encoder
) {
    private val signer = PrivateKeySigner(privateKey)

    fun signByteArray(message: ByteArray): ByteArray {
        return signer.signSync(digest(message))
    }

    fun signByteArrayLegacy(message: ByteArray): ByteArray {
        return signer.signSync(digest(message, isLegacy = true))
    }

    fun signTypedData(rawJsonMessage: String): ByteArray {
        return signer.signSync(digest(rawJsonMessage, eip712Encoder))
    }

    fun parseTypedData(rawJsonMessage: String): TypedData? {
        return eip712Encoder.parseTypedData(rawJsonMessage)
    }

    /**
     * Digests of messages and typed data, as they are given to a signer.
     */
    companion object {
        internal fun digest(message: ByteArray, isLegacy: Boolean = false): ByteArray {
            if (!isLegacy) {
                val prefix = "\u0019Ethereum Signed Message:\n" + message.size
                return CryptoUtils.sha3(prefix.toByteArray() + message)
            }

            // A legacy message is signed as it is, in place of a hash.
            if (message.size != 32) {
                throw Signer.SignError.InvalidMessageLength()
            }

            // A copy: the caller may change its array while the signer works
            return message.copyOf()
        }

        internal fun digest(eip712TypedData: String, eip712Encoder: EIP712Encoder = EIP712Encoder()): ByteArray {
            return eip712Encoder.encodeTypedDataHash(eip712TypedData)
        }
    }
}

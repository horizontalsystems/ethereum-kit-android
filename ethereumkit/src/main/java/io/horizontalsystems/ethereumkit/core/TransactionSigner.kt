package io.horizontalsystems.ethereumkit.core

import io.horizontalsystems.ethereumkit.core.signer.ExternalSigner
import io.horizontalsystems.ethereumkit.core.signer.PrivateKeySigner
import io.horizontalsystems.ethereumkit.core.signer.Signer
import io.horizontalsystems.ethereumkit.crypto.CryptoUtils
import io.horizontalsystems.ethereumkit.models.GasPrice
import io.horizontalsystems.ethereumkit.models.RawTransaction
import io.horizontalsystems.ethereumkit.models.Signature
import io.horizontalsystems.ethereumkit.spv.rlp.RLP
import java.math.BigInteger

class TransactionSigner internal constructor(
        private val chainId: Int
) {
    private var signer: PrivateKeySigner? = null

    constructor(privateKey: BigInteger, chainId: Int) : this(chainId) {
        signer = PrivateKeySigner(privateKey)
    }

    fun signature(rawTransaction: RawTransaction): Signature {
        val signer = checkNotNull(signer) { "No private key" }

        return signature(rawTransaction, signer.signSync(digest(rawTransaction)))
    }

    /**
     * The hash that is signed for the transaction.
     */
    internal fun digest(rawTransaction: RawTransaction): ByteArray {
        validate(rawTransaction)

        return when (val gasPrice = rawTransaction.gasPrice) {
            is GasPrice.Eip1559 -> digestEip1559(rawTransaction, gasPrice.maxFeePerGas, gasPrice.maxPriorityFeePerGas)
            is GasPrice.Legacy -> digestEip155(rawTransaction, gasPrice.legacyGasPrice)
        }
    }

    /**
     * The signature of the transaction from the 65 bytes a signer returned for its digest.
     */
    internal fun signature(rawTransaction: RawTransaction, signatureData: ByteArray): Signature {
        if (signatureData.size != 65) {
            throw ExternalSigner.SignError.InvalidSignatureLength()
        }

        return when (rawTransaction.gasPrice) {
            is GasPrice.Eip1559 -> signatureEip1559(signatureData)
            is GasPrice.Legacy -> signatureLegacy(signatureData)
        }
    }

    private fun validate(rawTransaction: RawTransaction) {
        val gasPrice = rawTransaction.gasPrice
        val isGasPriceValid = when (gasPrice) {
            is GasPrice.Eip1559 -> gasPrice.maxFeePerGas >= 0 && gasPrice.maxPriorityFeePerGas >= 0
            is GasPrice.Legacy -> gasPrice.legacyGasPrice >= 0
        }

        if (chainId < 0 || rawTransaction.nonce < 0 || rawTransaction.gasLimit < 0 || rawTransaction.value.signum() < 0 || !isGasPriceValid) {
            throw Signer.SignError.InvalidRawTransaction()
        }
    }

    private fun signatureLegacy(signatureData: ByteArray): Signature {
        return Signature(
                v = legacyV(signatureData[64].toInt()),
                r = signatureData.copyOfRange(0, 32),
                s = signatureData.copyOfRange(32, 64)
        )
    }

    private fun legacyV(recoveryId: Int): Int {
        if (chainId == 0) {
            return recoveryId + 27
        }

        // EIP155
        return try {
            Math.addExact(Math.multiplyExact(chainId, 2), 35 + recoveryId)
        } catch (error: ArithmeticException) {
            throw Signer.SignError.InvalidRawTransaction()
        }
    }

    private fun signatureEip1559(signatureData: ByteArray): Signature {
        return Signature(
                v = signatureData[64].toInt(),
                r = signatureData.copyOfRange(0, 32),
                s = signatureData.copyOfRange(32, 64)
        )
    }

    private fun digestEip155(rawTransaction: RawTransaction, legacyGasPrice: Long): ByteArray {
        var elements = arrayOf(
                RLP.encodeLong(rawTransaction.nonce),
                RLP.encodeLong(legacyGasPrice),
                RLP.encodeLong(rawTransaction.gasLimit),
                RLP.encodeElement(rawTransaction.to.raw),
                RLP.encodeBigInteger(rawTransaction.value),
                RLP.encodeElement(rawTransaction.data)
        )

        // Without a chain id the transaction is signed as before EIP155, which is what v of 27 or 28 says.
        if (chainId != 0) {
            elements += arrayOf(
                    RLP.encodeInt(chainId),
                    RLP.encodeElement(ByteArray(0)),
                    RLP.encodeElement(ByteArray(0))
            )
        }

        return CryptoUtils.sha3(RLP.encodeList(*elements))
    }

    private fun digestEip1559(rawTransaction: RawTransaction, maxFeePerGas: Long, maxPriorityFeePerGas: Long): ByteArray {
        val encodedTransaction = RLP.encodeList(
                RLP.encodeInt(chainId),
                RLP.encodeLong(rawTransaction.nonce),
                RLP.encodeLong(maxPriorityFeePerGas),
                RLP.encodeLong(maxFeePerGas),
                RLP.encodeLong(rawTransaction.gasLimit),
                RLP.encodeElement(rawTransaction.to.raw),
                RLP.encodeBigInteger(rawTransaction.value),
                RLP.encodeElement(rawTransaction.data),
                RLP.encode(arrayOf<Any>())
        )

        return CryptoUtils.sha3("0x02".hexStringToByteArray() + encodedTransaction)
    }

}

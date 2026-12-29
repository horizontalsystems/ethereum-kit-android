package io.horizontalsystems.ethereumkit.core.signer

import io.horizontalsystems.ethereumkit.core.TransactionBuilder
import io.horizontalsystems.ethereumkit.core.TransactionSigner
import io.horizontalsystems.ethereumkit.crypto.CryptoUtils
import io.horizontalsystems.ethereumkit.crypto.EIP712Encoder
import io.horizontalsystems.ethereumkit.crypto.TypedData
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.Chain
import io.horizontalsystems.ethereumkit.models.GasPrice
import io.horizontalsystems.ethereumkit.models.RawTransaction
import io.horizontalsystems.ethereumkit.models.Signature
import kotlinx.coroutines.ensureActive
import java.math.BigInteger
import kotlin.coroutines.coroutineContext

/**
 * Signs transactions, messages and typed data through an injected [ISigner].
 * Hashing and encoding stay in the kit; the signer receives only the final digest.
 */
class ExternalSigner internal constructor(
    private val chainId: Int,
    private val signer: ISigner
) {
    private val publicKey: ByteArray
    private val transactionSigner = TransactionSigner(chainId)

    val address: Address

    init {
        val publicKey = PublicKey(signer.publicKey)

        this.publicKey = publicKey.compressed
        address = publicKey.address
    }

    /**
     * Throws [SignError.InvalidPublicKey] when the public key of the signer is not a point on the curve.
     */
    constructor(chain: Chain, signer: ISigner) : this(chain.id, signer)

    suspend fun signature(rawTransaction: RawTransaction): Signature {
        val digest = transactionSigner.digest(rawTransaction)
        return transactionSigner.signature(rawTransaction, sign(digest))
    }

    suspend fun signedTransaction(
        address: Address,
        value: BigInteger,
        transactionInput: ByteArray = ByteArray(0),
        gasPrice: GasPrice,
        gasLimit: Long,
        nonce: Long
    ): ByteArray {
        // Copies: the bytes that are hashed must be the bytes that are encoded, also when the
        // caller changes its arrays while the signer works
        val rawTransaction = RawTransaction(
            gasPrice,
            gasLimit,
            Address(address.raw.copyOf()),
            value,
            nonce,
            transactionInput.copyOf()
        )
        val signature = signature(rawTransaction)
        return TransactionBuilder.encode(rawTransaction, signature, chainId)
    }

    /**
     * Signs a message with the "Ethereum Signed Message" prefix. A legacy message is a 32-byte
     * hash, which is signed as it is.
     */
    suspend fun signed(message: ByteArray, isLegacy: Boolean = false): ByteArray {
        return sign(EthSigner.digest(message, isLegacy))
    }

    /**
     * Signs EIP-712 typed data, given as the JSON of the request.
     */
    suspend fun sign(eip712TypedData: String): ByteArray {
        return sign(EthSigner.digest(eip712TypedData))
    }

    fun parseTypedData(rawJsonMessage: String): TypedData? {
        return EIP712Encoder().parseTypedData(rawJsonMessage)
    }

    // The signer is not trusted to return what was asked for: a signature of another key or
    // another digest is an error.
    private suspend fun sign(digest: ByteArray): ByteArray {
        // The signer gets its own copy, so the signature is checked against the digest the kit made
        val signature = signer.sign(digest.copyOf()).copyOf()

        // A signature that arrives after the caller was cancelled is not handed over.
        coroutineContext.ensureActive()

        if (signature.size != 65) {
            throw SignError.InvalidSignatureLength()
        }

        val recoveryId = signature[64].toInt() and 0xFF
        val s = BigInteger(1, signature.copyOfRange(32, 64))

        if (recoveryId > 1 || s > CryptoUtils.HALF_CURVE_ORDER) {
            throw SignError.InvalidSignature()
        }

        val recovered = CryptoUtils.ellipticPublicKey(signature, digest, compressed = true)

        if (recovered == null || !recovered.contentEquals(publicKey)) {
            throw SignError.InvalidSignature()
        }

        return signature
    }

    open class SignError : Exception() {
        class InvalidPublicKey : SignError()
        class InvalidSignatureLength : SignError()
        class InvalidSignature : SignError()
    }
}

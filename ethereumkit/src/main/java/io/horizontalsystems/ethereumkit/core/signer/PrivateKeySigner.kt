package io.horizontalsystems.ethereumkit.core.signer

import io.horizontalsystems.ethereumkit.crypto.CryptoUtils
import java.math.BigInteger

/**
 * Signs with a private key held in memory. Backs the private-key [Signer].
 */
internal class PrivateKeySigner(private val privateKey: BigInteger) : ISigner {

    override val publicKey: ByteArray
        get() = CryptoUtils.ecKeyFromPrivate(privateKey).publicKeyPoint.getEncoded(true)

    override suspend fun sign(digest: ByteArray): ByteArray = signSync(digest)

    fun signSync(digest: ByteArray): ByteArray = CryptoUtils.ellipticSign(digest, privateKey)
}

package io.horizontalsystems.ethereumkit.core.signer

/**
 * Signs digests for one secp256k1 key that the implementation holds; the kit never sees the key.
 */
interface ISigner {
    /** The public key that is signed for: compressed (33 bytes) or uncompressed (65 bytes). */
    val publicKey: ByteArray

    /**
     * Signs a 32-byte digest as it is, without hashing it again.
     * Returns 65 bytes: `r` (32), `s` (32, in the lower half of the curve order), recovery id (0 or 1).
     */
    suspend fun sign(digest: ByteArray): ByteArray
}

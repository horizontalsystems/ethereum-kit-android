package io.horizontalsystems.ethereumkit.core.signer

import io.horizontalsystems.ethereumkit.core.TransactionBuilder
import io.horizontalsystems.ethereumkit.core.TransactionSigner
import io.horizontalsystems.ethereumkit.core.hexStringToByteArray
import io.horizontalsystems.ethereumkit.core.toHexString
import io.horizontalsystems.ethereumkit.crypto.CryptoUtils
import io.horizontalsystems.ethereumkit.crypto.EIP712Encoder
import io.horizontalsystems.ethereumkit.crypto.InternalBouncyCastleProvider
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.Chain
import io.horizontalsystems.ethereumkit.models.GasPrice
import io.horizontalsystems.ethereumkit.models.RawTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger
import java.security.Security

/**
 * `Signer` with a private key is the reference: `ExternalSigner` over a signer holding the same
 * key has to return the same bytes.
 */
@Suppress("DEPRECATION")
class ExternalSignerTest {

    companion object {
        init {
            Security.addProvider(InternalBouncyCastleProvider.getInstance())
        }
    }

    private class KeySigner(val privateKey: BigInteger, val compressed: Boolean = true) : ISigner {
        override val publicKey: ByteArray
            get() = CryptoUtils.ecKeyFromPrivate(privateKey).publicKeyPoint.getEncoded(compressed)

        override suspend fun sign(digest: ByteArray): ByteArray = CryptoUtils.ellipticSign(digest, privateKey)
    }

    private class StubSigner(
        override val publicKey: ByteArray,
        private val handler: suspend (ByteArray) -> ByteArray
    ) : ISigner {
        val digests = mutableListOf<ByteArray>()

        override suspend fun sign(digest: ByteArray): ByteArray {
            digests.add(digest)
            return handler(digest)
        }
    }

    private class SignerFailure : Exception()

    private val privateKeys = listOf(
        "4646464646464646464646464646464646464646464646464646464646464646",
        "0000000000000000000000000000000000000000000000000000000000000001",
        "fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364140",
        "c85ef7d79691fe79573b1a7064c19c1a9819ebdbd1faaab1a8ec92344438aaf4",
    ).map { BigInteger(it, 16) }

    // Chain has no member with id 0, which signs as before EIP155.
    private val chainIds = listOf(Chain.Ethereum.id, Chain.BinanceSmartChain.id, 0)
    private val to = Address("0x3535353535353535353535353535353535353535")

    private val rawTransactions = listOf(
        RawTransaction(GasPrice.Legacy(20_000_000_000), 21000, to, BigInteger("1000000000000000000"), 9),
        RawTransaction(GasPrice.Legacy(1), 100_000, to, BigInteger.ZERO, 0, ByteArray(68) { 0xAB.toByte() }),
        RawTransaction(GasPrice.Eip1559(30_000_000_000, 1_500_000_000), 21000, to, BigInteger.valueOf(12345), 3),
        RawTransaction(GasPrice.Eip1559(1, 0), 500_000, to, BigInteger.ZERO, 1_000_000, ByteArray(200) { 0x01 }),
    )

    private val messages = listOf(
        ByteArray(0),
        "Hello, world!".toByteArray(),
        ByteArray(32) { 0x7F },
        ByteArray(1000) { 0xFF.toByte() },
    )

    private val typedData = """
        {
            "types": {
                "EIP712Domain": [
                    {"name": "name", "type": "string"}, {"name": "version", "type": "string"},
                    {"name": "chainId", "type": "uint256"}, {"name": "verifyingContract", "type": "address"}
                ],
                "Person": [{"name": "name", "type": "string"}, {"name": "wallet", "type": "address"}],
                "Mail": [{"name": "from", "type": "Person"}, {"name": "to", "type": "Person"}, {"name": "contents", "type": "string"}]
            },
            "primaryType": "Mail",
            "domain": {"name": "Ether Mail", "version": "1", "chainId": 1, "verifyingContract": "0xCcCCccccCCCCcCCCCCCcCcCccCcCCCcCcccccccC"},
            "message": {
                "from": {"name": "Cow", "wallet": "0xCD2a3d9F938E13CD947Ec05AbC7FE734Df8DD826"},
                "to": {"name": "Bob", "wallet": "0xbBbBBBBbbBBBbbbBbbBbbbbBBbBbbbbBbBbbBBbB"},
                "contents": "Hello, Bob!"
            }
        }
    """.trimIndent()

    private fun externalSigner(privateKey: BigInteger, chainId: Int = Chain.Ethereum.id) =
        ExternalSigner(chainId, KeySigner(privateKey))

    private fun referenceSigner(privateKey: BigInteger, chainId: Int): Signer {
        val chain = Chain.values().firstOrNull { it.id == chainId }
        if (chain != null) {
            return Signer.getInstance(privateKey, chain)
        }

        return Signer(
            TransactionBuilder(Signer.address(privateKey), chainId),
            TransactionSigner(privateKey, chainId),
            EthSigner(privateKey, CryptoUtils, EIP712Encoder())
        )
    }

    private fun publicKey(privateKey: BigInteger, compressed: Boolean) =
        CryptoUtils.ecKeyFromPrivate(privateKey).publicKeyPoint.getEncoded(compressed)

    private inline fun <reified T : Throwable> assertThrows(message: String = "", block: () -> Unit) {
        try {
            block()
        } catch (error: Throwable) {
            assertTrue("$message: $error", error is T)
            return
        }
        fail("No error $message")
    }

    @Test
    fun addressFromPublicKey() {
        // The EIP-155 example key and its address.
        val known = ExternalSigner(Chain.Ethereum, KeySigner(privateKeys[0]))
        assertEquals("0x9d8a62f656a8d1615c1294fd71e9cfb3e4855a4f", known.address.hex)

        for (privateKey in privateKeys) {
            val expected = Signer.address(privateKey)

            assertEquals(expected, Signer.address(publicKey(privateKey, true)))
            assertEquals(expected, Signer.address(publicKey(privateKey, false)))
            assertEquals(expected, ExternalSigner(Chain.Ethereum, KeySigner(privateKey, compressed = false)).address)
        }
    }

    @Test
    fun invalidPublicKeyThrows() {
        val compressed = publicKey(privateKeys[0], true)
        val uncompressed = publicKey(privateKeys[0], false)
        val offCurve = uncompressed.copyOf().also { it[64] = (it[64].toInt() xor 1).toByte() }

        val invalid = listOf(
            ByteArray(0),
            compressed.copyOfRange(0, 32),
            compressed.copyOfRange(1, 33),
            byteArrayOf(0x04) + compressed.copyOfRange(1, 33),
            byteArrayOf(0x02) + ByteArray(32) { 0xFF.toByte() },
            // No point of the curve has x = 5.
            byteArrayOf(0x02) + ByteArray(31) + byteArrayOf(5),
            offCurve,
            // The point at infinity and the hybrid form, which the curve would decode.
            byteArrayOf(0x00),
            byteArrayOf(if (uncompressed[64].toInt() and 1 == 1) 0x07 else 0x06) + uncompressed.copyOfRange(1, 65),
        )

        for (publicKey in invalid) {
            assertThrows<ExternalSigner.SignError.InvalidPublicKey>(publicKey.toHexString()) {
                Signer.address(publicKey)
            }
            assertThrows<ExternalSigner.SignError.InvalidPublicKey>(publicKey.toHexString()) {
                ExternalSigner(Chain.Ethereum, StubSigner(publicKey) { ByteArray(0) })
            }
        }
    }

    @Test
    fun eip155SpecificationExample() = runBlocking {
        val expected = "0xf86c098504a817c800825208943535353535353535353535353535353535353535880de0b6b3a76400008025a028ef61340bd939bc2195fe537567866003e1a15d3c71ff63e1590620aa636276a067cbe9d8997f761aecb703304b3800ccf555c9f3dc64214b297fb1966a3b6d83"

        val signed = externalSigner(privateKeys[0]).signedTransaction(
            address = to,
            value = BigInteger("1000000000000000000"),
            gasPrice = GasPrice.Legacy(20_000_000_000),
            gasLimit = 21000,
            nonce = 9
        )
        assertEquals(expected, signed.toHexString())

        val signedWithKey = Signer.getInstance(privateKeys[0], Chain.Ethereum).signedTransaction(
            address = to,
            value = BigInteger("1000000000000000000"),
            transactionInput = ByteArray(0),
            gasPrice = GasPrice.Legacy(20_000_000_000),
            gasLimit = 21000,
            nonce = 9
        )
        assertEquals(expected, signedWithKey.toHexString())
    }

    @Test
    fun transactionSignaturesMatchSigner() = runBlocking {
        for (privateKey in privateKeys) {
            for (chainId in chainIds) {
                val reference = referenceSigner(privateKey, chainId)
                val signer = externalSigner(privateKey, chainId)

                for (rawTransaction in rawTransactions) {
                    val expected = reference.signature(rawTransaction)
                    val actual = signer.signature(rawTransaction)

                    assertEquals(expected.v, actual.v)
                    assertArrayEquals(expected.r, actual.r)
                    assertArrayEquals(expected.s, actual.s)

                    val expectedEncoded = reference.signedTransaction(rawTransaction.to, rawTransaction.value, rawTransaction.data, rawTransaction.gasPrice, rawTransaction.gasLimit, rawTransaction.nonce)
                    val actualEncoded = signer.signedTransaction(rawTransaction.to, rawTransaction.value, rawTransaction.data, rawTransaction.gasPrice, rawTransaction.gasLimit, rawTransaction.nonce)

                    assertArrayEquals(expectedEncoded, actualEncoded)
                }
            }
        }
    }

    /**
     * The signed bytes are the transaction as it is encoded without a signature: for EIP-1559,
     * and for a legacy transaction with no chain id.
     */
    @Test
    fun transactionDigestIsHashOfUnsignedTransaction() = runBlocking {
        val key = KeySigner(privateKeys[0])

        for (chainId in chainIds) {
            for (rawTransaction in rawTransactions) {
                if (rawTransaction.gasPrice is GasPrice.Legacy && chainId != 0) continue

                val stub = StubSigner(key.publicKey) { key.sign(it) }
                val signature = ExternalSigner(chainId, stub).signature(rawTransaction)
                val expectedDigest = CryptoUtils.sha3(TransactionBuilder.encode(rawTransaction, null, chainId))

                assertEquals(listOf(expectedDigest.toHexString()), stub.digests.map { it.toHexString() })

                val expected = CryptoUtils.ellipticSign(expectedDigest, key.privateKey)
                assertArrayEquals(expected.copyOfRange(0, 32), signature.r)
                assertArrayEquals(expected.copyOfRange(32, 64), signature.s)
                assertEquals(expected[64] + if (rawTransaction.gasPrice is GasPrice.Legacy) 27 else 0, signature.v)
            }
        }
    }

    @Test
    fun messageSignaturesMatchSigner() = runBlocking {
        for (privateKey in privateKeys) {
            val reference = Signer.getInstance(privateKey, Chain.Ethereum)
            val signer = externalSigner(privateKey)

            for (message in messages) {
                val expected = reference.signByteArray(message)
                val prefixed = "\u0019Ethereum Signed Message:\n${message.size}".toByteArray() + message

                assertArrayEquals(expected, signer.signed(message))
                assertArrayEquals(expected, CryptoUtils.ellipticSign(CryptoUtils.sha3(prefixed), privateKey))
            }

            val hash = ByteArray(32) { 0x7F }
            val expectedLegacy = reference.signByteArrayLegacy(hash)

            assertArrayEquals(expectedLegacy, signer.signed(hash, isLegacy = true))
            assertArrayEquals(expectedLegacy, CryptoUtils.ellipticSign(hash, privateKey))

            assertThrows<Signer.SignError.InvalidMessageLength> { signer.signed(ByteArray(5) { 1 }, isLegacy = true) }
            assertThrows<Signer.SignError.InvalidMessageLength> { reference.signByteArrayLegacy(ByteArray(5) { 1 }) }
        }
    }

    @Test
    fun typedDataSignaturesMatchSigner() = runBlocking {
        for (privateKey in privateKeys) {
            val expected = Signer.getInstance(privateKey, Chain.Ethereum).signTypedData(typedData)
            val actual = externalSigner(privateKey).sign(eip712TypedData = typedData)

            assertArrayEquals(expected, actual)
        }
    }

    /**
     * The EIP-712 specification example: the "Mail" message signed with the key keccak256("cow").
     */
    @Test
    fun typedDataSpecificationExample() = runBlocking {
        val expected = "0x4355c47d63924e8a72e509b65029052eb6c299d53a04e167c5775fd466751c9d07299936d304c153f6443dfa05f40ff007d72911b6f72307f996231605b9156201"
        val signer = externalSigner(privateKeys[3])

        assertEquals("0xcd2a3d9f938e13cd947ec05abc7fe734df8dd826", signer.address.hex)
        assertEquals(expected, signer.sign(eip712TypedData = typedData).toHexString())
        assertEquals(expected, Signer.getInstance(privateKeys[3], Chain.Ethereum).signTypedData(typedData).toHexString())
        assertNotNull(signer.parseTypedData(typedData))
    }

    @Test
    fun onlyDigestReachesSigner() = runBlocking {
        val key = KeySigner(privateKeys[0])
        val stub = StubSigner(key.publicKey) { key.sign(it) }
        val signer = ExternalSigner(Chain.Ethereum, stub)

        signer.signature(rawTransactions[0])
        signer.signed(messages[1])
        signer.sign(eip712TypedData = typedData)

        assertEquals(
            listOf(
                // The signing hash of the EIP-155 specification example.
                "0xdaf5a779ae972f972197303d7b574746c7ef83eadac0f2791ad23db92e4c8e53",
                CryptoUtils.sha3("\u0019Ethereum Signed Message:\n13Hello, world!".toByteArray()).toHexString(),
                "0xbe609aee343fb3c4b28e1df9e632fca64fcfaede20f02e86244efddf30957bd2",
            ),
            stub.digests.map { it.toHexString() }
        )
    }

    @Test
    fun signerThatRewritesTheDigestIsRefused() = runBlocking {
        val key = KeySigner(privateKeys[0])
        val other = CryptoUtils.sha3("another message".toByteArray())
        // Signs other bytes and writes them over the array it was given
        val stub = StubSigner(key.publicKey) { digest ->
            other.copyInto(digest)
            key.sign(other)
        }
        val signer = ExternalSigner(Chain.Ethereum, stub)
        val hash = CryptoUtils.sha3("message".toByteArray())
        val hashBefore = hash.copyOf()

        assertThrows<ExternalSigner.SignError.InvalidSignature> { signer.signature(rawTransactions[0]) }
        assertThrows<ExternalSigner.SignError.InvalidSignature> { signer.signed(messages[1]) }
        assertThrows<ExternalSigner.SignError.InvalidSignature> { signer.signed(hash, isLegacy = true) }
        assertThrows<ExternalSigner.SignError.InvalidSignature> { signer.sign(eip712TypedData = typedData) }

        assertArrayEquals(hashBefore, hash)
    }

    @Test
    fun callerThatChangesItsArraysWhileSigningGetsWhatItAskedFor() = runBlocking {
        val key = KeySigner(privateKeys[0])
        val reference = ExternalSigner(Chain.Ethereum, key)
        // Signs, then lets the caller change its arrays before the signature is handed back
        fun signer(change: () -> Unit) = ExternalSigner(Chain.Ethereum, StubSigner(key.publicKey) { digest ->
            key.sign(digest).also { change() }
        })

        val hash = CryptoUtils.sha3("message".toByteArray())
        assertArrayEquals(
            reference.signed(hash.copyOf(), isLegacy = true),
            signer { hash.fill(0) }.signed(hash, isLegacy = true)
        )

        val recipient = Address(to.raw.copyOf())
        val input = byteArrayOf(1, 2, 3, 4)
        val expected = reference.signedTransaction(to, BigInteger.ONE, byteArrayOf(1, 2, 3, 4), GasPrice.Legacy(1), 21000, 0)
        val changing = signer {
            recipient.raw.fill(0)
            input.fill(0)
        }
        assertArrayEquals(expected, changing.signedTransaction(recipient, BigInteger.ONE, input, GasPrice.Legacy(1), 21000, 0))
    }

    @Test
    fun signerErrorIsRethrown() = runBlocking {
        val publicKey = KeySigner(privateKeys[0]).publicKey
        val failure = SignerFailure()
        val signer = ExternalSigner(Chain.Ethereum, StubSigner(publicKey) { throw failure })

        val calls = listOf<suspend () -> Unit>(
            { signer.signature(rawTransactions[0]) },
            { signer.signedTransaction(to, BigInteger.ONE, gasPrice = GasPrice.Legacy(1), gasLimit = 21000, nonce = 0) },
            { signer.signed(messages[1]) },
            { signer.sign(eip712TypedData = typedData) },
        )

        for (call in calls) {
            try {
                call()
                fail("No error")
            } catch (error: SignerFailure) {
                assertTrue(error === failure)
            }
        }

        val cancellation = CancellationException("cancelled by the signer")
        val cancelling = ExternalSigner(Chain.Ethereum, StubSigner(publicKey) { throw cancellation })

        try {
            cancelling.signature(rawTransactions[0])
            fail("No error")
        } catch (error: CancellationException) {
            assertTrue(error === cancellation)
        }
    }

    /**
     * A signer that does not notice the cancellation of its caller still returns a signature,
     * which must not be handed over.
     */
    @Test
    fun cancelledCallerGetsNoSignature() = runBlocking {
        val key = KeySigner(privateKeys[0])
        val stub = StubSigner(key.publicKey) { digest ->
            currentCoroutineContext().cancel()
            key.sign(digest)
        }
        val signer = ExternalSigner(Chain.Ethereum, stub)

        val calls = listOf<suspend () -> Any>(
            { signer.signature(rawTransactions[0]) },
            { signer.signedTransaction(to, BigInteger.ONE, gasPrice = GasPrice.Legacy(1), gasLimit = 21000, nonce = 0) },
            { signer.signed(messages[1]) },
            { signer.sign(eip712TypedData = typedData) },
        )

        for (call in calls) {
            // The stub cancels the job itself, so that the job ends cancelled says nothing: what
            // counts is that the call does not return with the signature
            var returned = false
            val deferred = supervisorScope {
                async {
                    call()
                    returned = true
                }.also { it.join() }
            }

            assertTrue(deferred.isCancelled)
            assertTrue(!returned)
        }

        assertEquals(calls.size, stub.digests.size)
    }

    @Test
    fun wrongLengthSignatureThrows() = runBlocking {
        val key = KeySigner(privateKeys[0])

        for (count in listOf(0, 1, 64, 66, 130)) {
            val stub = StubSigner(key.publicKey) { digest ->
                val signature = key.sign(digest)
                (signature + signature).copyOfRange(0, count)
            }
            val signer = ExternalSigner(Chain.Ethereum, stub)

            assertThrows<ExternalSigner.SignError.InvalidSignatureLength>("$count") { signer.signature(rawTransactions[0]) }
            assertThrows<ExternalSigner.SignError.InvalidSignatureLength>("$count") { signer.signature(rawTransactions[2]) }
            assertThrows<ExternalSigner.SignError.InvalidSignatureLength>("$count") {
                signer.signedTransaction(to, BigInteger.ONE, gasPrice = GasPrice.Legacy(1), gasLimit = 21000, nonce = 0)
            }
            assertThrows<ExternalSigner.SignError.InvalidSignatureLength>("$count") { signer.signed(messages[1]) }
            assertThrows<ExternalSigner.SignError.InvalidSignatureLength>("$count") { signer.sign(eip712TypedData = typedData) }
        }
    }

    @Test
    fun wrongSignatureThrows() = runBlocking {
        val key = KeySigner(privateKeys[0])
        val curveOrder = CryptoUtils.CURVE.n

        fun flipped(signature: ByteArray, recoveryId: Int) = signature.copyOf().also { it[64] = recoveryId.toByte() }

        val handlers = listOf<suspend (ByteArray) -> ByteArray>(
            // Another key.
            { CryptoUtils.ellipticSign(it, privateKeys[1]) },
            // Another digest.
            { CryptoUtils.ellipticSign(ByteArray(32) { 9 }, key.privateKey) },
            // The other recovery id.
            { key.sign(it).let { signature -> flipped(signature, signature[64].toInt() xor 1) } },
            // A recovery id out of range, as Ethereum's 27 or 28.
            { key.sign(it).let { signature -> flipped(signature, signature[64] + 27) } },
            { key.sign(it).let { signature -> flipped(signature, signature[64] + 2) } },
            { key.sign(it).let { signature -> flipped(signature, 0xFF) } },
            // The same signature with s in the upper half of the curve order.
            { digest ->
                val signature = key.sign(digest)
                val s = curveOrder - BigInteger(1, signature.copyOfRange(32, 64))
                val sBytes = s.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it }
                signature.copyOfRange(0, 32) + sBytes + byteArrayOf((signature[64].toInt() xor 1).toByte())
            },
            { ByteArray(65) },
            { ByteArray(64) { 0xFF.toByte() } + byteArrayOf(0) },
            // r of zero with a valid s.
            { ByteArray(32) + key.sign(it).copyOfRange(32, 65) },
        )

        handlers.forEachIndexed { index, handler ->
            val stub = StubSigner(key.publicKey, handler)
            val signer = ExternalSigner(Chain.Ethereum, stub)

            assertThrows<ExternalSigner.SignError.InvalidSignature>("$index") { signer.signature(rawTransactions[0]) }
            assertThrows<ExternalSigner.SignError.InvalidSignature>("$index") { signer.signature(rawTransactions[2]) }
            assertThrows<ExternalSigner.SignError.InvalidSignature>("$index") {
                signer.signedTransaction(to, BigInteger.ONE, gasPrice = GasPrice.Legacy(1), gasLimit = 21000, nonce = 0)
            }
            assertThrows<ExternalSigner.SignError.InvalidSignature>("$index") { signer.signed(messages[1]) }
            assertThrows<ExternalSigner.SignError.InvalidSignature>("$index") { signer.sign(eip712TypedData = typedData) }
            assertEquals(5, stub.digests.size)
        }
    }

    @Test
    fun invalidTransactionDoesNotReachSigner() = runBlocking {
        val key = KeySigner(privateKeys[0])
        val stub = StubSigner(key.publicKey) { key.sign(it) }
        val signer = ExternalSigner(Chain.Ethereum, stub)
        val reference = Signer.getInstance(key.privateKey, Chain.Ethereum)
        val one = BigInteger.ONE

        val invalid = listOf(
            RawTransaction(GasPrice.Legacy(1), 21000, to, one, -1),
            RawTransaction(GasPrice.Legacy(1), -1, to, one, 0),
            RawTransaction(GasPrice.Legacy(-1), 21000, to, one, 0),
            RawTransaction(GasPrice.Eip1559(-1, 1), 21000, to, one, 0),
            RawTransaction(GasPrice.Eip1559(1, -1), 21000, to, one, 0),
            RawTransaction(GasPrice.Legacy(1), 21000, to, one.negate(), 0),
        )

        for (rawTransaction in invalid) {
            assertThrows<Signer.SignError.InvalidRawTransaction>("$rawTransaction") { signer.signature(rawTransaction) }
            assertThrows<Signer.SignError.InvalidRawTransaction>("$rawTransaction") { reference.signature(rawTransaction) }
        }

        assertThrows<Signer.SignError.InvalidRawTransaction> {
            signer.signedTransaction(to, one, gasPrice = GasPrice.Legacy(1), gasLimit = 21000, nonce = -1)
        }
        assertThrows<Signer.SignError.InvalidRawTransaction> { ExternalSigner(-1, stub).signature(rawTransactions[0]) }
        // 35 + 2 * chain id does not fit the v of a legacy signature.
        assertThrows<Signer.SignError.InvalidRawTransaction> { ExternalSigner(Int.MAX_VALUE, stub).signature(rawTransactions[0]) }
        assertThrows<Exception> { signer.sign(eip712TypedData = "{}") }

        // Only the chain id that is too large for v is found after signing.
        assertEquals(1, stub.digests.size)
    }

    @Test
    fun recoversPublicKeyOfSignature() {
        val digest = "0xdaf5a779ae972f972197303d7b574746c7ef83eadac0f2791ad23db92e4c8e53".hexStringToByteArray()

        for (privateKey in privateKeys) {
            val signature = CryptoUtils.ellipticSign(digest, privateKey)

            assertArrayEquals(publicKey(privateKey, true), CryptoUtils.ellipticPublicKey(signature, digest, compressed = true))
            assertArrayEquals(publicKey(privateKey, false), CryptoUtils.ellipticPublicKey(signature, digest, compressed = false))
        }
    }
}

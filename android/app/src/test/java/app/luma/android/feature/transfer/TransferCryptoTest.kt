package app.luma.android.feature.transfer

import app.luma.android.sync.Pairing
import app.luma.android.sync.SyncSettingsStore
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * AEAD 封包测试（协议 §2）：复用 sync 包 [Pairing.deriveAeadKey]，
 * AAD = 请求目标含查询串——换 `seq` 解密必须失败、不含 seq 的 AAD 也必须失败。
 */
class TransferCryptoTest {

    private val pairingKey = ByteArray(32) { (it * 7 + 3).toByte() }
    private val macDeviceId = "m1"
    private val androidDeviceId = "a1"
    private val key = Pairing.deriveAeadKey(pairingKey, macDeviceId, androidDeviceId)

    private val chunkTarget = "/v1/transfer/chunk?sid=11111111-2222-3333-4444-555555555555&seq=3"

    @Test
    fun chunkRoundTripWithQueryAad() {
        val payload = ByteArray(1024) { (it * 31 + 7).toByte() }
        val wire = TransferCrypto.seal(payload, key, chunkTarget)

        val opened = TransferCrypto.open(wire, key, chunkTarget)
        assertTrue("同 AAD 解密成功", opened != null)
        assertArrayEquals(payload, opened)
    }

    @Test
    fun changingSeqBreaksDecryption() {
        val wire = TransferCrypto.seal("chunk-0".toByteArray(), key, chunkTarget)

        assertNull(
            "换 seq 的 AAD 必须解密失败（防乱序重放）",
            TransferCrypto.open(wire, key, chunkTarget.replace("seq=3", "seq=4")),
        )
        assertNull(
            "换 sid 的 AAD 必须解密失败",
            TransferCrypto.open(wire, key, chunkTarget.replace("11111111", "99999999")),
        )
    }

    @Test
    fun aadWithoutQueryStringBreaksDecryption() {
        val wire = TransferCrypto.seal("chunk-0".toByteArray(), key, chunkTarget)

        assertNull(
            "不含查询串的 AAD 必须失败（与同步协议 AAD 的差异点）",
            TransferCrypto.open(wire, key, "/v1/transfer/chunk"),
        )
        assertNull(
            "同步路径 AAD 也不能解开传输信封",
            TransferCrypto.open(wire, key, "/v1/sync"),
        )
    }

    @Test
    fun wrongKeyOrTamperedEnvelopeFails() {
        val wire = TransferCrypto.seal("chunk-0".toByteArray(), key, chunkTarget)
        val wrongKey = Pairing.deriveAeadKey(ByteArray(32), macDeviceId, androidDeviceId)
        assertNull(TransferCrypto.open(wire, wrongKey, chunkTarget))

        // 确定性篡改：翻转 GCM tag 的末位字节，nonce 保持原样 → tag 校验必须失败。
        val envelope = app.luma.android.core.json.JsonCodec.json
            .parseToJsonElement(wire)
            .jsonObject
        val nonce = envelope["nonce"]!!.jsonPrimitive.content
        val ciphertext = Base64.getDecoder().decode(envelope["ciphertext"]!!.jsonPrimitive.content)
        ciphertext[ciphertext.size - 1] = (ciphertext.last().toInt() xor 0x01).toByte()
        val tampered = kotlinx.serialization.json.buildJsonObject {
            put("nonce", nonce)
            put("ciphertext", Base64.getEncoder().encodeToString(ciphertext))
        }.toString()
        assertNull(
            "被篡改的密文必须解密失败",
            TransferCrypto.open(tampered, key, chunkTarget),
        )
    }

    @Test
    fun noncesAreRandomPerRequest() {
        val first = TransferCrypto.seal("x".toByteArray(), key, chunkTarget)
        val second = TransferCrypto.seal("x".toByteArray(), key, chunkTarget)

        assertNotEquals("nonce 每请求随机", first, second)
        assertArrayEquals("x".toByteArray(), TransferCrypto.open(first, key, chunkTarget))
        assertArrayEquals("x".toByteArray(), TransferCrypto.open(second, key, chunkTarget))
    }

    @Test
    fun wireEnvelopeShapeMatchesProtocol() {
        val wire = TransferCrypto.seal("hello".toByteArray(), key, chunkTarget)
        val obj = app.luma.android.core.json.JsonCodec.json
            .parseToJsonElement(wire)
            .jsonObject

        assertEquals("信封只有 nonce/ciphertext 两个键", setOf("nonce", "ciphertext"), obj.keys)
        val nonce = Base64.getDecoder().decode(obj["nonce"]!!.jsonPrimitive.content)
        assertEquals("nonce 12 字节", 12, nonce.size)
        val ciphertext = Base64.getDecoder().decode(obj["ciphertext"]!!.jsonPrimitive.content)
        assertEquals("GCM 密文 = 明文 + 16 字节 tag", "hello".toByteArray().size + 16, ciphertext.size)
    }

    @Test
    fun announceMetadataJsonRoundTrip() {
        val metadata = TransferMetadata(
            id = "11111111-2222-3333-4444-555555555555",
            kind = "text",
            name = "text-123456",
            size = 6.0,
            mime = "text/plain",
            sha256 = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
        )
        val json = app.luma.android.core.json.JsonCodec.json
            .encodeToString(TransferMetadata.serializer(), metadata)
        val sealed = TransferCrypto.seal(json.toByteArray(Charsets.UTF_8), key, "/v1/transfer/announce")

        val opened = TransferCrypto.open(sealed, key, "/v1/transfer/announce")
        assertTrue(opened != null)
        val decoded = app.luma.android.core.json.JsonCodec.json
            .decodeFromString(TransferMetadata.serializer(), opened!!.decodeToString())
        assertEquals(metadata, decoded)
    }

    @Test
    fun deriveKeyMatchesPairingDerivation() {
        val paired = SyncSettingsStore.PairedInfo(
            host = "192.168.1.5",
            port = 45678,
            macDeviceId = macDeviceId,
            key = pairingKey,
            token = "token",
            myDeviceId = androidDeviceId,
            deviceName = "Pixel 8",
        )
        assertArrayEquals(key, TransferCrypto.deriveKey(paired))
    }

    @Test
    fun openRejectsMalformedEnvelopes() {
        assertNull(TransferCrypto.open("not json", key, chunkTarget))
        assertNull(TransferCrypto.open("{}", key, chunkTarget))
        // nonce 非 12 字节。
        val shortNonce = """{"nonce":"AAAA","ciphertext":"AAAA"}"""
        assertNull(TransferCrypto.open(shortNonce, key, chunkTarget))
        assertNull(TransferCrypto.open("""{"nonce":"AAAAAAAA","ciphertext":"!!!"}""", key, chunkTarget))
    }
}

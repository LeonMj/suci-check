package im.hiroki.sucicheck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 假卡片：記得目前選到哪個檔案，選取失敗後 READ BINARY 會讀到上一個檔案，跟真卡一樣。
 * [sized]：選取回應的 FCP 帶檔案大小（標籤 80），READ BINARY 照 P1P2 的位移和 P3 的長度回。
 * [identityChunk]：GET IDENTITY 先回 61xx，再用 GET RESPONSE 每次給這麼多位元組。
 */
private class FakeCard(
    private val files: Map<String, String>,
    private val denied: Set<String> = emptySet(),
    private val identity: String? = null,
    private val shortLe: Map<String, String> = emptyMap(),
    private val sized: Boolean = false,
    private val identityChunk: Int = 0,
) : ApduChannel {
    val sent = ArrayList<String>()
    private var selected: String? = null
    private var pending = ""

    override fun transmit(apduHex: String): String {
        sent.add(apduHex)
        return when {
            apduHex.startsWith("00A4") -> {
                val fid = apduHex.takeLast(4)
                if (fid in files) {
                    selected = fid
                    if (sized) "620C820241218302${fid}8002%04X9000".format(files.getValue(fid).length / 2)
                    else "6217820241218302${fid}9000"
                } else "6A82"
            }
            apduHex.startsWith("00B0") -> {
                val fid = selected ?: return "6986"
                if (fid in denied) return "6982"
                val wanted = shortLe[fid]
                if (wanted != null && apduHex.takeLast(2) != wanted) return "6C$wanted"
                val file = files.getValue(fid)
                if (!sized) return file + "9000"
                val offset = apduHex.substring(4, 8).toInt(16)
                val length = apduHex.substring(8, 10).toInt(16).let { if (it == 0) 256 else it }
                val end = minOf(file.length / 2, offset + length)
                file.substring(offset * 2, end * 2) + if (offset + length > file.length / 2) "6282" else "9000"
            }
            apduHex.startsWith("8078") -> {
                val reply = identity ?: return "6D00"
                if (identityChunk == 0 || !reply.endsWith("9000")) return reply
                pending = reply.dropLast(4)
                "61%02X".format(minOf(255, pending.length / 2))
            }
            apduHex.startsWith("00C0") -> {
                val take = minOf(identityChunk * 2, pending.length)
                val part = pending.take(take)
                pending = pending.drop(take)
                part + if (pending.isEmpty()) "9000" else "61%02X".format(minOf(255, pending.length / 2))
            }
            else -> "6D00"
        }
    }
}

class CardProbeTest {
    // 2026/12/12 實際讀到的服務表：一張沒有 5G 檔案的 eSIM（12 位元組）。
    private val ustNo5g = "02FE9BDDFFF6030000001000"

    // 同一天讀到的另一張 5G SA eSIM（17 位元組，服務 122–125 全開）。
    private val ust5g = "8EFB1BFCF7FE5900000010000000001E00"

    private val schemeOutput45 = "AB".repeat(45)

    @Test
    fun cardWithout5gFiles() {
        val card = FakeCard(mapOf("6F38" to ustNo5g))
        val r = CardProbe.probe(card)

        assertEquals(Verdict.NOT_ENCRYPTED, r.verdict)
        assertEquals(Reason.NO_5G_FILES, r.reason)
        assertEquals(FileState.ABSENT, r.df5gs)
        assertEquals("6A82", r.df5gsSw)
        assertEquals(mapOf(122 to false, 123 to false, 124 to false, 125 to false), r.services)
        assertNull(r.suci)
        assertFalse("沒宣告服務 125 就不該送 GET IDENTITY", card.sent.any { it.startsWith("8078") })
        assertFalse("DF_5GS 不存在就不該去選底下的檔案", card.sent.any { it.endsWith("4F07") })
    }

    @Test
    fun suciCalculatedByUsim() {
        val card = FakeCard(
            files = mapOf("6F38" to ust5g, "5FC0" to "", "4F07" to "00", "4F0A" to "00100000"),
            denied = setOf("4F07"),
            identity = "A1350164F67900100101" + schemeOutput45 + "9000",
        )
        val r = CardProbe.probe(card)

        assertEquals(Verdict.ENCRYPTED_BY_USIM, r.verdict)
        assertEquals(1, r.scheme)
        assertEquals(Reason.NONE, r.reason)
        assertEquals(mapOf(122 to true, 123 to true, 124 to true, 125 to true), r.services)
        assertEquals(FileState.PRESENT, r.df5gs)
        assertEquals(FileState.DENIED, r.calcInfoState)
        assertEquals("0001", r.routingIndicator)
        val suci = r.suci
        assertNotNull(suci)
        assertEquals("466", suci!!.mcc)
        assertEquals("97", suci.mnc)
        assertEquals("0001", suci.routingIndicator)
        assertEquals(1, suci.keyId)
        assertEquals(45, suci.outputLength)

        val logged = r.log.single { it.command.startsWith("8078") }.response
        assertEquals("A1350164F67900100101[45 bytes]9000", logged)
    }

    @Test
    fun nullSchemeIsNotEncryptedAndMsinStaysOutOfLog() {
        val msin = "2143658709"
        val card = FakeCard(
            files = mapOf("6F38" to ust5g, "5FC0" to ""),
            identity = "A10D0164F6790010" + "0000" + msin + "9000",
        )
        val r = CardProbe.probe(card)

        assertEquals(Verdict.NOT_ENCRYPTED, r.verdict)
        assertEquals(Reason.NULL_SCHEME, r.reason)
        assertEquals(0, r.scheme)
        assertTrue(r.log.none { it.response.contains(msin) })
    }

    @Test
    fun suciCalculatedByPhone() {
        // 服務 124 開、125 關：第 16 個位元組是 0x0E。
        val ust = "8EFB1BFCF7FE5900000010000000000E00"
        val calcInfo = "A006" + "0101" + "0202" + "0000" +
            "A125" + "800101" + "8120" + "CD".repeat(32) + "FFFF"
        val card = FakeCard(mapOf("6F38" to ust, "5FC0" to "", "4F07" to calcInfo, "4F0A" to "F0FF0000"))
        val r = CardProbe.probe(card)

        assertEquals(Verdict.ENCRYPTED_BY_ME, r.verdict)
        assertEquals(1, r.scheme)
        assertEquals(listOf(SchemeEntry(1, 1), SchemeEntry(2, 2), SchemeEntry(0, 0)), r.calcInfo!!.schemes)
        assertEquals(listOf(1), r.calcInfo!!.keyIds)
        assertEquals("0", r.routingIndicator)
        assertFalse(card.sent.any { it.startsWith("8078") })
    }

    @Test
    fun phoneCalculationWithNullSchemeFirst() {
        val ust = "8EFB1BFCF7FE5900000010000000000E00"
        val card = FakeCard(mapOf("6F38" to ust, "5FC0" to "", "4F07" to "A0020000FFFF"))
        val r = CardProbe.probe(card)

        assertEquals(Verdict.NOT_ENCRYPTED, r.verdict)
        assertEquals(Reason.NULL_SCHEME, r.reason)
    }

    @Test
    fun privacyServiceOffEvenThoughDfExists() {
        // 只開服務 122、123：第 16 個位元組是 0x06。
        val ust = "8EFB1BFCF7FE5900000010000000000600"
        val card = FakeCard(mapOf("6F38" to ust, "5FC0" to ""))
        val r = CardProbe.probe(card)

        assertEquals(Verdict.NOT_ENCRYPTED, r.verdict)
        assertEquals(Reason.PRIVACY_SERVICE_OFF, r.reason)
    }

    @Test
    fun getIdentityFailureIsUnknown() {
        val card = FakeCard(mapOf("6F38" to ust5g, "5FC0" to ""), identity = "6985")
        val r = CardProbe.probe(card)

        assertEquals(Verdict.UNKNOWN, r.verdict)
        assertEquals(Reason.GET_IDENTITY_FAILED, r.reason)
        assertEquals("6985", r.getIdentitySw)
    }

    @Test
    fun unreadableServiceTableIsUnknown() {
        val r = CardProbe.probe(FakeCard(emptyMap()))

        assertEquals(Verdict.UNKNOWN, r.verdict)
        assertEquals(Reason.UST_UNREADABLE, r.reason)
        assertEquals("6A82", r.ustSw)
    }

    @Test
    fun wrongLengthIsRetried() {
        val card = FakeCard(mapOf("6F38" to ustNo5g), shortLe = mapOf("6F38" to "0C"))
        val r = CardProbe.probe(card)

        assertEquals(ustNo5g, r.ust)
        assertTrue(card.sent.contains("00B000000C"))
    }

    @Test
    fun threeDigitMnc() {
        val suci = CardProbe.parseSuci(Hex.decode("A1080113001432540201"))
        assertNotNull(suci)
        assertEquals("310", suci!!.mcc)
        assertEquals("410", suci.mnc)
        assertEquals("2345", suci.routingIndicator)
        assertEquals(2, suci.scheme)
    }
    // ---- 0.3.0 加嚴的判斷：服務表矛盾、方案輸出檢查、公鑰索引與格式、依檔案大小分段讀 ----

    // 服務 122、123、125 開，124 沒開：第 16 個位元組是 0x16。
    private val ustOnly125 = "8EFB1BFCF7FE5900000010000000001600"

    // 服務 124 開、125 關（由手機計算）。
    private val ustMe = "8EFB1BFCF7FE5900000010000000000E00"

    /** GET IDENTITY 的回應：SUCI 型、IMSI 格式、466-97、Routing Indicator 0001、指定方案、公鑰 1、方案輸出。 */
    private fun identity(scheme: Int, output: String) =
        "A1%02X".format(8 + output.length / 2) + "01" + "64F679" + "0010" + "%02X".format(scheme) + "01" + output + "9000"

    private fun meCard(calcInfo: String) = FakeCard(mapOf("6F38" to ustMe, "5FC0" to "", "4F07" to calcInfo))

    @Test
    fun service125WithoutService124IsUnknown() {
        val r = CardProbe.probe(FakeCard(mapOf("6F38" to ustOnly125, "5FC0" to "")))
        assertEquals(Verdict.UNKNOWN, r.verdict)
        assertEquals(Reason.INCONSISTENT_SERVICES, r.reason)
    }

    @Test
    fun profileAOutputTooShortIsUnknown() {
        // Profile A 至少要 32（臨時公鑰）＋1（密文）＋8（MAC）＝41 位元組。
        val short = CardProbe.probe(FakeCard(mapOf("6F38" to ust5g, "5FC0" to ""), identity = identity(1, "AB".repeat(40))))
        assertEquals(Verdict.UNKNOWN, short.verdict)
        assertEquals(Reason.INVALID_SCHEME_OUTPUT, short.reason)
        assertEquals(1, short.scheme)
        val enough = CardProbe.probe(FakeCard(mapOf("6F38" to ust5g, "5FC0" to ""), identity = identity(1, "AB".repeat(41))))
        assertEquals(Verdict.ENCRYPTED_BY_USIM, enough.verdict)
    }

    @Test
    fun profileBOutputNeedsCompressedKey() {
        val compressed = CardProbe.probe(FakeCard(mapOf("6F38" to ust5g, "5FC0" to ""), identity = identity(2, "03" + "AB".repeat(41))))
        assertEquals(Verdict.ENCRYPTED_BY_USIM, compressed.verdict)
        assertEquals(2, compressed.scheme)
        val uncompressed = CardProbe.probe(FakeCard(mapOf("6F38" to ust5g, "5FC0" to ""), identity = identity(2, "04" + "AB".repeat(41))))
        assertEquals(Verdict.UNKNOWN, uncompressed.verdict)
        assertEquals(Reason.INVALID_SCHEME_OUTPUT, uncompressed.reason)
    }

    @Test
    fun nonStandardSchemeFromCardIsUnknown() {
        val r = CardProbe.probe(FakeCard(mapOf("6F38" to ust5g, "5FC0" to ""), identity = identity(5, "AB".repeat(45))))
        assertEquals(Verdict.UNKNOWN, r.verdict)
        assertEquals(Reason.UNVERIFIED_SCHEME, r.reason)
        assertEquals(5, r.scheme)
    }

    @Test
    fun identityResponseInPiecesIsJoinedAndMsinStaysOutOfLog() {
        val chained = CardProbe.probe(
            FakeCard(mapOf("6F38" to ust5g, "5FC0" to ""), identity = identity(1, "AB".repeat(45)), identityChunk = 20),
        )
        assertEquals(Verdict.ENCRYPTED_BY_USIM, chained.verdict)
        assertEquals(45, chained.suci!!.outputLength)

        val msin = "2143658709"
        val plain = CardProbe.probe(
            FakeCard(mapOf("6F38" to ust5g, "5FC0" to ""), identity = "A10D0164F6790010" + "0000" + msin + "9000", identityChunk = 4),
        )
        assertEquals(Reason.NULL_SCHEME, plain.reason)
        assertTrue(plain.log.none { it.response.contains(msin) || it.response.contains("6587") })
    }

    @Test
    fun phoneCalculationChecksTheKeyThePriorityPointsTo() {
        val keyA = "8001018120" + "CD".repeat(32)
        // 方案 1 指到第 2 把公鑰，清單只有 1 把。
        val outOfRange = CardProbe.probe(meCard("A0020102" + "A1%02X".format(keyA.length / 2) + keyA))
        assertEquals(Verdict.UNKNOWN, outOfRange.verdict)
        assertEquals(Reason.KEY_MISMATCH, outOfRange.reason)
        // 公鑰全是 00：空的。
        val blankKey = "8001018120" + "00".repeat(32)
        val blank = CardProbe.probe(meCard("A0020101" + "A1%02X".format(blankKey.length / 2) + blankKey))
        assertEquals(Reason.KEY_MISMATCH, blank.reason)
        // Profile A 指到一把 33 位元組的 Profile B 公鑰。
        val keyB = "8001018121" + "02" + "CD".repeat(32)
        val wrongProfile = CardProbe.probe(meCard("A0020101" + "A1%02X".format(keyB.length / 2) + keyB))
        assertEquals(Reason.KEY_MISMATCH, wrongProfile.reason)
        // 同一把放在 Profile B 底下就對了。
        val profileB = CardProbe.probe(meCard("A0020201" + "A1%02X".format(keyB.length / 2) + keyB))
        assertEquals(Verdict.ENCRYPTED_BY_ME, profileB.verdict)
        assertEquals(2, profileB.scheme)
        assertEquals(listOf(PublicKey(1, 33, profileA = false, profileB = true)), profileB.calcInfo!!.keys)
    }

    @Test
    fun phoneCalculationWithSchemeButNoKeys() {
        // TS 33.501 6.12.2：卡上沒放公鑰時手機用 null scheme，所以判未加密。
        val r = CardProbe.probe(meCard("A0020101"))
        assertEquals(Verdict.NOT_ENCRYPTED, r.verdict)
        assertEquals(Reason.NO_PUBLIC_KEY, r.reason)
    }

    @Test
    fun phoneCalculationWithOnlyNonStandardSchemes() {
        val r = CardProbe.probe(meCard("A0020501"))
        assertEquals(Verdict.UNKNOWN, r.verdict)
        assertEquals(Reason.UNVERIFIED_SCHEME, r.reason)
    }

    @Test
    fun filesWithSizeAreReadInPieces() {
        // 四把 65 位元組的 Profile B 公鑰：Calc Info 超過 255 位元組，舊做法一次讀不完。
        val keys = (1..4).joinToString("") { "80010%d8141".format(it) + "04" + "%02X".format(it).repeat(64) }
        val calcInfo = "A0040201" + "0000" + "A1820%03X".format(keys.length / 2) + keys
        assertTrue(calcInfo.length / 2 > 255)
        val card = FakeCard(mapOf("6F38" to ustMe, "5FC0" to "", "4F07" to calcInfo, "4F0A" to "F0FF"), sized = true)
        val r = CardProbe.probe(card)

        assertEquals(Verdict.ENCRYPTED_BY_ME, r.verdict)
        assertEquals(listOf(1, 2, 3, 4), r.calcInfo!!.keyIds)
        assertEquals(ustMe, r.ust)
        assertEquals("0", r.routingIndicator)
        assertTrue(card.sent.contains("00B00000FF"))
        assertTrue(card.sent.contains("00B000FF%02X".format(calcInfo.length / 2 - 255)))
    }

    @Test
    fun fileSizeFromFcp() {
        assertEquals(17, CardProbe.fileSize(Hex.decode("620C8202412183026F38800200 11".replace(" ", ""))))
        assertEquals(300, CardProbe.fileSize(Hex.decode("620C8202412183024F078002012C")))
        assertNull(CardProbe.fileSize(Hex.decode("62078202412183026F38")))
        assertNull(CardProbe.fileSize(IntArray(0)))
    }

    @Test
    fun naiFormatSuciNeedsAllThreeParts() {
        fun nai(text: String) = "A1%02X11".format(text.length + 1) + text.toByteArray().joinToString("") { "%02X".format(it) }
        val full = CardProbe.parseSuci(Hex.decode(nai("type1.rid678.schid1.hnkey27.ecckeyAB12.cipCD34.macEF56@nai.5gc")))
        assertTrue(full!!.outputValid)
        assertEquals(6, full.outputLength)
        val noMac = CardProbe.parseSuci(Hex.decode(nai("type1.rid678.schid1.hnkey27.ecckeyAB12.cipCD34@nai.5gc")))
        assertFalse(noMac!!.outputValid)
    }
}

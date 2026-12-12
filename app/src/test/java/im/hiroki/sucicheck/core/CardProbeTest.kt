package im.hiroki.sucicheck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 假卡片：記得目前選到哪個檔案，選取失敗後 READ BINARY 會讀到上一個檔案，跟真卡一樣。 */
private class FakeCard(
    private val files: Map<String, String>,
    private val denied: Set<String> = emptySet(),
    private val identity: String? = null,
    private val shortLe: Map<String, String> = emptyMap(),
) : ApduChannel {
    val sent = ArrayList<String>()
    private var selected: String? = null

    override fun transmit(apduHex: String): String {
        sent.add(apduHex)
        return when {
            apduHex.startsWith("00A4") -> {
                val fid = apduHex.takeLast(4)
                if (fid in files) {
                    selected = fid
                    "6217820241218302${fid}9000"
                } else "6A82"
            }
            apduHex.startsWith("00B0") -> {
                val fid = selected ?: return "6986"
                if (fid in denied) return "6982"
                val wanted = shortLe[fid]
                if (wanted != null && apduHex.takeLast(2) != wanted) return "6C$wanted"
                files.getValue(fid) + "9000"
            }
            apduHex.startsWith("8078") -> identity ?: "6D00"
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
}

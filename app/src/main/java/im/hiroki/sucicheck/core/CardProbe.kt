package im.hiroki.sucicheck.core

import java.io.IOException

/** 一條已經選好 USIM 的邏輯通道。 */
fun interface ApduChannel {
    /** 送一個 APDU（十六進位），回傳資料加狀態字（十六進位）。 */
    @Throws(IOException::class)
    fun transmit(apduHex: String): String
}

data class Exchange(val command: String, val response: String)

enum class Verdict { ENCRYPTED_BY_USIM, ENCRYPTED_BY_ME, NOT_ENCRYPTED, UNKNOWN }

enum class Reason {
    NONE,
    NO_5G_FILES,
    PRIVACY_SERVICE_OFF,
    NULL_SCHEME,
    NO_PUBLIC_KEY,
    UST_UNREADABLE,
    GET_IDENTITY_FAILED,
    CALC_INFO_UNREADABLE,
}

enum class FileState { PRESENT, ABSENT, DENIED, ERROR, NOT_CHECKED }

/** GET IDENTITY 回的 SUCI。方案輸出只留長度，不留內容。 */
data class Suci(
    val supiFormat: Int,
    val mcc: String,
    val mnc: String,
    val routingIndicator: String,
    val scheme: Int,
    val keyId: Int,
    val outputLength: Int,
)

data class SchemeEntry(val scheme: Int, val keyIndex: Int)

/** EF_SUCI_Calc_Info 的內容：保護方案的優先順序，以及卡上有哪些公鑰。 */
data class CalcInfo(val schemes: List<SchemeEntry>, val keyIds: List<Int>)

data class ProbeResult(
    val ust: String?,
    val ustSw: String,
    val services: Map<Int, Boolean>,
    val df5gs: FileState,
    val df5gsSw: String,
    val calcInfoState: FileState,
    val calcInfoSw: String,
    val calcInfo: CalcInfo?,
    val routingIndicator: String?,
    val suci: Suci?,
    val getIdentitySw: String?,
    val verdict: Verdict,
    val scheme: Int?,
    val reason: Reason,
    val log: List<Exchange>,
)

class Response(raw: String) {
    val hex: String = raw.trim().uppercase()
    val sw: String = if (hex.length >= 4) hex.takeLast(4) else ""
    val data: String = if (hex.length >= 4) hex.dropLast(4) else ""
    val sw1: String get() = sw.take(2)
    val sw2: String get() = sw.drop(2)
    val ok: Boolean get() = sw == "9000" || sw1 == "91"
}

/**
 * 判斷一張 USIM 在 5G SA 上會不會把用戶識別碼加密成 SUCI。
 * 依據 3GPP TS 31.102：服務表的服務 122–125、DF_5GS 底下的檔案、GET IDENTITY 指令。
 * 只送 SELECT、READ BINARY、GET RESPONSE、GET IDENTITY。
 */
object CardProbe {
    const val USIM_AID = "A0000000871002"
    val SERVICES = listOf(122, 123, 124, 125)

    private const val SELECT_UST = "00A40004026F38"
    private const val SELECT_DF_5GS = "00A40004025FC0"
    private const val SELECT_SUCI_CALC_INFO = "00A40004024F07"
    private const val SELECT_ROUTING_INDICATOR = "00A40004024F0A"
    private const val READ_BINARY = "00B0000000"
    private const val GET_IDENTITY_SUCI = "8078000100"

    fun probe(channel: ApduChannel): ProbeResult {
        val io = Session(channel)

        var ust: String? = null
        val selectUst = io.send(SELECT_UST)
        var ustSw = selectUst.sw
        if (selectUst.ok) {
            val read = io.send(READ_BINARY)
            ustSw = read.sw
            if (read.ok && read.data.isNotEmpty()) ust = read.data
        }
        val ustBytes = ust?.let(Hex::decode)
        val services = if (ustBytes == null) emptyMap() else SERVICES.associateWith { serviceOn(ustBytes, it) }

        val selectDf = io.send(SELECT_DF_5GS)
        val df5gs = when {
            selectDf.ok -> FileState.PRESENT
            selectDf.sw == "6A82" -> FileState.ABSENT
            else -> FileState.ERROR
        }

        var routingIndicator: String? = null
        var calcInfoState = FileState.NOT_CHECKED
        var calcInfoSw = ""
        var calcInfo: CalcInfo? = null
        if (df5gs == FileState.PRESENT) {
            if (io.send(SELECT_ROUTING_INDICATOR).ok) {
                val read = io.send(READ_BINARY)
                if (read.ok) routingIndicator = decodeRoutingIndicator(Hex.decode(read.data))
            }
            val select = io.send(SELECT_SUCI_CALC_INFO)
            calcInfoSw = select.sw
            if (select.ok) {
                val read = io.send(READ_BINARY)
                calcInfoSw = read.sw
                when {
                    read.ok -> {
                        calcInfoState = FileState.PRESENT
                        calcInfo = parseCalcInfo(Hex.decode(read.data))
                    }
                    read.sw == "6982" -> calcInfoState = FileState.DENIED
                    else -> calcInfoState = FileState.ERROR
                }
            } else {
                calcInfoState = if (select.sw == "6A82") FileState.ABSENT else FileState.ERROR
            }
        }

        var suci: Suci? = null
        var getIdentitySw: String? = null
        if (services[124] == true && services[125] == true) {
            val response = io.sendMasked(GET_IDENTITY_SUCI) { r ->
                suci = parseSuci(Hex.decode(r.data))
                maskIdentity(r)
            }
            getIdentitySw = response.sw
        }

        val decision = decide(ustBytes != null, services, df5gs, calcInfoState, calcInfo, suci)
        return ProbeResult(
            ust = ust,
            ustSw = ustSw,
            services = services,
            df5gs = df5gs,
            df5gsSw = selectDf.sw,
            calcInfoState = calcInfoState,
            calcInfoSw = calcInfoSw,
            calcInfo = calcInfo,
            routingIndicator = routingIndicator,
            suci = suci,
            getIdentitySw = getIdentitySw,
            verdict = decision.verdict,
            scheme = decision.scheme,
            reason = decision.reason,
            log = io.log,
        )
    }

    private class Decision(val verdict: Verdict, val scheme: Int?, val reason: Reason)

    private fun decide(
        ustReadable: Boolean,
        services: Map<Int, Boolean>,
        df5gs: FileState,
        calcInfoState: FileState,
        calcInfo: CalcInfo?,
        suci: Suci?,
    ): Decision {
        if (!ustReadable) return Decision(Verdict.UNKNOWN, null, Reason.UST_UNREADABLE)
        // 服務 124 沒開：手機一律用 null scheme。
        if (services[124] != true) {
            val reason = if (df5gs == FileState.PRESENT) Reason.PRIVACY_SERVICE_OFF else Reason.NO_5G_FILES
            return Decision(Verdict.NOT_ENCRYPTED, null, reason)
        }
        // 服務 125 開：SUCI 由卡片算，直接看它算出來用的方案。
        if (services[125] == true) {
            val s = suci ?: return Decision(Verdict.UNKNOWN, null, Reason.GET_IDENTITY_FAILED)
            return if (s.scheme == 0) Decision(Verdict.NOT_ENCRYPTED, 0, Reason.NULL_SCHEME)
            else Decision(Verdict.ENCRYPTED_BY_USIM, s.scheme, Reason.NONE)
        }
        // 服務 125 沒開：SUCI 由手機算，看卡上給手機的方案和公鑰。
        val info = calcInfo
        if (calcInfoState != FileState.PRESENT || info == null) {
            return Decision(Verdict.UNKNOWN, null, Reason.CALC_INFO_UNREADABLE)
        }
        val first = info.schemes.firstOrNull() ?: return Decision(Verdict.NOT_ENCRYPTED, null, Reason.NULL_SCHEME)
        if (first.scheme == 0) return Decision(Verdict.NOT_ENCRYPTED, 0, Reason.NULL_SCHEME)
        if (info.keyIds.isEmpty()) return Decision(Verdict.NOT_ENCRYPTED, first.scheme, Reason.NO_PUBLIC_KEY)
        return Decision(Verdict.ENCRYPTED_BY_ME, first.scheme, Reason.NONE)
    }

    /** 服務編號從 1 起算，每個位元組 8 個服務，最低位元是編號最小的。 */
    fun serviceOn(ust: IntArray, number: Int): Boolean {
        val index = (number - 1) / 8
        if (index >= ust.size) return false
        return (ust[index] shr ((number - 1) % 8)) and 1 == 1
    }

    /** 兩個位元組的 BCD，每個位元組低四位在前，F 是填充。 */
    fun decodeRoutingIndicator(bytes: IntArray): String? {
        if (bytes.size < 2) return null
        val digits = StringBuilder()
        for (i in 0..1) {
            for (nibble in intArrayOf(bytes[i] and 0x0F, bytes[i] shr 4)) {
                if (nibble <= 9) digits.append(nibble)
            }
        }
        return digits.toString().ifEmpty { null }
    }

    /** GET IDENTITY 的回應：A1 標籤包著 5GS 行動識別（TS 24.501 9.11.3.4，從第 4 個位元組起）。 */
    fun parseSuci(data: IntArray): Suci? {
        if (data.size < 2 || data[0] != 0xA1) return null
        val (length, offset) = readLength(data, 1) ?: return null
        if (offset + length > data.size || length < 1) return null
        val value = data.copyOfRange(offset, offset + length)
        val supiFormat = (value[0] shr 4) and 0x07
        if (value[0] and 0x07 != 1) return null
        if (supiFormat == 0) {
            if (value.size < 8) return null
            val mcc = "" + (value[1] and 0x0F) + (value[1] shr 4) + (value[2] and 0x0F)
            val mncThird = value[2] shr 4
            val mnc = "" + (value[3] and 0x0F) + (value[3] shr 4) + if (mncThird <= 9) mncThird.toString() else ""
            return Suci(
                supiFormat = 0,
                mcc = mcc,
                mnc = mnc,
                routingIndicator = decodeRoutingIndicator(value.copyOfRange(4, 6)).orEmpty(),
                scheme = value[6] and 0x0F,
                keyId = value[7],
                outputLength = value.size - 8,
            )
        }
        // 其他格式是 NAI 字串，例如 type1.rid678.schid1.hnkey27.ecckey...
        val text = String(CharArray(value.size - 1) { value[it + 1].toChar() })
        val scheme = Regex("schid(\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return Suci(
            supiFormat = supiFormat,
            mcc = "",
            mnc = "",
            routingIndicator = Regex("rid(\\d+)").find(text)?.groupValues?.get(1).orEmpty(),
            scheme = scheme,
            keyId = Regex("hnkey(\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0,
            outputLength = 0,
        )
    }

    /** A0：保護方案與公鑰索引，照優先順序成對排列。A1：公鑰清單，80 是識別碼、81 是公鑰。 */
    fun parseCalcInfo(data: IntArray): CalcInfo {
        val schemes = ArrayList<SchemeEntry>()
        val keyIds = ArrayList<Int>()
        var i = 0
        while (i < data.size) {
            val tag = data[i]
            if (tag == 0xFF || tag == 0x00) break
            val (length, offset) = readLength(data, i + 1) ?: break
            if (offset + length > data.size) break
            if (tag == 0xA0) {
                var j = offset
                while (j + 1 < offset + length) {
                    schemes.add(SchemeEntry(data[j], data[j + 1]))
                    j += 2
                }
            } else if (tag == 0xA1) {
                var j = offset
                while (j < offset + length) {
                    val inner = data[j]
                    val (innerLength, innerOffset) = readLength(data, j + 1) ?: break
                    if (innerOffset + innerLength > offset + length) break
                    if (inner == 0x80 && innerLength >= 1) keyIds.add(data[innerOffset])
                    j = innerOffset + innerLength
                }
            }
            i = offset + length
        }
        return CalcInfo(schemes, keyIds)
    }

    /** BER 長度。回傳（長度, 內容開始的位置）。 */
    private fun readLength(data: IntArray, at: Int): Pair<Int, Int>? {
        if (at >= data.size) return null
        val first = data[at]
        return when {
            first < 0x80 -> first to at + 1
            first == 0x81 && at + 1 < data.size -> data[at + 1] to at + 2
            first == 0x82 && at + 2 < data.size -> ((data[at + 1] shl 8) or data[at + 2]) to at + 3
            else -> null
        }
    }

    /**
     * 紀錄裡不留方案輸出：null scheme 時那段就是明文的用戶號碼。
     * 只留到公鑰識別碼為止，後面換成長度。
     */
    private fun maskIdentity(r: Response): String {
        val data = Hex.decode(r.data)
        val header = readLength(data, 1)?.second?.plus(8)
        if (data.isEmpty() || data[0] != 0xA1 || header == null || header > data.size || (data[header - 8] shr 4) and 0x07 != 0) {
            return if (data.isEmpty()) r.sw else "[${data.size} bytes]${r.sw}"
        }
        return r.data.take(header * 2) + "[${data.size - header} bytes]" + r.sw
    }

    private class Session(private val channel: ApduChannel) {
        val log = ArrayList<Exchange>()

        fun send(command: String): Response = exchange(command) { it.hex }

        fun sendMasked(command: String, mask: (Response) -> String): Response = exchange(command, mask)

        private fun exchange(command: String, shown: (Response) -> String): Response {
            var sent = command.uppercase()
            var response = Response(channel.transmit(sent))
            // 6Cxx：長度不對，照卡片給的長度重送。
            if (response.sw1 == "6C" && sent.length == 10) {
                log.add(Exchange(sent, response.sw))
                sent = sent.take(8) + response.sw2
                response = Response(channel.transmit(sent))
            }
            // 61xx：還有資料要拿。
            if (response.sw1 == "61") {
                log.add(Exchange(sent, response.sw))
                sent = "00C00000" + response.sw2
                response = Response(channel.transmit(sent))
            }
            log.add(Exchange(sent, shown(response)))
            return response
        }
    }
}

object Hex {
    fun decode(hex: String): IntArray {
        val clean = hex.trim()
        if (clean.length % 2 != 0) return IntArray(0)
        return IntArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16) }
    }

    fun encode(bytes: ByteArray?): String {
        if (bytes == null) return ""
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) out.append("%02X".format(b.toInt() and 0xFF))
        return out.toString()
    }
}

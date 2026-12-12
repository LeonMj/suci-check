package im.hiroki.sucicheck

import im.hiroki.sucicheck.core.ApduChannel
import im.hiroki.sucicheck.core.CardProbe
import java.io.IOException

/**
 * 不經畫面、直接在 shell 裡讀卡，除錯用：
 *   CLASSPATH=$(pm path im.hiroki.sucicheck | cut -d: -f2) app_process / im.hiroki.sucicheck.Cli <subId>...
 * 要用 root 或 shell 身分執行。
 */
object Cli {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) {
            println("usage: Cli <subId>...")
            return
        }
        val service = CardReaderService()
        println("uid=${service.uid()}")
        for (arg in args) {
            val subId = arg.toIntOrNull() ?: continue
            println("== subId $subId")
            val opened = service.open(subId, CardProbe.USIM_AID)
            if (!opened.startsWith("OK:")) {
                println("open failed: $opened")
                continue
            }
            try {
                val result = CardProbe.probe(ApduChannel { apdu ->
                    val response = service.transmit(apdu)
                    if (response.startsWith("ERR:")) throw IOException(response.removePrefix("ERR:"))
                    response
                })
                println("verdict=${result.verdict} scheme=${result.scheme} reason=${result.reason}")
                println("ust=${result.ust} (${result.ustSw}) services=${result.services}")
                println("df5gs=${result.df5gs} (${result.df5gsSw}) calcInfo=${result.calcInfoState} (${result.calcInfoSw}) ${result.calcInfo ?: ""}")
                println("routingIndicator=${result.routingIndicator} suci=${result.suci} getIdentitySw=${result.getIdentitySw}")
                for (exchange in result.log) println("  ${exchange.command} -> ${exchange.response}")
            } catch (e: IOException) {
                println("read failed: ${e.message}")
            } finally {
                service.close()
            }
        }
    }
}

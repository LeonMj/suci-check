package im.hiroki.sucicheck

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.telephony.IccOpenLogicalChannelResponse
import im.hiroki.sucicheck.core.Hex
import kotlin.system.exitProcess

/**
 * Shizuku 的 UserService：在 root 或 shell 身分的行程裡執行，替 App 把 APDU 送到卡片。
 * 這裡是唯一有權限的地方，所以只放行讀取類指令，其他一律擋掉。
 */
class CardReaderService() : ICardReader.Stub() {

    // Shizuku 13 會優先找這個建構子。
    @Suppress("unused", "UNUSED_PARAMETER")
    constructor(context: Context) : this()

    /** 主執行緒降成 shell 了沒有；沒有的話 binder 執行緒也不降（自己是 shell、系統服務看到 root，套件名稱會對不上）。 */
    @Volatile
    private var processDropped = false

    init {
        // binder 驅動拿主執行緒的身分當呼叫端 uid，所以先降主執行緒。Shizuku 在主執行緒建構這個服務。
        if (Os.gettid() == Os.getpid()) {
            processDropped = dropThread()
        } else {
            Looper.getMainLooper()?.let { main ->
                val done = java.util.concurrent.CountDownLatch(1)
                Handler(main).post {
                    processDropped = dropThread()
                    done.countDown()
                }
                done.await(2, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
    }

    private var bridge: TelephonyBridge? = null
    private var subId = -1
    private var channel = -1

    override fun destroy() {
        close()
        exitProcess(0)
    }

    override fun uid(): Int = Process.myUid()

    /**
     * Shizuku 是 root 時，讀卡改用 shell 身分（gid、uid 2000，換了回不去），讀卡用不著 root。
     * Android 的 setuid 只改呼叫的那條執行緒：主執行緒在建構時降（系統服務看到的呼叫端身分跟著它），
     * 每條 binder 執行緒在呼叫進來時自己降。Java 沒有 setgroups，補充群組留著原本的；主執行緒降不了就整個照舊用 root。
     */
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (processDropped) dropThread()
        return super.onTransact(code, data, reply, flags)
    }

    private fun dropThread(): Boolean {
        if (Os.getuid() != Process.ROOT_UID) return Os.getuid() == Process.SHELL_UID
        return try {
            Os.setgid(Process.SHELL_UID)
            Os.setuid(Process.SHELL_UID)
            true
        } catch (_: ErrnoException) {
            false
        }
    }

    @Synchronized
    override fun open(subId: Int, aid: String): String = try {
        close()
        val telephony = bridge ?: TelephonyBridge().also { bridge = it }
        val response = telephony.open(subId, aid)
        if (response.status == IccOpenLogicalChannelResponse.STATUS_NO_ERROR && response.channel > 0) {
            this.subId = subId
            channel = response.channel
            "OK:" + Hex.encode(response.selectResponse)
        } else {
            "ERR:status=${response.status}"
        }
    } catch (t: Throwable) {
        "ERR:" + describe(t)
    }

    @Synchronized
    override fun transmit(apduHex: String): String {
        val telephony = bridge
        if (telephony == null || channel <= 0) return "ERR:channel not open"
        val apdu = apduHex.trim().uppercase()
        if (!isAllowed(apdu)) return "ERR:command not allowed"
        return try {
            val part = { index: Int -> apdu.substring(index * 2, index * 2 + 2).toInt(16) }
            telephony.transmit(subId, channel, part(0), part(1), part(2), part(3), part(4), apdu.substring(10))
                ?: "ERR:no response"
        } catch (t: Throwable) {
            "ERR:" + describe(t)
        }
    }

    @Synchronized
    override fun close() {
        val telephony = bridge
        if (telephony != null && channel > 0) {
            try {
                telephony.close(subId, channel)
            } catch (_: Throwable) {
            }
        }
        channel = -1
        subId = -1
    }

    private fun describe(t: Throwable): String = t.javaClass.simpleName + (t.message?.let { ": $it" } ?: "")

    companion object {
        /**
         * 放行清單：SELECT、READ BINARY、READ RECORD、GET RESPONSE，以及 GET IDENTITY（要求 SUCI）。
         * 寫入、驗證 PIN、鑑權、管理類指令都不在裡面。
         */
        fun isAllowed(apdu: String): Boolean {
            if (apdu.length < 10 || apdu.length % 2 != 0 || !apdu.all { it in "0123456789ABCDEF" }) return false
            val cla = apdu.substring(0, 2)
            val ins = apdu.substring(2, 4)
            return when (cla) {
                "00" -> ins in setOf("A4", "B0", "B2", "C0")
                "80" -> apdu == "8078000100"
                else -> false
            }
        }
    }
}

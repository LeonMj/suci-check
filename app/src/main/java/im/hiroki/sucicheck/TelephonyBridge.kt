package im.hiroki.sucicheck

import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.telephony.IccOpenLogicalChannelResponse
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * 直接呼叫系統電話服務（ITelephony）的邏輯通道方法。
 * 只在 Shizuku 啟動的行程裡用：那裡是 root 或 shell 身分，有 MODIFY_PHONE_STATE，
 * 也不受隱藏 API 限制。方法簽名對的是 Android 13 以後的版本。
 */
internal class TelephonyBridge {
    private val telephony: Any
    private val openMethod: Method
    private val transmitMethod: Method
    private val closeMethod: Method
    private val requestClass: Class<*> = Class.forName("com.android.internal.telephony.IccLogicalChannelRequest")

    // 行程結束時，電話服務會靠這個 token 自己把通道關掉。
    private val token = Binder()

    init {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, "phone") as IBinder?
            ?: throw IllegalStateException("phone service not found")
        val itelephony = Class.forName("com.android.internal.telephony.ITelephony")
        telephony = Class.forName("com.android.internal.telephony.ITelephony\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)
            ?: throw IllegalStateException("ITelephony unavailable")
        openMethod = itelephony.getMethod("iccOpenLogicalChannel", requestClass)
        closeMethod = itelephony.getMethod("iccCloseLogicalChannel", requestClass)
        val int = Int::class.javaPrimitiveType
        transmitMethod = itelephony.getMethod(
            "iccTransmitApduLogicalChannel",
            int, int, int, int, int, int, int, String::class.java,
        )
    }

    /** 電話服務會核對呼叫端的套件名稱是不是屬於這個 uid。 */
    private fun callingPackage(): String = when (Process.myUid()) {
        Process.ROOT_UID -> "root"
        Process.SYSTEM_UID -> "android"
        else -> "com.android.shell"
    }

    private fun request(subId: Int): Any {
        val request = requestClass.getDeclaredConstructor().newInstance()
        requestClass.getField("subId").setInt(request, subId)
        requestClass.getField("callingPackage").set(request, callingPackage())
        requestClass.getField("binder").set(request, token)
        return request
    }

    fun open(subId: Int, aid: String): IccOpenLogicalChannelResponse {
        val request = request(subId)
        requestClass.getField("slotIndex").setInt(request, -1)
        requestClass.getField("portIndex").setInt(request, 0)
        requestClass.getField("aid").set(request, aid)
        // P2 = 0x04：選取時回傳 FCP。
        requestClass.getField("p2").setInt(request, 0x04)
        return call(openMethod, request) as IccOpenLogicalChannelResponse
    }

    fun transmit(subId: Int, channel: Int, cla: Int, ins: Int, p1: Int, p2: Int, p3: Int, data: String): String? =
        call(transmitMethod, subId, channel, cla, ins, p1, p2, p3, data) as String?

    fun close(subId: Int, channel: Int) {
        val request = request(subId)
        requestClass.getField("channel").setInt(request, channel)
        call(closeMethod, request)
    }

    private fun call(method: Method, vararg args: Any?): Any? = try {
        method.invoke(telephony, *args)
    } catch (e: InvocationTargetException) {
        throw e.targetException ?: e
    }
}

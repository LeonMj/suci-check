package im.hiroki.sucicheck

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.os.IBinder
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import im.hiroki.sucicheck.core.ApduChannel
import im.hiroki.sucicheck.core.CardProbe
import im.hiroki.sucicheck.core.Verdict
import rikka.shizuku.Shizuku
import java.io.IOException

class MainActivity : Activity() {

    private enum class State { NO_SHIZUKU, OLD_SHIZUKU, NEED_PERMISSION, READY }

    private lateinit var statusView: TextView
    private lateinit var actionButton: Button
    private lateinit var copyButton: Button
    private lateinit var resultsView: LinearLayout
    private lateinit var formatter: ReportFormatter

    private var reader: ICardReader? = null
    private var reading = false
    private var readWhenBound = false
    private var autoRead = false
    private var lastReport: String? = null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(packageName, CardReaderService::class.java.name))
            .daemon(false)
            .processNameSuffix("reader")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            reader = if (binder != null && binder.pingBinder()) ICardReader.Stub.asInterface(binder) else null
            if (readWhenBound) {
                readWhenBound = false
                if (reader != null) startRead() else showError(getString(R.string.error_service))
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            reader = null
        }
    }

    private val binderReceived = Shizuku.OnBinderReceivedListener {
        runOnUiThread {
            refresh()
            if (autoRead && state() == State.READY) {
                autoRead = false
                startRead()
            }
        }
    }

    private val binderDead = Shizuku.OnBinderDeadListener {
        runOnUiThread {
            reader = null
            refresh()
        }
    }

    private val permissionResult = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        runOnUiThread {
            refresh()
            if (grantResult == PackageManager.PERMISSION_GRANTED) startRead()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        formatter = ReportFormatter(this)
        statusView = findViewById(R.id.status)
        actionButton = findViewById(R.id.action)
        copyButton = findViewById(R.id.copy)
        resultsView = findViewById(R.id.results)

        actionButton.setOnClickListener { onAction() }
        copyButton.setOnClickListener { copyReport() }

        // 帶 --ez auto true 啟動時，Shizuku 就緒就直接讀，測試用。
        autoRead = intent?.getBooleanExtra("auto", false) == true

        Shizuku.addBinderReceivedListenerSticky(binderReceived)
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permissionResult)
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReceived)
        Shizuku.removeBinderDeadListener(binderDead)
        Shizuku.removeRequestPermissionResultListener(permissionResult)
        if (Shizuku.pingBinder()) {
            try {
                Shizuku.unbindUserService(userServiceArgs, connection, true)
            } catch (_: Throwable) {
            }
        }
        super.onDestroy()
    }

    private fun state(): State = try {
        when {
            !Shizuku.pingBinder() -> State.NO_SHIZUKU
            Shizuku.isPreV11() -> State.OLD_SHIZUKU
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> State.READY
            else -> State.NEED_PERMISSION
        }
    } catch (_: Throwable) {
        State.NO_SHIZUKU
    }

    private fun refresh() {
        if (reading) {
            statusView.setText(R.string.status_reading)
            actionButton.isEnabled = false
            return
        }
        when (state()) {
            State.NO_SHIZUKU -> {
                statusView.setText(R.string.status_no_shizuku)
                actionButton.setText(R.string.action_retry)
            }
            State.OLD_SHIZUKU -> {
                statusView.setText(R.string.status_old_shizuku)
                actionButton.setText(R.string.action_retry)
            }
            State.NEED_PERMISSION -> {
                statusView.setText(R.string.status_need_permission)
                actionButton.setText(R.string.action_grant)
            }
            State.READY -> {
                statusView.text = getString(R.string.status_ready, formatter.identityName(shizukuUid()))
                actionButton.setText(R.string.action_read)
            }
        }
        actionButton.isEnabled = true
    }

    private fun shizukuUid(): Int = try {
        Shizuku.getUid()
    } catch (_: Throwable) {
        -1
    }

    private fun onAction() {
        when (state()) {
            State.NO_SHIZUKU, State.OLD_SHIZUKU -> refresh()
            State.NEED_PERMISSION -> try {
                Shizuku.requestPermission(REQUEST_SHIZUKU)
            } catch (t: Throwable) {
                showError(t.message ?: t.javaClass.simpleName)
            }
            State.READY -> startRead()
        }
    }

    private fun startRead() {
        if (reading) return
        val service = reader
        if (service == null) {
            readWhenBound = true
            try {
                Shizuku.bindUserService(userServiceArgs, connection)
                statusView.setText(R.string.status_reading)
            } catch (t: Throwable) {
                readWhenBound = false
                showError(t.message ?: t.javaClass.simpleName)
            }
            return
        }
        reading = true
        refresh()
        val slots = collectSlots()
        val uid = shizukuUid()
        Thread {
            val outcomes = slots.map { readSlot(service, it) }
            runOnUiThread {
                reading = false
                show(outcomes, uid)
                refresh()
            }
        }.start()
    }

    /** 每個卡槽目前啟用的門號。這幾個查詢都不用權限。 */
    private fun collectSlots(): List<SlotInfo> {
        val telephony = getSystemService(TelephonyManager::class.java)
        val subscriptions = getSystemService(SubscriptionManager::class.java)
        return (0 until telephony.activeModemCount).map { index ->
            val subId = subscriptions.getSubscriptionIds(index)
                ?.firstOrNull { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID }
            if (subId == null) {
                SlotInfo(index, null, "", "")
            } else {
                val forSub = telephony.createForSubscriptionId(subId)
                SlotInfo(index, subId, forSub.simOperatorName.orEmpty(), forSub.simOperator.orEmpty())
            }
        }
    }

    private fun readSlot(service: ICardReader, slot: SlotInfo): SlotOutcome {
        val subId = slot.subId ?: return SlotOutcome(slot, null, "")
        return try {
            val opened = service.open(subId, CardProbe.USIM_AID)
            if (!opened.startsWith("OK:")) return SlotOutcome(slot, null, opened.removePrefix("ERR:"))
            try {
                val result = CardProbe.probe(ApduChannel { apdu ->
                    val response = service.transmit(apdu)
                    if (response.startsWith("ERR:")) throw IOException(response.removePrefix("ERR:"))
                    response
                })
                SlotOutcome(slot, result, null)
            } finally {
                service.close()
            }
        } catch (t: Throwable) {
            SlotOutcome(slot, null, t.message ?: t.javaClass.simpleName)
        }
    }

    private fun show(outcomes: List<SlotOutcome>, uid: Int) {
        resultsView.removeAllViews()
        for (outcome in outcomes) {
            resultsView.addView(text(formatter.title(outcome.slot), 15f, top = 24))
            val verdict = text(formatter.verdict(outcome), 22f, top = 4, bold = true)
            verdict.setTextColor(getColor(verdictColor(outcome)))
            resultsView.addView(verdict)
            val explanation = formatter.explanation(outcome)
            if (explanation.isNotEmpty()) resultsView.addView(text(explanation, 16f, top = 8))
            val result = outcome.result ?: continue
            val details = text(formatter.details(result), 13f, top = 12)
            details.typeface = Typeface.MONOSPACE
            details.setTextIsSelectable(true)
            resultsView.addView(details)
        }
        lastReport = formatter.report(outcomes, uid)
        copyButton.visibility = View.VISIBLE
    }

    private fun verdictColor(outcome: SlotOutcome): Int = when (outcome.result?.verdict) {
        Verdict.ENCRYPTED_BY_USIM, Verdict.ENCRYPTED_BY_ME -> R.color.verdict_good
        Verdict.NOT_ENCRYPTED -> R.color.verdict_bad
        else -> R.color.verdict_unknown
    }

    private fun text(content: String, sizeSp: Float, top: Int, bold: Boolean = false): TextView {
        val view = TextView(this)
        view.text = content
        view.textSize = sizeSp
        if (bold) view.setTypeface(view.typeface, Typeface.BOLD)
        view.setLineSpacing(0f, 1.2f)
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        params.topMargin = (top * resources.displayMetrics.density).toInt()
        view.layoutParams = params
        return view
    }

    private fun copyReport() {
        val report = lastReport ?: return
        getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("SUCI Check", report))
        Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    private fun showError(message: String) {
        reading = false
        refresh()
        statusView.text = getString(R.string.status_error, message)
    }

    private companion object {
        const val REQUEST_SHIZUKU = 1
    }
}

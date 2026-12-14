package im.hiroki.sucicheck

import android.content.Context
import android.os.Build
import im.hiroki.sucicheck.core.CardProbe
import im.hiroki.sucicheck.core.FileState
import im.hiroki.sucicheck.core.ProbeResult
import im.hiroki.sucicheck.core.Reason
import im.hiroki.sucicheck.core.Verdict

data class SlotInfo(val index: Int, val subId: Int?, val carrier: String, val plmn: String)

/** 一個卡槽的讀取結果：讀到了（result），或沒讀到（error，可能是空字串代表沒有卡）。 */
data class SlotOutcome(val slot: SlotInfo, val result: ProbeResult?, val error: String?)

/** 把讀卡結果寫成給人看的文字。 */
class ReportFormatter(private val context: Context) {

    fun title(slot: SlotInfo): String {
        val number = slot.index + 1
        if (slot.subId == null) return context.getString(R.string.slot_title, number)
        val plmn = formatPlmn(slot.plmn)
        return when {
            slot.carrier.isNotEmpty() && plmn.isNotEmpty() ->
                context.getString(R.string.slot_title_named, number, slot.carrier, plmn)
            slot.carrier.isNotEmpty() || plmn.isNotEmpty() ->
                context.getString(R.string.slot_title_short, number, slot.carrier + plmn)
            else -> context.getString(R.string.slot_title, number)
        }
    }

    fun verdict(outcome: SlotOutcome): String {
        val result = outcome.result ?: return context.getString(
            if (outcome.slot.subId == null) R.string.verdict_no_card else R.string.verdict_unknown,
        )
        return when (result.verdict) {
            Verdict.ENCRYPTED_BY_USIM, Verdict.ENCRYPTED_BY_ME ->
                context.getString(R.string.verdict_encrypted, schemeName(result.scheme ?: -1))
            Verdict.NOT_ENCRYPTED -> context.getString(R.string.verdict_not_encrypted)
            Verdict.UNKNOWN -> context.getString(R.string.verdict_unknown)
        }
    }

    fun explanation(outcome: SlotOutcome): String {
        val result = outcome.result
        if (result == null) {
            return if (outcome.slot.subId == null) context.getString(R.string.slot_empty)
            else context.getString(R.string.slot_open_failed, outcome.error.orEmpty())
        }
        return when (result.verdict) {
            Verdict.ENCRYPTED_BY_USIM -> context.getString(R.string.explain_by_usim)
            Verdict.ENCRYPTED_BY_ME -> context.getString(R.string.explain_by_me)
            else -> when (result.reason) {
                Reason.NO_5G_FILES -> context.getString(R.string.reason_no_5g_files)
                Reason.PRIVACY_SERVICE_OFF -> context.getString(R.string.reason_privacy_off)
                Reason.NULL_SCHEME -> context.getString(R.string.reason_null_scheme)
                Reason.NO_PUBLIC_KEY -> context.getString(R.string.reason_no_key)
                Reason.UST_UNREADABLE -> context.getString(R.string.reason_ust_unreadable, result.ustSw)
                Reason.GET_IDENTITY_FAILED ->
                    context.getString(R.string.reason_get_identity_failed, result.getIdentitySw.orEmpty())
                Reason.CALC_INFO_UNREADABLE ->
                    context.getString(R.string.reason_calc_info_unreadable, result.calcInfoSw)
                Reason.INCONSISTENT_SERVICES -> context.getString(R.string.reason_inconsistent_services)
                Reason.UNVERIFIED_SCHEME -> context.getString(R.string.reason_unverified_scheme, result.scheme ?: -1)
                Reason.INVALID_SCHEME_OUTPUT ->
                    context.getString(R.string.reason_invalid_output, schemeName(result.scheme ?: -1))
                Reason.KEY_MISMATCH -> context.getString(R.string.reason_key_mismatch, schemeName(result.scheme ?: -1))
                Reason.NONE -> ""
            }
        }
    }

    fun details(result: ProbeResult): String {
        val lines = ArrayList<String>()
        val ust = result.ust
        if (ust == null) {
            lines.add(context.getString(R.string.detail_ust_unreadable, result.ustSw))
        } else {
            lines.add(context.getString(R.string.detail_ust, ust.length / 2))
            for (number in CardProbe.SERVICES) {
                val state = context.getString(
                    if (result.services[number] == true) R.string.service_on else R.string.service_off,
                )
                lines.add("  " + context.getString(R.string.detail_service, number, SERVICE_NAMES[number], state))
            }
        }
        lines.add(context.getString(R.string.detail_df_5gs, fileState(result.df5gs, result.df5gsSw)))
        result.routingIndicator?.let { lines.add(context.getString(R.string.detail_routing_indicator, it)) }
        if (result.calcInfoState != FileState.NOT_CHECKED) {
            val info = result.calcInfo
            val text = when {
                result.calcInfoState == FileState.DENIED ->
                    context.getString(R.string.detail_calc_info_denied, result.calcInfoSw)
                info != null -> context.getString(
                    R.string.detail_calc_info_readable,
                    info.schemes.joinToString(" > ") { schemeName(it.scheme) }.ifEmpty { "-" },
                    info.keyIds.size,
                )
                else -> fileState(result.calcInfoState, result.calcInfoSw)
            }
            lines.add(context.getString(R.string.detail_calc_info, text))
        }
        val suci = result.suci
        if (suci != null) {
            val network = if (suci.mcc.isEmpty()) "NAI" else suci.mcc + "-" + suci.mnc
            lines.add(
                context.getString(
                    R.string.detail_get_identity,
                    schemeName(suci.scheme), suci.keyId, network, suci.outputLength,
                ),
            )
        } else if (result.getIdentitySw != null) {
            lines.add(context.getString(R.string.detail_get_identity_failed, result.getIdentitySw))
        }
        return lines.joinToString("\n")
    }

    /** 可以整段複製給別人看的報告。 */
    fun report(outcomes: List<SlotOutcome>, shizukuUid: Int): String {
        val text = StringBuilder()
        text.append("SUCI Check ").append(BuildConfig.VERSION_NAME)
            .append(" · ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(" · Android ").append(Build.VERSION.RELEASE)
            .append(" · Shizuku ").append(identityName(shizukuUid)).append('\n')
        for (outcome in outcomes) {
            text.append('\n').append(title(outcome.slot)).append('\n')
            text.append(verdict(outcome)).append('\n')
            explanation(outcome).takeIf { it.isNotEmpty() }?.let { text.append(it).append('\n') }
            val result = outcome.result ?: continue
            text.append('\n').append(details(result)).append('\n')
            text.append('\n').append(context.getString(R.string.report_raw)).append('\n')
            for (exchange in result.log) {
                text.append(exchange.command).append(" -> ").append(exchange.response).append('\n')
            }
        }
        text.append('\n').append(context.getString(R.string.footnote)).append('\n')
        return text.toString()
    }

    fun identityName(uid: Int): String = when (uid) {
        0 -> "root"
        2000 -> "adb"
        else -> "uid $uid"
    }

    private fun schemeName(scheme: Int): String = when (scheme) {
        0 -> context.getString(R.string.scheme_null)
        1 -> "Profile A"
        2 -> "Profile B"
        else -> context.getString(R.string.scheme_other, scheme)
    }

    private fun fileState(state: FileState, sw: String): String = when (state) {
        FileState.PRESENT -> context.getString(R.string.file_present)
        FileState.ABSENT -> context.getString(R.string.file_absent, sw)
        FileState.DENIED -> context.getString(R.string.file_denied, sw)
        FileState.ERROR -> context.getString(R.string.file_error, sw)
        FileState.NOT_CHECKED -> "-"
    }

    private fun formatPlmn(plmn: String): String =
        if (plmn.length >= 5) plmn.take(3) + "-" + plmn.drop(3) else plmn

    private companion object {
        // 3GPP TS 31.102 的服務名稱，照原文。
        val SERVICE_NAMES = mapOf(
            122 to "5GS Mobility Management Information",
            123 to "5G Security Parameters",
            124 to "Subscription identifier privacy support",
            125 to "SUCI calculation by the USIM",
        )
    }
}

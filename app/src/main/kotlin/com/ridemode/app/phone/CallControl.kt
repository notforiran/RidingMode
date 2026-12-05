package com.ridemode.app.phone

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.DiagEvent
import com.ridemode.app.diagnostics.DiagSink
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.diagnostics.Subsystem

data class SimSlot(
    val index: Int, // 0 = SIM 1, 1 = SIM 2
    val label: String,
    val accountHandle: PhoneAccountHandle?,
)

sealed interface CallOpResult {
    data object Success : CallOpResult
    data object NoPermission : CallOpResult
    data object Failed : CallOpResult
}

interface CallControl {
    fun availableSimSlots(): List<SimSlot>
    fun placeCall(number: String, simSlotIndex: Int?): CallOpResult
    fun acceptIncomingCall(): CallOpResult
    fun rejectIncomingCall(): CallOpResult
    fun endActiveCall(): CallOpResult
}

class AndroidCallControl(
    private val context: Context,
    private val diag: DiagSink,
    private val now: () -> Long = System::currentTimeMillis,
) : CallControl {

    private val telecom = context.getSystemService(TelecomManager::class.java)
    private val subManager = context.getSystemService(SubscriptionManager::class.java)

    private fun hasPerm(perm: String): Boolean =
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    override fun availableSimSlots(): List<SimSlot> {
        if (!hasPerm(Manifest.permission.READ_PHONE_STATE)) return emptyList()
        return try {
            val accounts = telecom.callCapablePhoneAccounts
            val subs = subManager?.activeSubscriptionInfoList ?: emptyList()
            accounts.mapIndexed { idx, handle ->
                val label = subs.getOrNull(idx)?.displayName?.toString()?.takeIf { it.isNotBlank() }
                    ?: "SIM ${idx + 1}"
                SimSlot(index = idx, label = label, accountHandle = handle)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @SuppressLint("MissingPermission")
    override fun placeCall(number: String, simSlotIndex: Int?): CallOpResult {
        if (!hasPerm(Manifest.permission.CALL_PHONE)) {
            diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.PERM_MISSING, Outcome.REJECTED))
            return CallOpResult.NoPermission
        }
        return try {
            val uri = Uri.fromParts("tel", number, null)
            val extras = Bundle()
            if (simSlotIndex != null && hasPerm(Manifest.permission.READ_PHONE_STATE)) {
                val handle = telecom.callCapablePhoneAccounts.getOrNull(simSlotIndex)
                if (handle != null) {
                    extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                }
            }
            telecom.placeCall(uri, extras)
            diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.CALL_PLACED))
            CallOpResult.Success
        } catch (_: Exception) {
            diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.CALL_PLACED, Outcome.ERROR))
            CallOpResult.Failed
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    override fun acceptIncomingCall(): CallOpResult {
        if (!hasPerm(Manifest.permission.ANSWER_PHONE_CALLS)) {
            diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.PERM_MISSING, Outcome.REJECTED))
            return CallOpResult.NoPermission
        }
        return try {
            telecom.acceptRingingCall()
            diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.CALL_ACCEPTED))
            CallOpResult.Success
        } catch (_: Exception) {
            diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.CALL_ACCEPTED, Outcome.ERROR))
            CallOpResult.Failed
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    override fun rejectIncomingCall(): CallOpResult {
        if (!hasPerm(Manifest.permission.ANSWER_PHONE_CALLS)) {
            diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.PERM_MISSING, Outcome.REJECTED))
            return CallOpResult.NoPermission
        }
        return try {
            val ok = telecom.endCall()
            diag.record(
                DiagEvent(
                    now(),
                    Subsystem.PHONE,
                    DiagCode.CALL_REJECTED,
                    if (ok) Outcome.OK else Outcome.ERROR,
                ),
            )
            if (ok) CallOpResult.Success else CallOpResult.Failed
        } catch (_: Exception) {
            diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.CALL_REJECTED, Outcome.ERROR))
            CallOpResult.Failed
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    override fun endActiveCall(): CallOpResult {
        if (!hasPerm(Manifest.permission.ANSWER_PHONE_CALLS)) {
            diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.PERM_MISSING, Outcome.REJECTED))
            return CallOpResult.NoPermission
        }
        return try {
            val ok = telecom.endCall()
            diag.record(
                DiagEvent(
                    now(),
                    Subsystem.PHONE,
                    if (ok) DiagCode.CALL_ENDED else DiagCode.CALL_END_FAILED,
                    if (ok) Outcome.OK else Outcome.ERROR,
                ),
            )
            if (ok) CallOpResult.Success else CallOpResult.Failed
        } catch (_: Exception) {
            diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.CALL_END_FAILED, Outcome.ERROR))
            CallOpResult.Failed
        }
    }
}

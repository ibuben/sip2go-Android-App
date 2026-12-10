package uz.ex.sip2go.call

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import uz.ex.sip2go.SipTgApp
import java.util.UUID

class IncomingCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val callId = intent.getStringExtra(IncomingCallNotifier.EXTRA_CALL_ID)?.let {
            runCatching { UUID.fromString(it) }.getOrNull()
        } ?: return
        val client = (context.applicationContext as SipTgApp).deviceClient
        // Act only on the call this notification was posted for. A stale
        // notification (an earlier call) must not answer, reject or hang up
        // whatever call happens to be current now; it is just removed.
        when (intent.action) {
            IncomingCallNotifier.ACTION_ACCEPT -> {
                if (client.isRingingCall(callId)) {
                    client.acceptCall()
                } else {
                    staleAction(context, intent.action, callId)
                }
            }
            IncomingCallNotifier.ACTION_REJECT -> {
                if (client.isRingingCall(callId)) {
                    client.rejectCall()
                    IncomingCallNotifier.dismiss(context)
                } else {
                    staleAction(context, intent.action, callId)
                }
            }
            IncomingCallNotifier.ACTION_HANGUP -> {
                if (client.isOngoingCall(callId)) {
                    client.hangupCall()
                } else {
                    Log.w(TAG, "Ignoring stale hangup for $callId")
                }
                uz.ex.sip2go.telecom.OngoingCallNotifier.dismiss(context)
            }
        }
    }

    private fun staleAction(context: Context, action: String?, callId: UUID) {
        Log.w(TAG, "Ignoring stale $action for $callId")
        if (!IncomingCallNotifier.isShowingAnyCall()) {
            IncomingCallNotifier.cancelNotification(context)
        }
    }

    companion object {
        private const val TAG = "IncomingCallReceiver"
    }
}

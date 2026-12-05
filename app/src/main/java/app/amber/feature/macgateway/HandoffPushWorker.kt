package app.amber.feature.macgateway

import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

/** Completes a validated data-only push after the FCM callback's short execution window. */
class HandoffPushWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params), KoinComponent {
    override suspend fun doWork(): Result {
        val gatewayId = inputData.getString(KEY_GATEWAY_ID) ?: return Result.failure()
        val deviceId = inputData.getString(KEY_DEVICE_ID) ?: return Result.failure()
        val handoffId = inputData.getString(KEY_HANDOFF_ID) ?: return Result.failure()
        val repository = get<MacGatewayRepository>()
        return try {
            repository.awaitReady()
            val generation = repository.connectionGeneration.value
            val connection = repository.state.value.connection
            if (connection?.gatewayId != gatewayId || connection.deviceId != deviceId) return Result.success()

            // The ID is only a hint. The authenticated inbox supplies contents and validates the recipient.
            val inbox = repository.pollCrossDeviceInbox(expectedGeneration = generation, fullSnapshot = true)
                ?: return retryOrFail()
            if (inbox.handoffs.none { it.id == handoffId }) return Result.success()
            val saved = get<CrossDeviceHandoffCoordinator>().ingestPushedHandoff(handoffId, generation)
            if (saved) Result.success() else retryOrFail()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Handoff wake failed (${error.javaClass.simpleName})")
            retryOrFail()
        }
    }

    private fun retryOrFail(): Result =
        if (runAttemptCount < 2) Result.retry() else Result.failure()

    companion object {
        private const val TAG = "HandoffPushWorker"
        private const val KEY_GATEWAY_ID = "gatewayId"
        private const val KEY_DEVICE_ID = "deviceId"
        private const val KEY_HANDOFF_ID = "handoffId"

        internal suspend fun enqueue(context: Context, gatewayId: String, deviceId: String, handoffId: String) {
            if (handoffId.length !in 1..128) return
            val builder = OneTimeWorkRequestBuilder<HandoffPushWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf(
                    KEY_GATEWAY_ID to gatewayId,
                    KEY_DEVICE_ID to deviceId,
                    KEY_HANDOFF_ID to handoffId,
                ))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
            val workName = "handoff-push/${Uri.encode(gatewayId)}/${Uri.encode(deviceId)}/${Uri.encode(handoffId)}"
            WorkManager.getInstance(context).enqueueUniqueWork(workName, ExistingWorkPolicy.KEEP, builder.build()).await()
        }
    }
}

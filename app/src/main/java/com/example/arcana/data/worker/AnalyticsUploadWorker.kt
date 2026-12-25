package com.example.arcana.data.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.arcana.core.analytics.AnalyticsEvent
import com.example.arcana.core.analytics.EventType
import com.example.arcana.data.local.dao.AnalyticsEventDao
import com.example.arcana.data.local.entity.AnalyticsEventEntity
import com.example.arcana.data.network.AnalyticsApiService
import com.example.arcana.data.network.BatchUploadRequest
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import io.ktor.client.plugins.ResponseException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.IOException
import java.nio.channels.UnresolvedAddressException
import java.util.concurrent.TimeUnit

/**
 * Uploads the pending analytics events, [BATCH_SIZE] at a time and at most [MAX_BATCHES_PER_RUN]
 * batches per run; anything beyond that waits for the next interval.
 *
 * - Temporary failure (offline, timeout, HTTP 408, 429 or 5xx): the run stops and is retried with
 *   WorkManager's backoff, up to [MAX_RUN_RETRIES] times, then at the next interval. The events are
 *   not to blame, so no attempt is counted.
 * - Permanent failure (any other HTTP error, an unreadable response, an event the server rejects or
 *   that cannot be decoded): one attempt is counted for the events concerned and the run goes on with
 *   the others. An event is deleted after [MAX_RETRY_ATTEMPTS] attempts.
 */
@HiltWorker
class AnalyticsUploadWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParams: WorkerParameters,
    private val analyticsEventDao: AnalyticsEventDao,
    private val analyticsApiService: AnalyticsApiService,
    private val json: Json
) : CoroutineWorker(context, workerParams) {

    private enum class Outcome { ACCEPTED, REJECTED, UNAVAILABLE }

    override suspend fun doWork(): Result {
        val run = System.currentTimeMillis()
        var outcome = Outcome.ACCEPTED
        var batches = 0
        var pending = analyticsEventDao.getPendingEvents(BATCH_SIZE, run)

        while (pending.isNotEmpty() && outcome != Outcome.UNAVAILABLE && batches++ < MAX_BATCHES_PER_RUN) {
            val batchOutcome = uploadBatch(pending, run)
            if (batchOutcome != Outcome.ACCEPTED) outcome = batchOutcome
            pending = analyticsEventDao.getPendingEvents(BATCH_SIZE, run)
        }
        cleanUp()

        return when {
            outcome == Outcome.ACCEPTED -> Result.success()
            outcome == Outcome.UNAVAILABLE && runAttemptCount < MAX_RUN_RETRIES -> Result.retry()
            else -> Result.failure()
        }
    }

    /** Every event passed in ends up uploaded or counted, unless the server is [Outcome.UNAVAILABLE]. */
    private suspend fun uploadBatch(pending: List<AnalyticsEventEntity>, run: Long): Outcome {
        val events = pending.mapNotNull(::decode)
        val undecodable = pending.map { it.eventId } - events.map { it.eventId }.toSet()
        countAttempt(undecodable, run)
        if (events.isEmpty()) return Outcome.ACCEPTED

        val eventIds = events.map { it.eventId }
        val response = try {
            analyticsApiService.uploadEvents(
                BatchUploadRequest(events = events, deviceId = events.first().deviceInfo.deviceId)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e.isTemporary()) {
                Timber.w(e, "Analytics upload postponed")
                return Outcome.UNAVAILABLE
            }
            Timber.e(e, "Analytics upload rejected")
            countAttempt(eventIds, run)
            return Outcome.REJECTED
        }

        if (!response.success) {
            Timber.e("Analytics upload rejected: ${response.message}")
            countAttempt(eventIds, run)
            return Outcome.REJECTED
        }
        val (failed, uploaded) = eventIds.partition { it in response.failedEventIds }
        // The server has these events: record that even if the run is being stopped
        withContext(NonCancellable) {
            analyticsEventDao.markAsUploaded(uploaded)
            countAttempt(failed, run)
        }
        Timber.d("Uploaded ${uploaded.size} analytics events, ${failed.size} rejected")
        return Outcome.ACCEPTED
    }

    private fun decode(entity: AnalyticsEventEntity): AnalyticsEvent? = try {
        AnalyticsEvent(
            eventId = entity.eventId,
            eventType = EventType.valueOf(entity.eventType),
            eventName = entity.eventName,
            timestamp = entity.timestamp,
            sessionId = entity.sessionId,
            userId = entity.userId,
            screenName = entity.screenName,
            params = json.decodeFromString(entity.params),
            deviceInfo = json.decodeFromString(entity.deviceInfo),
            appInfo = json.decodeFromString(entity.appInfo)
        )
    } catch (e: IllegalArgumentException) { // includes SerializationException
        Timber.e(e, "Analytics event ${entity.eventId} cannot be decoded")
        null
    }

    private suspend fun countAttempt(eventIds: List<String>, run: Long) {
        if (eventIds.isNotEmpty()) analyticsEventDao.incrementUploadAttempts(eventIds, run)
    }

    private suspend fun cleanUp() {
        val retentionLimit = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(EVENT_RETENTION_DAYS)
        val deleted = analyticsEventDao.deleteOldUploadedEvents(retentionLimit) +
            analyticsEventDao.deleteFailedEvents(MAX_RETRY_ATTEMPTS) +
            analyticsEventDao.trimTo(AnalyticsEventDao.MAX_STORED_EVENTS)
        if (deleted > 0) Timber.d("Deleted $deleted old, rejected or surplus analytics events")
    }

    private fun Exception.isTemporary(): Boolean = when (this) {
        is ResponseException -> response.status.let {
            it.value >= HttpStatusCode.InternalServerError.value ||
                it == HttpStatusCode.RequestTimeout ||
                it == HttpStatusCode.TooManyRequests
        }
        is IOException, is UnresolvedAddressException -> true
        else -> false
    }

    companion object {
        const val WORK_NAME = "analytics_upload_worker"
        const val BATCH_SIZE = 100

        /** Enough for a full table, so the limit only matters if the queue never gets shorter */
        const val MAX_BATCHES_PER_RUN = AnalyticsEventDao.MAX_STORED_EVENTS / BATCH_SIZE
        const val MAX_RETRY_ATTEMPTS = 5
        const val MAX_RUN_RETRIES = 3
        private const val EVENT_RETENTION_DAYS = 7L
    }
}

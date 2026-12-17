/*
 * VoIP.ms SMS
 * Copyright (C) 2026 VoIP.ms SMS contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.kourlas.voipms_sms.notifications.services

import android.util.Log
import net.kourlas.voipms_sms.notifications.Notifications
import net.kourlas.voipms_sms.notifications.workers.NotificationsRegistrationWorker
import net.kourlas.voipms_sms.sms.workers.SyncWorker
import net.kourlas.voipms_sms.utils.getUnifiedPushEndpoint
import net.kourlas.voipms_sms.utils.setUnifiedPushEndpoint
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

private const val TAG = "UnifiedPushService"

/**
 * Receives UnifiedPush events from the distributor (the ntfy app).
 */
class UnifiedPushService : PushService() {
    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        // Point the VoIP.ms callbacks at the endpoint if it changed
        if (endpoint.url != getUnifiedPushEndpoint(applicationContext)) {
            setUnifiedPushEndpoint(applicationContext, endpoint.url)
            NotificationsRegistrationWorker.registerForPushNotifications(
                applicationContext
            )
        }
    }

    override fun onMessage(message: PushMessage, instance: String) {
        // The content does not matter: a push means VoIP.ms has a new message
        if (Notifications.getInstance(application).getNotificationsEnabled()) {
            SyncWorker.performPartialSynchronization(applicationContext)
        }
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        Log.w(TAG, "UnifiedPush registration failed: $reason")
    }

    override fun onUnregistered(instance: String) {
        setUnifiedPushEndpoint(applicationContext, null)
    }
}

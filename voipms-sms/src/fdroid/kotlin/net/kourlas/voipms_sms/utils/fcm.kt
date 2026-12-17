/*
 * VoIP.ms SMS
 * Copyright (C) 2017-2021 Michael Kourlas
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

package net.kourlas.voipms_sms.utils

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.fragment.app.FragmentActivity
import net.kourlas.voipms_sms.BuildConfig
import net.kourlas.voipms_sms.R
import net.kourlas.voipms_sms.notifications.Notifications
import net.kourlas.voipms_sms.notifications.workers.NotificationsRegistrationWorker
import net.kourlas.voipms_sms.preferences.didsConfigured
import net.kourlas.voipms_sms.preferences.setSetupCompletedForVersion
import org.unifiedpush.android.connector.data.ResolvedDistributor
import org.unifiedpush.android.connector.UnifiedPush

/*
 * Push notifications for F-Droid builds, using UnifiedPush instead of
 * Firebase Cloud Messaging.
 *
 * The app registers with a UnifiedPush distributor (the ntfy app), which
 * gives it a URL. That URL, adapted so that a GET request publishes to it, is
 * registered with VoIP.ms as each DID's SMS URL callback. When a message
 * arrives, VoIP.ms calls the URL, ntfy wakes the app, and the app syncs.
 */

private const val TAG = "UnifiedPush"

/** Package name of the ntfy app, the only distributor this supports. */
private const val NTFY_PACKAGE = "io.heckel.ntfy"

private const val PREFERENCES_NAME = "unifiedpush"
private const val PREFERENCE_ENDPOINT = "endpoint"

fun getInstallationId(): String {
    return "Not supported"
}

fun getUnifiedPushEndpoint(context: Context): String? =
    context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        .getString(PREFERENCE_ENDPOINT, null)

fun setUnifiedPushEndpoint(context: Context, endpoint: String?) =
    context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        .edit { putString(PREFERENCE_ENDPOINT, endpoint) }

/**
 * Gets the URL that VoIP.ms should call when a DID receives a message, or
 * null if there is none.
 *
 * VoIP.ms calls it with GET, but a UnifiedPush endpoint expects a POST. An
 * ntfy endpoint looks like https://ntfy.sh/upXXXX?up=1, and ntfy also accepts
 * a publish by GET at https://ntfy.sh/upXXXX/publish, so only ntfy is
 * supported. The message content does not matter: any push makes the app
 * sync.
 */
fun getPushCallbackUrl(context: Context): String? {
    val endpoint = getUnifiedPushEndpoint(context) ?: return null
    val distributor = UnifiedPush.getAckDistributor(context)
    if (distributor != NTFY_PACKAGE) {
        Log.w(TAG, "Distributor $distributor cannot receive GET callbacks")
        return null
    }
    return endpoint.toUri().buildUpon()
        .clearQuery()
        .appendPath("publish")
        .appendQueryParameter("message", "sync")
        .build()
        .toString()
}

/**
 * Uses the chosen distributor or, if none has been chosen, the default one if
 * using it needs no choice from the user.
 *
 * @return Whether there is a distributor to register with.
 */
private fun useDistributorWithoutUi(context: Context): Boolean {
    if (UnifiedPush.getAckDistributor(context) != null) {
        return true
    }
    val resolved = UnifiedPush.resolveDefaultDistributor(context)
    if (resolved is ResolvedDistributor.Found) {
        UnifiedPush.saveDistributor(context, resolved.packageName)
        return true
    }
    return false
}

/**
 * Renews the UnifiedPush registration, starting one if ntfy is installed.
 * Called at startup and when DIDs change. A new endpoint is registered with
 * VoIP.ms by UnifiedPushService.
 *
 * Unlike Firebase topics, the registration does not depend on the DIDs:
 * VoIP.ms callbacks for new DIDs are set by [enablePushNotifications].
 */
fun subscribeToDidTopics(context: Context) {
    if (!didsConfigured(context)
        || !Notifications.getInstance(context).getNotificationsEnabled()
    ) {
        return
    }
    if (useDistributorWithoutUi(context)) {
        UnifiedPush.register(context)
    }
}

fun enablePushNotifications(
    context: Context,
    activityToShowError: FragmentActivity? = null
) {
    // Check if DIDs are configured and that notifications are enabled,
    // and silently quit if not
    if (!didsConfigured(context)
        || !Notifications.getInstance(context).getNotificationsEnabled()
    ) {
        setSetupCompletedForVersion(context, BuildConfig.VERSION_CODE.toLong())
        return
    }

    val onDistributor = { success: Boolean ->
        if (success) {
            // Registering makes the distributor send an endpoint. A new one is
            // registered with VoIP.ms by UnifiedPushService; if it is the one
            // we already have, register it again here, since the DIDs may
            // have changed.
            UnifiedPush.register(context)
            if (getUnifiedPushEndpoint(context) != null) {
                NotificationsRegistrationWorker.registerForPushNotifications(
                    context
                )
            }
        } else {
            if (activityToShowError != null) {
                showSnackbar(
                    activityToShowError, R.id.coordinator_layout,
                    activityToShowError.getString(
                        R.string.push_notifications_fail_unifiedpush
                    )
                )
            }
            setSetupCompletedForVersion(
                context,
                BuildConfig.VERSION_CODE.toLong()
            )
        }
    }

    if (activityToShowError != null) {
        // May ask the user to pick a distributor
        UnifiedPush.tryUseCurrentOrDefaultDistributor(
            activityToShowError,
            onDistributor
        )
    } else if (useDistributorWithoutUi(context)) {
        onDistributor(true)
    }
}

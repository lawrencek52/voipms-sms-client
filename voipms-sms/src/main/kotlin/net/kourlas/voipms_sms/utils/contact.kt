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
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.telephony.PhoneNumberUtils
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.core.net.toUri
import net.kourlas.voipms_sms.BuildConfig
import net.kourlas.voipms_sms.R
import net.kourlas.voipms_sms.demo.getNewConversationContacts
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "Contact"

/**
 * The result of looking up a phone number in the Android contacts provider.
 * Both fields are null if the number does not belong to a contact.
 */
private data class ContactLookupResult(
    val name: String?,
    val photoUri: String?
)

/**
 * Process-wide cache of contact lookups by phone number. Unlike the
 * per-caller caches, this also remembers numbers that do not belong to any
 * contact, which are most of the numbers in a large message history; without
 * that, every refresh of the conversations list repeats a contacts provider
 * query for each of them.
 *
 * The cache is cleared whenever the contacts provider reports a change.
 */
private object ContactLookupCache {
    private val results = ConcurrentHashMap<String, ContactLookupResult>()

    @Volatile
    private var observerRegistered = false

    // Incremented on every contacts change, so that a lookup that was in
    // progress during a change does not cache its possibly stale result
    @Volatile
    var generation = 0L
        private set

    // Every phone number in the contacts provider, loaded with one query the
    // first time a number is not in the cache
    @Volatile
    private var index: ContactIndex? = null

    fun get(phoneNumber: String): ContactLookupResult? = results[phoneNumber]

    /**
     * Returns the index of all contact phone numbers, loading it if needed,
     * or null if it could not be loaded.
     *
     * @throws SecurityException If the app does not have the contacts
     * permission.
     */
    fun getIndex(context: Context): ContactIndex? {
        index?.let { return it }
        val lookupGeneration = generation
        val newIndex = ContactIndex.load(context) ?: return null
        if (ensureObserverRegistered(context)) {
            synchronized(this) {
                if (lookupGeneration == generation) {
                    index = newIndex
                }
            }
        }
        return newIndex
    }

    /**
     * Stores a lookup result. The result is only cached once a contacts
     * observer is registered, so that cached results can never go stale.
     */
    fun put(
        context: Context,
        phoneNumber: String,
        result: ContactLookupResult,
        lookupGeneration: Long
    ) {
        if (ensureObserverRegistered(context)) {
            synchronized(this) {
                if (lookupGeneration == generation) {
                    results[phoneNumber] = result
                }
            }
        }
    }

    private fun ensureObserverRegistered(context: Context): Boolean {
        if (observerRegistered) {
            return true
        }
        synchronized(this) {
            if (observerRegistered) {
                return true
            }
            try {
                context.applicationContext.contentResolver
                    .registerContentObserver(
                        ContactsContract.AUTHORITY_URI,
                        true,
                        object : ContentObserver(
                            Handler(Looper.getMainLooper())
                        ) {
                            override fun onChange(selfChange: Boolean) {
                                synchronized(this@ContactLookupCache) {
                                    generation++
                                    results.clear()
                                    index = null
                                }
                            }
                        })
                observerRegistered = true
            } catch (e: Exception) {
                // Without an observer we cannot tell when the cache is stale,
                // so we do not cache anything.
                Log.w(TAG, "Failed to register contacts observer", e)
            }
            return observerRegistered
        }
    }
}

/**
 * All phone numbers in the contacts provider, grouped by their last seven
 * digits (the same "minimum match" the provider's PhoneLookup uses), so that
 * a number can be matched without a contacts provider query per number.
 */
private class ContactIndex(
    private val numbersByMinMatch: Map<String, List<Pair<String, ContactLookupResult>>>
) {
    /**
     * Finds the contact with the specified phone number, comparing candidates
     * with the same loose rules as PhoneLookup.
     */
    fun find(context: Context, phoneNumber: String): ContactLookupResult {
        val key = minMatchKey(phoneNumber) ?: return NO_CONTACT
        for ((number, result) in numbersByMinMatch[key].orEmpty()) {
            if (PhoneNumberUtils.compare(context, number, phoneNumber)) {
                return result
            }
        }
        return NO_CONTACT
    }

    companion object {
        val NO_CONTACT = ContactLookupResult(null, null)

        private fun minMatchKey(phoneNumber: String): String? =
            phoneNumber.filter { it.isDigit() }.takeLast(7).ifEmpty { null }

        /**
         * Loads every contact phone number with a single query.
         *
         * @return Null if the contacts provider is unavailable.
         * @throws SecurityException If the app does not have the contacts
         * permission.
         */
        fun load(context: Context): ContactIndex? {
            val numbers =
                HashMap<String, MutableList<Pair<String, ContactLookupResult>>>()
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI
                ),
                null, null, null
            )?.use { cursor ->
                val numberColumn = cursor.getColumnIndexOrThrow(
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                )
                val nameColumn = cursor.getColumnIndexOrThrow(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
                )
                val photoColumn = cursor.getColumnIndexOrThrow(
                    ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI
                )
                while (cursor.moveToNext()) {
                    val number = cursor.getString(numberColumn) ?: continue
                    val key = minMatchKey(number) ?: continue
                    numbers.getOrPut(key) { mutableListOf() }.add(
                        number to ContactLookupResult(
                            cursor.getString(nameColumn),
                            cursor.getString(photoColumn)
                        )
                    )
                }
            } ?: return null
            return ContactIndex(numbers)
        }
    }
}

/**
 * Looks up the name and photo URI of the contact with the specified phone
 * number, using the process-wide cache and index of contact phone numbers.
 *
 * @throws SecurityException If the app does not have the contacts
 * permission. Nothing is cached in this case.
 */
private fun lookupContact(
    context: Context,
    phoneNumber: String
): ContactLookupResult {
    ContactLookupCache.get(phoneNumber)?.let { return it }
    val generation = ContactLookupCache.generation

    ContactLookupCache.getIndex(context)?.let { index ->
        val result = index.find(context, phoneNumber)
        ContactLookupCache.put(context, phoneNumber, result, generation)
        return result
    }

    // Fall back to querying the contacts provider for this number alone
    val uri = Uri.withAppendedPath(
        ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
        Uri.encode(phoneNumber)
    )
    val result = context.contentResolver.query(
        uri,
        arrayOf(
            ContactsContract.PhoneLookup._ID,
            ContactsContract.PhoneLookup.DISPLAY_NAME,
            ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI
        ),
        null, null, null
    )?.use { cursor ->
        if (cursor.moveToFirst()) {
            ContactLookupResult(
                cursor.getString(
                    cursor.getColumnIndexOrThrow(
                        ContactsContract.PhoneLookup.DISPLAY_NAME
                    )
                ),
                cursor.getString(
                    cursor.getColumnIndexOrThrow(
                        ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI
                    )
                )
            )
        } else {
            ContactLookupResult(null, null)
        }
    } ?: return ContactLookupResult(null, null)

    ContactLookupCache.put(context, phoneNumber, result, generation)
    return result
}

/**
 * Gets the name of a contact from the Android contacts provider, given a
 * phone number.
 */
fun getContactName(
    context: Context, phoneNumber: String,
    contactNameCache: MutableMap<String, String>? = null
): String? {
    try {
        if (contactNameCache != null && phoneNumber in contactNameCache) {
            return contactNameCache[phoneNumber]
        }
        if (BuildConfig.IS_DEMO) {
            for (contactItem in getNewConversationContacts(context)) {
                if (contactItem.primaryPhoneNumber == phoneNumber) {
                    return contactItem.name
                }
            }
            return null
        }

        val name = lookupContact(context, phoneNumber).name
        if (contactNameCache != null && name != null) {
            contactNameCache[phoneNumber] = name
        }
        return name
    } catch (_: SecurityException) {
        // The app does not have the contacts permission.
        return null
    } catch (e: Exception) {
        Log.e(TAG, "Failed to get contact name", e)
        return null
    }
}

/**
 * Gets the photo bitmap corresponding to the specified name and phone number
 * using the specified context. Provides a generic image if there is no photo
 * available. Uses the specified cache if one is provided.
 */
fun getContactPhotoBitmap(
    context: Context,
    name: String?,
    phoneNumber: String,
    size: Int,
    contactBitmapCache: MutableMap<String, Bitmap>? = null
): Bitmap {
    // Attempt to provide a contact photo.
    try {
        val cachedBitmap = contactBitmapCache?.get(phoneNumber)
        if (cachedBitmap != null) {
            return cachedBitmap
        }

        val photoUri = getContactPhotoUri(context, phoneNumber)
        if (photoUri != null) {
            val bitmap = getBitmapFromUri(context, photoUri.toUri(), size)
            if (bitmap != null) {
                if (contactBitmapCache != null) {
                    contactBitmapCache[phoneNumber] = bitmap
                }
                return bitmap
            }
        }
    } catch (_: SecurityException) {
        // The app does not have the contacts permission.
    } catch (e: Exception) {
        Log.e(TAG, "Failed to get contact photo", e)
    }

    return getGenericContactPhotoBitmap(context, name, phoneNumber, size)
}

/**
 * Retrieves a generic contact photo bitmap corresponding to the specified name
 * and phone number using the specified context.
 */
fun getGenericContactPhotoBitmap(
    context: Context,
    name: String?,
    phoneNumber: String,
    size: Int
): Bitmap {
    val bitmap = createBitmap(size, size)
    bitmap.eraseColor(getMaterialDesignColour(getDigitsOfString(phoneNumber)))
    val canvas = Canvas(bitmap)

    val initial = getContactInitial(name)
    if (initial[0].isLetter()) {
        val paint = Paint()
        paint.color = Color.WHITE
        paint.typeface = Typeface.SANS_SERIF
        paint.textSize = size.toFloat() / 2
        paint.textAlign = Paint.Align.LEFT

        val textBounds = Rect()
        paint.getTextBounds(initial, 0, 1, textBounds)
        val x = canvas.width / 2f - textBounds.width() / 2f - textBounds.left
        val y =
            canvas.height / 2f + textBounds.height() / 2f - textBounds.bottom
        canvas.drawText(initial, x, y, paint)
    } else {
        val iconDrawable = ContextCompat.getDrawable(
            context,
            R.drawable.ic_account_circle_inverted_toolbar_24dp
        ) ?: return bitmap
        iconDrawable.setBounds(0, 0, size, size)
        iconDrawable.draw(canvas)
    }

    return bitmap
}

/**
 * Gets an adaptive bitmap corresponding to the specified phone number using the
 * specified context. Provides a generic image if there is no photo available.
 * Uses the specified cache if one is provided.
 */
fun getContactPhotoAdaptiveBitmap(
    context: Context,
    name: String?,
    phoneNumber: String,
    contactBitmapCache: MutableMap<String, Bitmap>? = null
): Bitmap {
    val bitmap = getContactPhotoBitmap(
        context,
        name,
        phoneNumber,
        context.resources.getDimensionPixelSize(
            R.dimen.adaptive_icon_drawable_inner
        ),
        contactBitmapCache
    )
    val adaptiveBitmap = createBitmap(
        context.resources.getDimensionPixelSize(
            R.dimen.adaptive_icon_drawable_outer
        ), context.resources.getDimensionPixelSize(
            R.dimen.adaptive_icon_drawable_outer
        )
    )
    adaptiveBitmap.eraseColor(Color.TRANSPARENT)
    val adaptiveCanvas = Canvas(adaptiveBitmap)
    val left = (adaptiveBitmap.width - bitmap.width) / 2f
    val top = (adaptiveBitmap.height - bitmap.height) / 2f
    adaptiveCanvas.drawBitmap(bitmap, left, top, null)
    return adaptiveBitmap
}

/**
 * Gets the photo URI corresponding to the specified phone number using the
 * specified context. Uses the specified cache if one is provided.
 */
fun getContactPhotoUri(
    context: Context,
    phoneNumber: String,
    contactPhotoUriCache: MutableMap<String, String>? = null
): String? {
    try {
        if (contactPhotoUriCache != null && phoneNumber in contactPhotoUriCache) {
            return contactPhotoUriCache[phoneNumber]
        }

        val photoUri = lookupContact(context, phoneNumber).photoUri
        if (photoUri != null && contactPhotoUriCache != null) {
            contactPhotoUriCache[phoneNumber] = photoUri
        }
        return photoUri
    } catch (_: SecurityException) {
        // The app does not have the contacts permission.
        return null
    } catch (e: Exception) {
        Log.e(TAG, "Failed to get contact photo URI", e)
        return null
    }
}

/**
 * Gets a URI pointing to a contact's photo, given the URI for that contact.
 */
fun getContactPhotoUri(
    context: Context,
    uri: Uri,
    contactPhotoUriCache: MutableMap<Uri, String>? = null
): String? {
    try {
        if (contactPhotoUriCache != null && uri in contactPhotoUriCache) {
            return contactPhotoUriCache[uri]
        }

        val cursor = context.contentResolver.query(
            uri, arrayOf(
                ContactsContract.PhoneLookup._ID,
                ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI
            ),
            null, null, null
        )
        if (cursor != null) {
            if (cursor.moveToFirst()) {
                val photoUri = cursor.getString(
                    cursor.getColumnIndexOrThrow(
                        ContactsContract.Contacts.PHOTO_THUMBNAIL_URI
                    )
                )
                cursor.close()
                if (contactPhotoUriCache != null) {
                    contactPhotoUriCache[uri] = photoUri
                }
                return photoUri
            } else {
                cursor.close()
            }
        }
        return null
    } catch (_: SecurityException) {
        // The app does not have the contacts permission.
        return null
    } catch (e: Exception) {
        Log.e(TAG, "Failed to get contact photo URI", e)
        return null
    }
}

/**
 * Retrieves a bitmap from the specified URI using the specified context.
 * Ensures that the bitmap is roughly the same size as the contact photo badge
 * control.
 *
 * Adapted from https://developer.android.com/topic/performance/graphics/load-bitmap.html.
 * This code is therefore licensed under the Apache 2.0 license and is
 * copyrighted by Google.
 */
fun getBitmapFromUri(context: Context, uri: Uri, size: Int): Bitmap? {
    try {
        val options = BitmapFactory.Options()
        options.inJustDecodeBounds = true
        BitmapFactory.decodeStream(
            context.contentResolver.openInputStream(uri),
            null, options
        )

        options.inJustDecodeBounds = false
        options.inSampleSize = calculateInSampleSize(options, size, size)
        val bitmap = BitmapFactory.decodeStream(
            context.contentResolver.openInputStream(uri), null, options
        )
            ?: return null
        return bitmap.scale(size, size)
    } catch (_: SecurityException) {
        // The app does not have the contacts permission.
        return null
    } catch (e: Exception) {
        Log.e(TAG, "Failed to decode contact photo", e)
        return null
    }
}

/**
 * Calculates the inSampleSize required to ensure that the bitmap whose raw
 * dimensions are contained in the specified options is decoded at roughly
 * the specified width and height.
 *
 * Adapted from https://developer.android.com/topic/performance/graphics/load-bitmap.html.
 * This code is therefore licensed under the Apache 2.0 license and is
 * copyrighted by Google.
 */
fun calculateInSampleSize(
    options: BitmapFactory.Options,
    reqWidth: Int, reqHeight: Int
): Int {
    // Raw height and width of image
    val height = options.outHeight
    val width = options.outWidth
    var inSampleSize = 1

    if (height > reqHeight || width > reqWidth) {
        val halfHeight = height / 2
        val halfWidth = width / 2

        // Calculate the largest inSampleSize value that is a power of 2 and
        // keeps both height and width larger than the requested height and
        // width
        while (halfHeight / inSampleSize >= reqHeight
            && halfWidth / inSampleSize >= reqWidth
        ) {
            inSampleSize *= 2
        }
    }

    return inSampleSize
}

/**
 * Gets the initial corresponding to the specified name.
 */
fun getContactInitial(name: String?): String =
    name?.uppercase(Locale.getDefault())?.getOrNull(0)?.let {
        when {
            it.isLetter() -> it.toString()
            it.isDigit() -> "#"
            else -> null
        }
    } ?: "…"

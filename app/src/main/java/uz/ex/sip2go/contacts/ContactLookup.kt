package uz.ex.sip2go.contacts

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.Manifest
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.ContactsContract.PhoneLookup
import android.util.Log
import androidx.core.content.ContextCompat

object ContactLookup {
    private const val TAG = "ContactLookup"

    /** Digits compared when one number is the other with a country/area code. */
    private const val MIN_SUFFIX_DIGITS = 7

    fun lookup(context: Context, rawNumber: String): ContactMatch? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        val number = rawNumber.trim()
        if (number.isEmpty()) return null
        val digits = digitsOnly(number)
        if (digits.isEmpty()) return null

        index(context).find(digits)?.let { return it }
        // Android's own matcher knows country-specific formats the digit
        // index may miss; one indexed query, only for unknown numbers.
        if (digits.length >= MIN_SUFFIX_DIGITS) {
            lookupDirect(context, number)?.let { return it }
        }
        return null
    }

    /**
     * In-memory index of all contact numbers, built once and rebuilt only when
     * the address book changes. Before, every call scanned every phone number
     * in the address book.
     */
    internal class Index(entries: List<Entry>) {
        class Entry(val digits: String, val match: ContactMatch)

        private val exact = HashMap<String, ContactMatch>()
        private val bySuffix = HashMap<String, MutableList<Entry>>()

        init {
            for (e in entries) {
                exact.putIfAbsent(e.digits, e.match)
                if (e.digits.length >= MIN_SUFFIX_DIGITS) {
                    bySuffix.getOrPut(e.digits.takeLast(MIN_SUFFIX_DIGITS)) { mutableListOf() }.add(e)
                }
            }
        }

        fun find(digits: String): ContactMatch? {
            exact[digits]?.let { return it }
            if (digits.length < MIN_SUFFIX_DIGITS) return null
            // Same number written with and without the country/area code, in
            // either direction: "+998 90 123 45 67" vs "90 123 45 67".
            return bySuffix[digits.takeLast(MIN_SUFFIX_DIGITS)]
                ?.firstOrNull { it.digits.endsWith(digits) || digits.endsWith(it.digits) }
                ?.match
        }
    }

    @Volatile
    private var cachedIndex: Index? = null

    @Volatile
    private var observerRegistered = false

    private fun index(context: Context): Index {
        cachedIndex?.let { return it }
        synchronized(this) {
            cachedIndex?.let { return it }
            registerObserver(context)
            val built = Index(readAllNumbers(context))
            cachedIndex = built
            return built
        }
    }

    private fun registerObserver(context: Context) {
        if (observerRegistered) return
        runCatching {
            context.applicationContext.contentResolver.registerContentObserver(
                ContactsContract.Contacts.CONTENT_URI,
                true,
                object : ContentObserver(Handler(Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) {
                        cachedIndex = null
                    }
                },
            )
            observerRegistered = true
        }.onFailure { Log.w(TAG, "Contacts observer not registered", it) }
    }

    private fun readAllNumbers(context: Context): List<Index.Entry> {
        val entries = mutableListOf<Index.Entry>()
        runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                ),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val digits = digitsOnly(cursor.getString(2) ?: continue)
                    val name = cursor.getString(1)?.takeIf { it.isNotBlank() } ?: continue
                    if (digits.isEmpty()) continue
                    entries += Index.Entry(digits, ContactMatch(name, cursor.getLong(0)))
                }
            }
        }.onFailure { Log.w(TAG, "Reading contacts failed", it) }
        return entries
    }

    fun lookupName(context: Context, rawNumber: String): String? = lookup(context, rawNumber)?.name

    fun loadContactPhoto(context: Context, contactId: Long): Bitmap? {
        if (contactId <= 0L) return null
        val resolver = context.contentResolver

        try {
            val displayPhotoUri = ContentUris.withAppendedId(
                ContactsContract.DisplayPhoto.CONTENT_URI,
                contactId,
            )
            resolver.openInputStream(displayPhotoUri)?.use { stream ->
                BitmapFactory.decodeStream(stream)?.let { return it }
            }
        } catch (e: Exception) {
            Log.d(TAG, "DisplayPhoto failed for $contactId: ${e.message}")
        }

        try {
            val contactUri = ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, contactId)
            for (preferHighres in listOf(true, false)) {
                ContactsContract.Contacts.openContactPhotoInputStream(
                    resolver,
                    contactUri,
                    preferHighres,
                )?.use { stream ->
                    BitmapFactory.decodeStream(stream)?.let { return it }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "openContactPhotoInputStream failed for $contactId: ${e.message}")
        }

        try {
            val contactUri = ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, contactId)
            resolver.query(
                contactUri,
                arrayOf(ContactsContract.Contacts.PHOTO_URI),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val photoUri = cursor.getString(0)?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
                    if (photoUri != null) {
                        resolver.openInputStream(photoUri)?.use { stream ->
                            BitmapFactory.decodeStream(stream)?.let { return it }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "PHOTO_URI load failed for $contactId: ${e.message}")
        }

        return null
    }

    private fun lookupDirect(context: Context, number: String): ContactMatch? {
        val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        context.contentResolver.query(
            uri,
            arrayOf(
                PhoneLookup.DISPLAY_NAME,
                PhoneLookup._ID,
            ),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getString(0)?.takeIf { it.isNotBlank() } ?: return null
                val contactId = cursor.getLong(1)
                if (contactId <= 0L) return null
                return ContactMatch(name = name, contactId = contactId)
            }
        }
        return null
    }

    fun digitsOnly(value: String): String = value.filter { it.isDigit() }

    fun loadContacts(context: Context): List<PhoneContact> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.SORT_KEY_PRIMARY,
        )
        val seen = mutableSetOf<String>()
        val contacts = mutableListOf<PhoneContact>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            projection,
            null,
            null,
            ContactsContract.CommonDataKinds.Phone.SORT_KEY_PRIMARY,
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
            val nameIdx = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numIdx = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameIdx)?.trim().orEmpty()
                val number = cursor.getString(numIdx)?.trim().orEmpty()
                if (name.isEmpty() || number.isEmpty()) continue
                val contactId = cursor.getLong(idIdx)
                val key = "$contactId:$number"
                if (!seen.add(key)) continue
                contacts.add(
                    PhoneContact(
                        id = contactId,
                        name = name,
                        number = number,
                        normalizedDigits = digitsOnly(number),
                    ),
                )
            }
        }
        return contacts
    }

    fun initials(label: String): String {
        return label.trim().split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
            .take(2)
            .joinToString("") { part -> part.first().uppercaseChar().toString() }
            .ifEmpty { "?" }
    }
}

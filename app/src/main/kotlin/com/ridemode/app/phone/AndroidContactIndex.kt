package com.ridemode.app.phone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import com.ridemode.app.core.GrammarBuilder
import com.ridemode.app.core.TextFormatters

interface ContactIndex {
    fun loadContacts(): List<ContactEntry>
    fun lookupLatinNameByNumber(number: String, aliases: Map<String, String> = emptyMap()): String?
}

class AndroidContactIndex(private val context: Context) : ContactIndex {

    private fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    override fun loadContacts(): List<ContactEntry> {
        if (!hasPermission()) return emptyList()
        val out = mutableListOf<ContactEntry>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
        )
        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC",
            )?.use { cursor ->
                val keyIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY)
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext()) {
                    val key = cursor.getString(keyIdx) ?: continue
                    val name = cursor.getString(nameIdx)?.trim() ?: continue
                    val num = cursor.getString(numIdx)?.trim() ?: continue
                    if (name.isEmpty() || num.isEmpty()) continue
                    out.add(
                        ContactEntry(
                            lookupKey = key,
                            displayName = name,
                            normalizedName = GrammarBuilder.normalizeTokens(name),
                            phoneNumber = num,
                        ),
                    )
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    /**
     * Returns the contact's Latin display name, or a matching English alias if the contact name
     * is non-Latin (e.g. Persian), or null so the caller reads the digits one by one.
     */
    override fun lookupLatinNameByNumber(number: String, aliases: Map<String, String>): String? {
        if (!hasPermission() || number.isBlank()) return null
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(number),
        )
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(
                    ContactsContract.PhoneLookup.DISPLAY_NAME,
                    ContactsContract.PhoneLookup.LOOKUP_KEY,
                ),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val name = cursor.getString(0)?.trim()
                    val lookupKey = cursor.getString(1)?.trim()
                    when {
                        !name.isNullOrEmpty() && TextFormatters.isMostlyLatin(name) -> name
                        !lookupKey.isNullOrEmpty() -> aliases.entries.firstOrNull { it.value == lookupKey }?.key
                        else -> null
                    }
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}

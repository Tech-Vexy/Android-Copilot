package com.copilot.android.agent.device

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.provider.ContactsContract
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import com.copilot.android.core.ChoiceOption
import com.copilot.android.core.Contact
import com.copilot.android.core.PhoneEntry
import com.copilot.android.core.RiskTier
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Provides tool implementations for phone & messaging operations.
 *
 * Risk tiers:
 *  - searchContacts → SAFE (read-only)
 *  - makeCall → IRREVERSIBLE (always confirm)
 *  - sendSms → IRREVERSIBLE (always confirm)
 */
@Singleton
class ContactsCallsSmsTools @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val contentResolver: ContentResolver = context.contentResolver

    // -----------------------------------------------------------------------
    // Contacts
    // -----------------------------------------------------------------------

    /**
     * Searches ContactsProvider for contacts whose display name contains [query].
     * Returns all matches — the agent uses the list to detect and resolve ambiguity.
     */
    fun searchContacts(query: String): List<Contact> {
        val results = mutableListOf<Contact>()
        val selection = "${ContactsContract.Contacts.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("%$query%")

        val cursor: Cursor? = contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(
                ContactsContract.Contacts._ID,
                ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
                ContactsContract.Contacts.PHOTO_URI,
                ContactsContract.Contacts.HAS_PHONE_NUMBER,
            ),
            selection,
            args,
            "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} ASC",
        )

        cursor?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(c.getColumnIndexOrThrow(ContactsContract.Contacts._ID))
                val name = c.getString(c.getColumnIndexOrThrow(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)) ?: continue
                val hasPhone = c.getInt(c.getColumnIndexOrThrow(ContactsContract.Contacts.HAS_PHONE_NUMBER)) > 0
                val photoUri = c.getString(c.getColumnIndexOrThrow(ContactsContract.Contacts.PHOTO_URI))
                val phones = if (hasPhone) fetchPhones(id) else emptyList()
                results.add(Contact(id = id, displayName = name, phoneNumbers = phones, photoUri = photoUri))
            }
        }
        Timber.d("searchContacts query='%s' found=%d", "[QUERY]", results.size)
        return results
    }

    private fun fetchPhones(contactId: String): List<PhoneEntry> {
        val phones = mutableListOf<PhoneEntry>()
        val cursor: Cursor? = contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.TYPE,
                ContactsContract.CommonDataKinds.Phone.LABEL,
                ContactsContract.CommonDataKinds.Phone.IS_PRIMARY,
            ),
            "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
            arrayOf(contactId),
            null,
        )
        cursor?.use { c ->
            while (c.moveToNext()) {
                val number = c.getString(c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)) ?: continue
                val type = c.getInt(c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.TYPE))
                val isPrimary = c.getInt(c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.IS_PRIMARY)) != 0
                val label = ContactsContract.CommonDataKinds.Phone.getTypeLabel(
                    context.resources, type, ""
                ).toString().lowercase()
                phones.add(PhoneEntry(number = number, label = label, isPrimary = isPrimary))
            }
        }
        return phones
    }

    // -----------------------------------------------------------------------
    // Available SIMs
    // -----------------------------------------------------------------------

    fun getAvailableSims(): List<SimInfo> {
        return try {
            val sm = context.getSystemService(SubscriptionManager::class.java)
            sm.activeSubscriptionInfoList?.map { info ->
                SimInfo(
                    subscriptionId = info.subscriptionId,
                    slotIndex = info.simSlotIndex,
                    displayName = info.displayName?.toString() ?: "SIM ${info.simSlotIndex + 1}",
                    carrierName = info.carrierName?.toString() ?: "",
                )
            } ?: emptyList()
        } catch (e: SecurityException) {
            Timber.w(e, "READ_PHONE_STATE denied — cannot enumerate SIMs")
            emptyList()
        }
    }

    // -----------------------------------------------------------------------
    // Call
    // -----------------------------------------------------------------------

    /**
     * Initiates a phone call. This triggers the system dialer for final user confirmation.
     * Risk: IRREVERSIBLE — the agent must confirm with the user before calling this.
     */
    fun makeCall(
        phoneNumber: String,
        subscriptionId: Int? = null,
    ): ActionResult {
        return try {
            val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:$phoneNumber")).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                subscriptionId?.let { putExtra("android.intent.extra.SUBSCRIPTION_ID", it) }
            }
            context.startActivity(intent)
            Timber.i("makeCall initiated to [PHONE]")
            ActionResult.Success("Call initiated")
        } catch (e: Exception) {
            Timber.e(e, "makeCall failed")
            ActionResult.Failure("Failed to place call: ${e.message}")
        }
    }

    // -----------------------------------------------------------------------
    // SMS
    // -----------------------------------------------------------------------

    /**
     * Sends an SMS. Risk: IRREVERSIBLE — confirm before calling.
     */
    fun sendSms(
        phoneNumber: String,
        message: String,
        subscriptionId: Int? = null,
    ): ActionResult {
        return try {
            val smsManager = if (subscriptionId != null)
                SmsManager.getSmsManagerForSubscriptionId(subscriptionId)
            else
                SmsManager.getDefault()

            if (message.length > 160) {
                val parts = smsManager.divideMessage(message)
                smsManager.sendMultipartTextMessage(phoneNumber, null, parts, null, null)
            } else {
                smsManager.sendTextMessage(phoneNumber, null, message, null, null)
            }
            Timber.i("sendSms sent to [PHONE]")
            ActionResult.Success("SMS sent")
        } catch (e: Exception) {
            Timber.e(e, "sendSms failed")
            ActionResult.Failure("Failed to send SMS: ${e.message}")
        }
    }

    companion object {
        /** Risk tier for each tool — used by the confirmation gate. */
        val TOOL_RISKS = mapOf(
            "searchContacts" to RiskTier.SAFE,
            "makeCall" to RiskTier.IRREVERSIBLE,
            "sendSms" to RiskTier.IRREVERSIBLE,
        )
    }
}

data class SimInfo(
    val subscriptionId: Int,
    val slotIndex: Int,
    val displayName: String,
    val carrierName: String,
)

sealed interface ActionResult {
    data class Success(val message: String) : ActionResult
    data class Failure(val message: String, val cause: Exception? = null) : ActionResult
}

/**
 * Result of pre-execution argument inspection
 * ([DeviceActionExecutor.disambiguate]).
 */
sealed interface Disambiguation {
    /** Args are ready to execute (possibly with resolved values filled in). */
    data class Ready(val args: Map<String, String>) : Disambiguation

    /** The user must pick one of [options]; [resolve] maps a chosen option id to final args. */
    data class ChoiceNeeded(
        val question: String,
        val options: List<ChoiceOption>,
        val resolve: (optionId: String) -> Map<String, String>?,
    ) : Disambiguation

    /** The referenced entity (contact, app, …) does not exist. */
    data class Invalid(val message: String) : Disambiguation
}

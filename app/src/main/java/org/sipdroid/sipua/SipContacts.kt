package org.sipdroid.sipua

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import java.util.Locale

data class PhoneContact(
    val name: String,
    val number: String,
    /** [SipCallRates.normalizeForRate] result, computed once on load. */
    val normalizedNumber: String = "",
    /** T9 digit string for the name, computed once on load. */
    val t9Name: String = "",
)

object SipContacts {

    fun load(context: Context, limit: Int = 5000): List<PhoneContact> {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        val contacts = ArrayList<PhoneContact>()
        val seen = HashSet<String>()
        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                ),
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} COLLATE NOCASE ASC",
            )?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numberIndex = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext() && contacts.size < limit) {
                    val number = cursor.getString(numberIndex).orEmpty().trim()
                    if (number.isEmpty()) continue
                    val name = cursor.getString(nameIndex).orEmpty().trim().ifEmpty { number }
                    val normalized = SipCallRates.normalizeForRate(number).ifEmpty { number }
                    val key = "${name.lowercase(Locale.ROOT)}|$normalized"
                    if (seen.add(key)) {
                        contacts.add(
                            PhoneContact(
                                name = name,
                                number = number,
                                normalizedNumber = normalized,
                                t9Name = t9Digits(name),
                            ),
                        )
                    }
                }
            }
        } catch (error: Exception) {
            android.util.Log.w("SipContacts", "contacts load failed: ${error.message}")
        }
        return contacts
    }

    fun matchDialpad(
        contacts: List<PhoneContact>,
        typed: String,
        limit: Int = 3,
    ): List<PhoneContact> {
        val rawDigits = typed.filter { it.isDigit() || it == '+' }
        val digitsOnly = rawDigits.filter { it.isDigit() }
        if (rawDigits.isEmpty() && digitsOnly.isEmpty()) return emptyList()

        val numberMatches = ArrayList<PhoneContact>()
        val nameMatches = ArrayList<PhoneContact>()
        val seen = HashSet<String>()
        for (contact in contacts) {
            val normalized = contact.normalizedNumber.ifEmpty { contact.number }
            val contactDigits = normalized.filter { it.isDigit() }
            val key = "${contact.name.lowercase(Locale.ROOT)}|$normalized"
            val matchesNumber = (rawDigits.isNotEmpty() && normalized.contains(rawDigits)) ||
                (digitsOnly.isNotEmpty() && contactDigits.contains(digitsOnly))
            if (matchesNumber) {
                if (seen.add(key)) numberMatches.add(contact)
            } else if (digitsOnly.length >= 2 && contact.t9Name.contains(digitsOnly)) {
                if (seen.add(key)) nameMatches.add(contact)
            }
        }
        val combined = ArrayList<PhoneContact>(minOf(limit, numberMatches.size + nameMatches.size))
        for (c in numberMatches) {
            if (combined.size >= limit) break
            combined.add(c)
        }
        for (c in nameMatches) {
            if (combined.size >= limit) break
            combined.add(c)
        }
        return combined
    }

    private fun t9Digits(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            when (ch.uppercaseChar()) {
                'A', 'B', 'C' -> sb.append('2')
                'D', 'E', 'F' -> sb.append('3')
                'G', 'H', 'I' -> sb.append('4')
                'J', 'K', 'L' -> sb.append('5')
                'M', 'N', 'O' -> sb.append('6')
                'P', 'Q', 'R', 'S' -> sb.append('7')
                'T', 'U', 'V' -> sb.append('8')
                'W', 'X', 'Y', 'Z' -> sb.append('9')
                in '0'..'9' -> sb.append(ch)
            }
        }
        return sb.toString()
    }
}

class SipContactsAdapter(
    private val context: Context,
    private val onCall: (PhoneContact) -> Unit,
) : BaseAdapter() {

    private val all = ArrayList<PhoneContact>()
    private val filtered = ArrayList<PhoneContact>()
    private var lastQuery = ""

    fun submit(contacts: List<PhoneContact>) {
        all.clear()
        all.addAll(contacts)
        applyFilter(lastQuery)
    }

    fun filter(query: String) {
        lastQuery = query
        applyFilter(query)
    }

    fun topMatch(): PhoneContact? = filtered.firstOrNull()

    private fun applyFilter(rawQuery: String) {
        val query = rawQuery.trim()
        val queryLower = query.lowercase(Locale.ROOT)
        val queryDigits = query.filter { it.isDigit() || it == '+' }
        filtered.clear()
        if (query.isEmpty()) {
            filtered.addAll(all)
        } else {
            for (contact in all) {
                val matchesName = contact.name.lowercase(Locale.ROOT).contains(queryLower)
                val matchesNumber = contact.number.lowercase(Locale.ROOT).contains(queryLower) ||
                    (queryDigits.isNotEmpty() &&
                        contact.normalizedNumber.ifEmpty { contact.number }.contains(queryDigits))
                if (matchesName || matchesNumber) {
                    filtered.add(contact)
                }
            }
        }
        notifyDataSetChanged()
    }

    override fun getCount(): Int = filtered.size

    override fun getItem(position: Int): PhoneContact = filtered[position]

    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(context)
            .inflate(R.layout.item_recent_call, parent, false)
        val holder = view.tag as? Holder ?: Holder(view).also { view.tag = it }
        val contact = filtered[position]
        holder.title.text = contact.name
        holder.count.visibility = View.GONE
        holder.typeIcon.visibility = View.GONE
        holder.subtitle.text = contact.number
        holder.avatarText.text = SipRecents.initial(contact.name)
        (holder.avatarBg.background as? android.graphics.drawable.GradientDrawable)?.let {
            it.setColor(SipRecents.avatarColor(contact.name))
        } ?: run {
            val circle = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(SipRecents.avatarColor(contact.name))
            }
            holder.avatarBg.background = circle
        }
        holder.avatarIcon.visibility = View.GONE
        holder.avatarText.visibility = View.VISIBLE
        holder.callButton.setOnClickListener { onCall(contact) }
        view.setOnClickListener { onCall(contact) }
        return view
    }

    private class Holder(view: View) {
        val avatarBg: FrameLayout = view.findViewById(R.id.recent_avatar_bg)
        val avatarText: TextView = view.findViewById(R.id.recent_avatar_text)
        val avatarIcon: ImageView = view.findViewById(R.id.recent_avatar_icon)
        val title: TextView = view.findViewById(R.id.recent_title)
        val count: TextView = view.findViewById(R.id.recent_count)
        val subtitle: TextView = view.findViewById(R.id.recent_subtitle)
        val typeIcon: ImageView = view.findViewById(R.id.recent_type_icon)
        val callButton: ImageButton = view.findViewById(R.id.recent_call_btn)
    }
}

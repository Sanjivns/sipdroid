package org.sipdroid.sipua

import android.content.Context
import android.graphics.Color
import android.provider.CallLog
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import java.util.concurrent.TimeUnit

/** One grouped recent call row. */
data class RecentCall(
    val number: String,
    val name: String?,
    val count: Int,
    val type: Int,
    val date: Long,
)

object SipRecents {

    private val avatarColors = intArrayOf(
        Color.parseColor("#0A84FF"),
        Color.parseColor("#30D158"),
        Color.parseColor("#FF9F0A"),
        Color.parseColor("#BF5AF2"),
        Color.parseColor("#64D2FF"),
        Color.parseColor("#FF375F"),
    )

    fun load(context: Context, limit: Int = 60): List<RecentCall> {
        val raw = ArrayList<RecentCall>()
        val dbCalls = try {
            SipCallStatsDb.get(context).getRecentCalls(limit)
        } catch (error: Exception) {
            android.util.Log.w("SipRecents", "stats db unavailable: ${error.message}")
            emptyList()
        }
        raw.addAll(dbCalls)

        val projection = arrayOf(
            CallLog.Calls.NUMBER,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
        )
        try {
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC",
            )?.use { cursor ->
                val numberIndex = cursor.getColumnIndex(CallLog.Calls.NUMBER)
                val nameIndex = cursor.getColumnIndex(CallLog.Calls.CACHED_NAME)
                val typeIndex = cursor.getColumnIndex(CallLog.Calls.TYPE)
                val dateIndex = cursor.getColumnIndex(CallLog.Calls.DATE)
                var count = 0
                while (cursor.moveToNext() && count < limit) {
                    val number = cursor.getString(numberIndex).orEmpty()
                    if (number.isEmpty()) continue
                    val name = cursor.getString(nameIndex)
                    val type = cursor.getInt(typeIndex)
                    val date = cursor.getLong(dateIndex)
                    raw.add(RecentCall(number, name, 1, type, date))
                    count++
                }
            }
        } catch (error: SecurityException) {
            android.util.Log.w("SipRecents", "call log permission denied")
        } catch (error: Exception) {
            android.util.Log.w("SipRecents", "call log unavailable: ${error.message}")
        }

        raw.sortByDescending { it.date }

        val calls = ArrayList<RecentCall>()
        for (entry in raw) {
            if (calls.size >= limit) break
            val previous = calls.lastOrNull()
            val normEntry = SipCallStatsDb.canonicalNumberKey(entry.number)
            val normPrev = previous?.let { SipCallStatsDb.canonicalNumberKey(it.number) }
            if (previous != null &&
                normPrev == normEntry &&
                previous.type == entry.type &&
                previous.count < 99
            ) {
                calls[calls.size - 1] = previous.copy(
                    name = previous.name?.takeIf { it.isNotBlank() }
                        ?: entry.name?.takeIf { it.isNotBlank() },
                    count = previous.count + 1,
                    date = maxOf(previous.date, entry.date),
                )
            } else {
                calls.add(entry)
            }
        }
        return calls
    }

    fun avatarColor(value: String): Int {
        if (value.isEmpty()) return avatarColors[0]
        return avatarColors[(value.hashCode() and 0x7fffffff) % avatarColors.size]
    }

    fun initial(value: String): String =
        value.trim().takeIf { it.isNotEmpty() }?.first()?.uppercase() ?: "#"

    fun relativeTime(epochMillis: Long, now: Long = System.currentTimeMillis()): String {
        val delta = (now - epochMillis).coerceAtLeast(0)
        val minutes = TimeUnit.MILLISECONDS.toMinutes(delta)
        return when {
            minutes < 1 -> "Now"
            minutes < 60 -> "${minutes}m"
            minutes < 60 * 24 -> "${minutes / 60}h"
            minutes < 60 * 24 * 7 -> "${minutes / (60 * 24)}d"
            else -> "${minutes / (60 * 24 * 7)}w"
        }
    }

    fun typeIcon(type: Int): Int = when (type) {
        CallLog.Calls.INCOMING_TYPE -> R.drawable.ic_vec_call_incoming
        CallLog.Calls.MISSED_TYPE -> R.drawable.ic_vec_call_missed
        else -> R.drawable.ic_vec_call_outgoing
    }

    fun typeLabel(type: Int): String = when (type) {
        CallLog.Calls.INCOMING_TYPE -> "Incoming"
        CallLog.Calls.MISSED_TYPE -> "Missed"
        else -> "Outgoing"
    }
}

/** Recycling adapter for [RecentCall] rows. */
class SipRecentsAdapter(
    private val context: Context,
    private val onCall: (RecentCall) -> Unit,
    private val onLongClick: (RecentCall) -> Unit = {},
) : BaseAdapter() {

    private val items = ArrayList<RecentCall>()

    fun submit(calls: List<RecentCall>) {
        items.clear()
        items.addAll(calls)
        notifyDataSetChanged()
    }

    override fun getCount(): Int = items.size

    override fun getItem(position: Int): RecentCall = items[position]

    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(context)
            .inflate(R.layout.item_recent_call, parent, false)
        val holder = view.tag as? Holder ?: Holder(view).also { view.tag = it }
        val call = items[position]
        val label = call.name?.takeIf { it.isNotBlank() } ?: call.number
        holder.title.text = label
        holder.count.text = if (call.count > 1) "(${call.count})" else ""
        holder.count.visibility = if (call.count > 1) View.VISIBLE else View.GONE
        holder.subtitle.text = "${SipRecents.typeLabel(call.type)} · ${call.number}"
        holder.typeIcon.setImageResource(SipRecents.typeIcon(call.type))
        holder.typeIcon.imageTintList = android.content.res.ColorStateList.valueOf(
            when (call.type) {
                CallLog.Calls.MISSED_TYPE -> Color.parseColor("#FF453A")
                CallLog.Calls.INCOMING_TYPE -> Color.parseColor("#30D158")
                else -> Color.parseColor("#0A84FF")
            }
        )
        holder.avatarText.text = SipRecents.initial(label)
        (holder.avatarBg.background as? android.graphics.drawable.GradientDrawable)?.let {
            it.setColor(SipRecents.avatarColor(label))
        } ?: run {
            val circle = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(SipRecents.avatarColor(label))
            }
            holder.avatarBg.background = circle
        }
        holder.avatarIcon.visibility = View.GONE
        holder.avatarText.visibility = View.VISIBLE
        holder.callButton.setOnClickListener { onCall(call) }
        view.setOnClickListener { onCall(call) }
        view.setOnLongClickListener {
            onLongClick(call)
            true
        }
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

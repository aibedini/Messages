package com.autonomousone.messages.utils

import android.text.format.DateUtils
import com.autonomousone.messages.Holders
import com.autonomousone.messages.R
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Legacy relative date formatter preserved for compatibility.
 */
fun formatSmsDate(time: Long): String {
    if (time <= 0) return ""
    return DateUtils.getRelativeTimeSpanString(
        time,
        System.currentTimeMillis(),
        DateUtils.MINUTE_IN_MILLIS
    ).toString()
}

/**
 * Formats timestamps for conversation list items (HomeScreen / SmsItem).
 * Examples: "10:45 AM", "Yesterday", "Tue", "Oct 24"
 */
fun formatConversationDate(time: Long): String {
    if (time <= 0) return ""

    val now = Calendar.getInstance()
    val target = Calendar.getInstance().apply { timeInMillis = time }

    return when {
        // Today -> Show time (e.g., "10:45 AM")
        isSameDay(now, target) -> formatDate(time, "h:mm a")
        // Yesterday -> "Yesterday"
        isYesterday(now, target) -> yesterday()
        // Same week -> Day name (e.g., "Mon")
        isSameWeek(now, target) -> formatDate(time, "EEE")
        // Same year -> "MMM d" (e.g., "Oct 24")
        now.get(Calendar.YEAR) == target.get(Calendar.YEAR) -> formatDate(time, "MMM d")
        // Different year -> "MM/dd/yy"
        else -> formatDate(time, "MM/dd/yy")
    }
}

/**
 * Formats timestamps for individual chat bubbles (e.g., "10:45 AM").
 */
fun formatMessageTime(time: Long): String {
    if (time <= 0) return ""
    return formatDate(time, "h:mm a")
}

/**
 * Full timestamp for message-detail views. Includes the day so
 * delivered/sent times are unambiguous (e.g., "Aug 23, 10:45 AM").
 * Honours the user's calendar system (Gregorian or Persian).
 */
fun formatFullTimestamp(time: Long): String {
    if (time <= 0) return ""
    val now = Calendar.getInstance()
    val target = Calendar.getInstance().apply { timeInMillis = time }
    val pattern = when {
        isSameDay(now, target) -> "h:mm a"
        isYesterday(now, target) -> "'${yesterday()}${comma()}' h:mm a"
        else -> "MMM d${comma()} h:mm a"
    }
    return formatDate(time, pattern)
}

/**
 * Formats dates for sticky chat section headers (e.g., "Today", "Yesterday", "Monday, Oct 24").
 */
fun formatDateHeader(time: Long): String {
    if (time <= 0) return ""

    val now = Calendar.getInstance()
    val target = Calendar.getInstance().apply { timeInMillis = time }

    return when {
        isSameDay(now, target) -> word(R.string.date_today, "Today")
        isYesterday(now, target) -> yesterday()
        now.get(Calendar.YEAR) == target.get(Calendar.YEAR) ->
            formatDate(time, "EEEE${comma()} MMMM d")
        else ->
            formatDate(time, "EEEE${comma()} MMMM d${comma()} yyyy")
    }
}

/**
 * Formats [time] with [pattern], honouring the user's calendar system.
 * Persian (Jalali) rendering uses ICU's PersianCalendar (API 24+, our minSdk is 26).
 */
fun formatDate(time: Long, pattern: String): String {
    if (time <= 0) return ""
    val locale = Locale.getDefault()

    return when (CalendarBridge.current) {
        CalendarBridge.Type.PERSIAN ->
            PersianCalendar.format(time, pattern)
        CalendarBridge.Type.GREGORIAN ->
            SimpleDateFormat(pattern, locale).format(Date(time))
    }
}

/** In the reader's language; the English word where there is no application, as in a JVM test. */
private fun word(id: Int, english: String): String =
    if (Holders.initialised) Holders.appContext.getString(id) else english

private fun yesterday(): String = word(R.string.date_yesterday, "Yesterday")

private fun comma(): String = word(R.string.date_comma, ",")

private fun isSameDay(cal1: Calendar, cal2: Calendar): Boolean {
    return cal1.get(Calendar.YEAR) == cal2.get(Calendar.YEAR) &&
            cal1.get(Calendar.DAY_OF_YEAR) == cal2.get(Calendar.DAY_OF_YEAR)
}

private fun isYesterday(now: Calendar, target: Calendar): Boolean {
    val temp = now.clone() as Calendar
    temp.add(Calendar.DAY_OF_YEAR, -1)
    return isSameDay(temp, target)
}

private fun isSameWeek(now: Calendar, target: Calendar): Boolean {
    val diffMillis = now.timeInMillis - target.timeInMillis
    val diffDays = diffMillis / (24 * 60 * 60 * 1000)
    return diffDays < 7 && now.get(Calendar.DAY_OF_WEEK) >= target.get(Calendar.DAY_OF_WEEK)
}

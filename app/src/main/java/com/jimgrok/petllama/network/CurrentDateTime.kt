package com.jimgrok.petllama.network

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private val datePart = DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.US)
private val timePart = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
private val zonePart = DateTimeFormatter.ofPattern("z", Locale.US)
private val offsetPart = DateTimeFormatter.ofPattern("xxx", Locale.US)

/**
 * Local clock line for one chat request.
 * Example: "Current date and time: Monday, December 7, 2026, 8:48 PM EST (America/New_York, UTC-05:00)."
 */
fun currentDateTimeNote(now: ZonedDateTime = ZonedDateTime.now()): String {
    val offset = now.format(offsetPart)
    return "Current date and time: ${now.format(datePart)}, ${now.format(timePart)} " +
        "${now.format(zonePart)} (${now.zone.id}, UTC$offset)."
}

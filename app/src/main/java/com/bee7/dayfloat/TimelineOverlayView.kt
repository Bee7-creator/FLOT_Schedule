    /** 12-hour clock label (h:mm a), e.g. "1:17 PM", independent of device locale quirks. */
    private fun formatClock(millis: Long): String {
        val cal = Calendar.getInstance()
        cal.timeInMillis = millis
        val hour24 = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val amPm = if (hour24 < 12) "AM" else "PM"
        val rawHour12 = hour24 % 12
        val hour12 = if (rawHour12 == 0) 12 else rawHour12
        return String.format(Locale.US, "%d:%02d %s", hour12, minute, amPm)
    }
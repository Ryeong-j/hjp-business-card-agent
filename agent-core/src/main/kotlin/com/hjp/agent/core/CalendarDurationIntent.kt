package com.hjp.agent.core

/** Only an unambiguous, current-request duration is an authoritative calendar slot. */
internal object CalendarDurationIntent {
    private val DURATION = Regex(
        "(?<![\\d.\\-+~])(?:(\\d{1,3})\\s*시간(?:\\s*(\\d{1,3})\\s*분)?|(\\d{1,4})\\s*분)" +
            "(?:\\s*(?:동안|간|짜리))?",
    )
    private val APPROXIMATE_PREFIX = Regex("(?:약|대략|최소|최대|적어도|[~～]|\\d+\\s*[-~～])\\s*$")
    private val NON_DURATION_SUFFIX = Regex(
        "^\\s*(?:후|뒤|전|마다|간격|이내|이상|이하|정도|쯤|에서|또는|혹은|아니면|[-~～])",
    )

    fun singleMinutes(userText: String): Long? {
        val text = ReportedSpeechIntent.QUOTATION.replace(PersonNameMask.maskNames(userText)) {
            " ".repeat(it.value.length)
        }
        val clocks = TemporalSlotIntent.clockRanges(text)
        // Two clocks can be a stated start/end, two dates can be alternatives. Neither may be
        // silently replaced by duration arithmetic. Date/time clarification stays in the workflow.
        if (clocks.size != 1 || TemporalSlotIntent.dateRanges(text).size != 1) return null
        val matches = DURATION.findAll(text).filter { duration ->
            clocks.none { clock -> duration.range.first <= clock.last && duration.range.last >= clock.first }
        }.toList()
        val duration = matches.singleOrNull() ?: return null
        if (APPROXIMATE_PREFIX.containsMatchIn(text.substring(0, duration.range.first))) return null
        if (NON_DURATION_SUFFIX.containsMatchIn(text.substring(duration.range.last + 1))) return null
        val hours = duration.groupValues[1].toLongOrNull() ?: 0L
        val minutes = (duration.groupValues[2].toLongOrNull() ?: 0L) +
            (duration.groupValues[3].toLongOrNull() ?: 0L)
        return (hours * 60 + minutes).takeIf { it in 1..1440 }
    }
}

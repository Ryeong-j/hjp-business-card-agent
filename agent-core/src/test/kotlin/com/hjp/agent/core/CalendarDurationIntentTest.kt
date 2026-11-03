package com.hjp.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CalendarDurationIntentTest {
    @Test fun aSingleExplicitDurationIsSeparateFromClockMinutes() {
        mapOf(
            "2026년 11월 10일 오후 3시에 30분 동안 팀 미팅 일정 만들어줘" to 30L,
            "내일 오후 3시에 45분짜리 회의 잡아줘" to 45L,
            "내일 오후 3시에 1시간 회의 잡아줘" to 60L,
            "내일 오후 3시 30분에 1시간 15분 동안 회의 잡아줘" to 75L,
            "내일 15:30에 90분간 회의 잡아줘" to 90L,
        ).forEach { (text, expected) -> assertEquals(text, expected, CalendarDurationIntent.singleMinutes(text)) }
    }

    @Test fun clockOffsetsRangesQuotedContentAndAmbiguousDurationsNeverBecomeAnEndSlot() {
        listOf(
            "내일 오후 3시 30분에 회의 잡아줘",
            "내일 오후 3시에 30분 후 회의 잡아줘",
            "내일 오후 3시에 30분 뒤 회의 잡아줘",
            "내일 오후 3시에 30분 전 알림 설정해줘",
            "내일 오후 3시에 약 30분 회의 잡아줘",
            "내일 오후 3시에 최소 30분 회의 잡아줘",
            "내일 오후 3시에 30분 정도 회의 잡아줘",
            "내일 오후 3시에 30~60분 회의 잡아줘",
            "내일 오후 3시에 30분 또는 1시간 회의 잡아줘",
            "내일 오후 3시에 30분 회의하고 10분 쉬자",
            "내일 오후 3시부터 오후 4시까지 30분 회의 잡아줘",
            "내일 또는 모레 오후 3시에 30분 회의 잡아줘",
            "내일 오후 3시에 '30분의 기적' 회의 잡아줘",
            "내일 오후 3시에 0분 회의 잡아줘",
            "내일 오후 3시에 -30분 회의 잡아줘",
            "내일 오후 3시에 0.5시간 회의 잡아줘",
            "내일 30분 회의 잡아줘",
            "오후 3시에 30분 회의 잡아줘",
        ).forEach { text -> assertNull(text, CalendarDurationIntent.singleMinutes(text)) }
    }
}

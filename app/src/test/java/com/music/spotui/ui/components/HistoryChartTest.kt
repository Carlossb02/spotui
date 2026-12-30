package com.music.spotui.ui.components

import com.music.spotui.ui.screens.chartDays
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class HistoryChartTest {
    @Test fun staysInsideMonthAndKeepsDaysWithoutPlayback() {
        val march = LocalDate.of(2028, 3, 1)
        assertEquals(listOf(march, march.plusDays(1)), chartDays(march, march.plusDays(1)))
        val week = chartDays(march.minusMonths(1), march)
        assertEquals(7, week.size)
        assertEquals(LocalDate.of(2028, 2, 29), week[5])
        assertEquals(march, week.last())
    }

    @Test fun wholeYearStartsAtJanuaryFirst() {
        val jan = LocalDate.of(2027, 1, 1)
        assertEquals(listOf(jan), chartDays(jan, jan))
        assertEquals(7, chartDays(jan, jan.plusDays(364)).size)
    }
}

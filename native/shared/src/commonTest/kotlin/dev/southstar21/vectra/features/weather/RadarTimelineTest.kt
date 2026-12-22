package dev.southstar21.vectra.features.weather

import kotlin.test.Test
import kotlin.test.assertEquals

class RadarTimelineTest {
    private fun data(vararg times: Long) =
        NormalizedRadarData(generated = 0, host = "h", radarFrames = times.map { RadarFrame(time = it, path = "/$it") }, latestPastTime = times.last())

    @Test fun freshDataReplacesACachedLiveFrame() {
        val state = RadarTimelineState()
        state.accept(data(10, 20, 30))
        state.accept(data(20, 30, 40))
        assertEquals(40, state.current?.time)
    }

    @Test fun aFramePickedFromThePastStays() {
        val state = RadarTimelineState()
        state.accept(data(10, 20, 30))
        state.pick(1)
        state.accept(data(20, 30, 40))
        assertEquals(20, state.current?.time)
        state.accept(data(30, 40, 50))
        assertEquals(50, state.current?.time)
    }
}

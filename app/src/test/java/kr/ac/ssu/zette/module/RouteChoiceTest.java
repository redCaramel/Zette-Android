package kr.ac.ssu.zette.module;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

// 제시간 경로 중 가장 늦게 출발해도 되는 경로를 고른다 (같으면 일찍 도착)
public class RouteChoiceTest {

    @Test
    public void laterDepartureWins() {
        assertTrue(RealtimeDeparturePlanner.betterOnTime(1_000, 9_000, 500, 8_000));
        assertFalse(RealtimeDeparturePlanner.betterOnTime(500, 8_000, 1_000, 9_000));
    }

    @Test
    public void sameDeparture_earlierArrivalWins() {
        assertTrue(RealtimeDeparturePlanner.betterOnTime(1_000, 8_000, 1_000, 9_000));
        assertFalse(RealtimeDeparturePlanner.betterOnTime(1_000, 9_000, 1_000, 9_000));
    }
}

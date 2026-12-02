package kr.ac.ssu.zette.module;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.Arrays;
import java.util.Collections;

import org.junit.Test;

public class FirstBoardingTest {
    private static final long CATCH_FROM = 100;
    private static final long LATEST = 200;

    @Test
    public void nextBusIsLate_boardFirst() {
        assertEquals(Long.valueOf(150), RealtimeDeparturePlanner.firstBoarding(Arrays.asList(250L, 150L), CATCH_FROM, LATEST));
    }

    @Test
    public void nextBusStillOnTime_waits() {
        assertEquals(Long.valueOf(RealtimeDeparturePlanner.WAIT),
                RealtimeDeparturePlanner.firstBoarding(Arrays.asList(120L, 180L), CATCH_FROM, LATEST));
    }

    @Test
    public void uncatchableBusIsSkipped() {
        // 90은 정류장까지 못 가니 A=150, B=250
        assertEquals(Long.valueOf(150), RealtimeDeparturePlanner.firstBoarding(Arrays.asList(90L, 150L, 250L), CATCH_FROM, LATEST));
    }

    @Test
    public void onlyOneBusKnown_boardIt() {
        assertEquals(Long.valueOf(150), RealtimeDeparturePlanner.firstBoarding(Collections.singletonList(150L), CATCH_FROM, LATEST));
    }

    @Test
    public void firstBusAlreadyLate() {
        assertEquals(Long.valueOf(Long.MIN_VALUE), RealtimeDeparturePlanner.firstBoarding(Arrays.asList(210L, 300L), CATCH_FROM, LATEST));
    }

    @Test
    public void noCatchableBus() {
        assertNull(RealtimeDeparturePlanner.firstBoarding(Collections.singletonList(50L), CATCH_FROM, LATEST));
    }
}

package kr.ac.ssu.zette.module;

import static org.junit.Assert.assertSame;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

import kr.ac.ssu.zette.dto.Schedule;
import kr.ac.ssu.zette.route.RouteResult;

// 경로 설정에 따라 안내할 경로를 고른다
public class PreferredRouteTest {
    private static RouteResult route(int totalSec, int transfers) {
        return new RouteResult("TRANSIT", totalSec, 0, transfers, 0, "BUS", "정류장",
                Collections.singletonList("100"), 0, 0, 0, Collections.emptyList(), null);
    }

    private final RouteResult fast = route(1200, 2);
    private final RouteResult direct = route(1800, 0);
    private final RouteResult directSlower = route(2400, 0);
    private final List<RouteResult> routes = Arrays.asList(fast, directSlower, direct);

    @Test
    public void minTime_fastest() {
        assertSame(fast, CheckerThread.RouteResult.preferred(routes, Schedule.RouteType.MinTime));
    }

    @Test
    public void unset_fastest() {
        assertSame(fast, CheckerThread.RouteResult.preferred(routes, null));
    }

    @Test
    public void minTransfer_fewestTransfersThenFastest() {
        assertSame(direct, CheckerThread.RouteResult.preferred(routes, Schedule.RouteType.MinTransfer));
    }
}

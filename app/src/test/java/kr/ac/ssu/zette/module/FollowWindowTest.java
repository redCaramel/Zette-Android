package kr.ac.ssu.zette.module;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

// 알림 후 추적 끝 시각: 걸어가 기다리는 시간과 탈 차 도착 중 늦은 쪽, 상한 이내
public class FollowWindowTest {
    private static final long MIN = 60_000L;
    private static final long DEPART = 1_000 * MIN;
    private static final long CAP = DEPART + 30 * MIN;

    @Test
    public void unknownWalkAndBus_waitsTenMinutes() {
        assertEquals(DEPART + 10 * MIN, CallerThread.followUntil(DEPART, null, -1L, CAP));
    }

    @Test
    public void walkTimeAddsToWait() {
        assertEquals(DEPART + 15 * MIN, CallerThread.followUntil(DEPART, null, 5 * MIN, CAP));
    }

    @Test
    public void laterBus_followsUntilItArrives() {
        assertEquals(DEPART + 22 * MIN, CallerThread.followUntil(DEPART, DEPART + 20 * MIN, 5 * MIN, CAP));
    }

    @Test
    public void earlierBus_stillCoversWalkAndWait() {
        assertEquals(DEPART + 15 * MIN, CallerThread.followUntil(DEPART, DEPART + 3 * MIN, 5 * MIN, CAP));
    }

    @Test
    public void neverPastCap() {
        assertEquals(CAP, CallerThread.followUntil(DEPART, DEPART + 50 * MIN, 5 * MIN, CAP));
    }
}

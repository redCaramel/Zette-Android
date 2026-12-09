package kr.ac.ssu.zette.module;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

// 숭실대입구역 부근 → 남쪽 하차 지점 (위도 0.001 ≈ 111m)
public class RideGuideTest {
    private static final long MIN = 60_000L;
    private static final long T = 1_000_000_000_000L;
    private static final double LNG = 126.9536, LAT = 37.4963;
    private static final double END_LNG = 126.9536, END_LAT = 37.4763; // 약 2.2km 남쪽

    @Test
    public void busSpeedTowardEnd_isBoarded() {
        // 1분에 약 330m 남쪽으로
        assertTrue(RideGuide.movedLikeRiding(T, T, T - MIN, LNG, LAT, LNG, LAT - 0.003, END_LNG, END_LAT));
    }

    @Test
    public void walkingSpeed_isNotBoarded() {
        // 1분에 약 110m
        assertFalse(RideGuide.movedLikeRiding(T, T, T - MIN, LNG, LAT, LNG, LAT - 0.001, END_LNG, END_LAT));
    }

    @Test
    public void fastButAwayFromEnd_isNotBoarded() {
        // 반대 방향 차를 탐 / 택시로 다른 데 감
        assertFalse(RideGuide.movedLikeRiding(T, T, T - MIN, LNG, LAT, LNG, LAT + 0.003, END_LNG, END_LAT));
    }

    @Test
    public void beforeVehicleComes_isNotBoarded() {
        assertFalse(RideGuide.movedLikeRiding(T, T + 5 * MIN, T - MIN, LNG, LAT, LNG, LAT - 0.003, END_LNG, END_LAT));
    }

    @Test
    public void staleFix_isNotBoarded() {
        assertFalse(RideGuide.movedLikeRiding(T, T, T - 10 * MIN, LNG, LAT, LNG, LAT - 0.02, END_LNG, END_LAT));
    }

    @Test
    public void onlyAccurateFreshFixes_count() {
        assertTrue(RideGuide.usableFix(true, 15f, 5_000));
        assertFalse(RideGuide.usableFix(true, 800f, 5_000));    // 셀 기반 위치
        assertFalse(RideGuide.usableFix(false, 0f, 5_000));     // 정확도 모름
        assertFalse(RideGuide.usableFix(true, 15f, 10 * MIN));  // 오래된 마지막 위치
    }

    @Test
    public void lostFixNearStationAfterTrain_isUnderground() {
        assertTrue(RideGuide.wentUnderground(T + 2 * MIN, T, LNG, LAT + 0.002, LNG, LAT));
        assertFalse(RideGuide.wentUnderground(T, T, LNG, LAT, LNG, LAT));               // 열차 오기 전
        assertFalse(RideGuide.wentUnderground(T + 2 * MIN, T, LNG, LAT + 0.01, LNG, LAT)); // 역에서 멀었음
    }

    @Test
    public void alight_byTimeOrDistance() {
        assertFalse(RideGuide.alightDue(T, T + 10 * MIN, 3000.0));
        assertTrue(RideGuide.alightDue(T, T + 10 * MIN, 400.0));      // 생각보다 빨리 옴
        assertTrue(RideGuide.alightDue(T, T + MIN, null));            // 지하: 시각으로만
        assertTrue(RideGuide.alightDue(T, T + MIN, 1000.0));
        assertFalse(RideGuide.alightDue(T, T + MIN, 4000.0));         // 정체: 아직 멂
        assertTrue(RideGuide.alightDue(T + 11 * MIN, T + MIN, 4000.0)); // 그래도 10분 넘으면 알림
    }
}

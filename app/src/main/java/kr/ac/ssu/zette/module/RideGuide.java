package kr.ac.ssu.zette.module;

import kr.ac.ssu.zette.route.KakaoRouteParser;

/** 탑승 감지와 하차 알림 시점 판단. 위치·시각만 받는 순수 함수라 CallerThread 가 부른다. */
final class RideGuide {
    private static final long MINUTE = 60_000L;
    static final long ALIGHT_LEAD = 2 * MINUTE;       // 예상 하차 2분 전에 알린다
    static final double ALIGHT_NEAR_M = 500;          // 하차 지점이 이만큼 가까우면 시각과 관계없이 알린다
    private static final double ALIGHT_FAR_M = 1_500; // 예상 시각이 돼도 이보다 멀면(정체) 더 기다린다
    static final long ALIGHT_LATE_MAX = 10 * MINUTE;  // 그래도 예상 하차 10분 뒤에는 알린다
    private static final double RIDE_SPEED_M_PER_MIN = 250; // 걸어서는 어려운 속도 (약 15km/h)
    private static final double TOWARD_M = 200;       // 그 이동 중 하차 지점 쪽으로 가까워진 거리
    private static final double STATION_NEAR_M = 400;

    private static final float FIX_ACCURACY_M = 100f;
    private static final long FIX_MAX_AGE = 2 * MINUTE;
    static final int UNDERGROUND_MISSES = 2;          // 위치를 못 쓴 확인이 이만큼 이어져야 지하로 본다

    private RideGuide() {}

    // 탑승 판단에 쓸 위치: 정확도 100m 이내, 2분 안에 찍힘 (셀 위치 튐·오래된 마지막 위치를 거른다)
    static boolean usableFix(boolean hasAccuracy, float accuracyM, long ageMillis) {
        return hasAccuracy && accuracyM <= FIX_ACCURACY_M && ageMillis >= 0 && ageMillis <= FIX_MAX_AGE;
    }

    // 탈 차가 온 뒤(boardAt - 1분부터) 직전 위치에서 걷기로는 어려운 속도로 하차 지점 쪽으로 움직였으면 탔다고 본다
    static boolean movedLikeRiding(long now, long boardAt, long prevAt, double prevLng, double prevLat,
            double lng, double lat, double endLng, double endLat) {
        long elapsed = now - prevAt;
        if (now < boardAt - MINUTE || elapsed <= 0 || elapsed > 3 * MINUTE) return false;
        double moved = KakaoRouteParser.distanceM(prevLng, prevLat, lng, lat);
        double toward = KakaoRouteParser.distanceM(prevLng, prevLat, endLng, endLat)
                - KakaoRouteParser.distanceM(lng, lat, endLng, endLat);
        return moved / (elapsed / (double) MINUTE) >= RIDE_SPEED_M_PER_MIN && toward >= TOWARD_M;
    }

    // 지하철: 열차 시각이 지났고, 마지막 위치가 역 근처였는데 위치가 끊겼으면(지하) 탔다고 본다
    static boolean wentUnderground(long now, long boardAt, double lastLng, double lastLat,
            double stationLng, double stationLat) {
        return now >= boardAt + MINUTE
                && KakaoRouteParser.distanceM(lastLng, lastLat, stationLng, stationLat) <= STATION_NEAR_M;
    }

    // distanceToEnd: 하차 지점까지 거리(m), 위치를 모르면 null
    static boolean alightDue(long now, long alightAt, Double distanceToEnd) {
        if (distanceToEnd != null && distanceToEnd <= ALIGHT_NEAR_M) return true;
        if (now < alightAt - ALIGHT_LEAD) return false;
        if (distanceToEnd == null || distanceToEnd <= ALIGHT_FAR_M) return true;
        return now >= alightAt + ALIGHT_LATE_MAX;
    }
}

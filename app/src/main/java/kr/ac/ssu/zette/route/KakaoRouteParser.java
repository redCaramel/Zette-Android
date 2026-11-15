package kr.ac.ssu.zette.route;

import kr.ac.ssu.zette.route.model.TransitRouteResponse;
import kr.ac.ssu.zette.route.model.TransitRouteResponse.Route;
import kr.ac.ssu.zette.route.model.TransitRouteResponse.Step;
import kr.ac.ssu.zette.route.model.TransitRouteResponse.Vehicle;
import kr.ac.ssu.zette.route.model.WalkRouteResponse;

import java.util.ArrayList;
import java.util.List;

/**
 * 카카오 대중교통 응답 → RouteResult 변환. 네트워크와 분리해 두어 단위 테스트하기 쉽습니다.
 *
 * 실제 응답(서울역 → 강남역, 15개 경로)을 분석해서 알게 된 점:
 *  1) steps에는 "출발지 → 첫 정류장", "마지막 정류장 → 도착지" 도보가 빠져 있다.
 *     totalTime − (steps 시간 합) ≈ 이 두 도보 시간이다. 대기시간이 따로 더해진 흔적은 없었다.
 *  2) 출발 시각을 고려하지 않아 저녁에도 심야버스(N75, N31 등)가 추천된다 → 직접 걸러야 한다.
 *  3) vehicles에는 노선 이름과 종류만 있고 배차간격·노선ID는 없다.
 */
public class KakaoRouteParser {

    /** 심야버스는 대략 23시~다음 날 5시 운행. 그 외 시간에는 심야버스 경로를 제외 */
    public static boolean isNightBusHour(int hourOfDay) {
        return hourOfDay >= 23 || hourOfDay < 5;
    }

    public static RouteResult pickBest(TransitRouteResponse res,
                                       double startLng, double startLat,
                                       double endLng, double endLat,
                                       int hourOfDay) {
        if (res == null || !"OK".equals(res.status) || res.routes == null || res.routes.isEmpty()) {
            return null;
        }
        boolean night = isNightBusHour(hourOfDay);
        Route best = null;
        for (Route r : res.routes) {
            if (r.steps == null || r.steps.isEmpty()) continue;
            if (!night && usesNightBus(r)) continue;
            if (best == null || r.properties.totalTime < best.properties.totalTime) best = r;
        }
        if (best == null) return null;
        return toResult(best, startLng, startLat, endLng, endLat,
                res.properties != null ? res.properties.landingURL : null);
    }

    static boolean usesNightBus(Route r) {
        for (Step s : r.steps) {
            if (s.properties.vehicles == null) continue;
            for (Vehicle v : s.properties.vehicles) {
                if (v.name != null && v.name.contains("심야")) return true;
            }
        }
        return false;
    }

    static RouteResult toResult(Route r, double startLng, double startLat,
                                double endLng, double endLat, String landingUrl) {
        int stepSum = 0;
        List<String> guidances = new ArrayList<>();
        for (Step s : r.steps) {
            stepSum += s.properties.time;
            if (s.properties.guidance != null) guidances.add(s.properties.guidance);
        }

        // 첫 번째 탑승(버스/지하철) 구간 찾기
        Step first = null;
        for (Step s : r.steps) {
            if (!"WALKING".equals(s.properties.type)) { first = s; break; }
        }

        // 빠져 있는 처음·마지막 도보 시간을 직선거리 비율로 나눠 첫 도보 시간 추정
        int outerWalkSec = Math.max(0, r.properties.totalTime - stepSum);
        double[] firstPt = firstPoint(r.steps.get(0));
        double[] lastPt = lastPoint(r.steps.get(r.steps.size() - 1));
        double startGap = firstPt == null ? 0 : distanceM(startLng, startLat, firstPt[0], firstPt[1]);
        double endGap = lastPt == null ? 0 : distanceM(lastPt[0], lastPt[1], endLng, endLat);
        int walkToFirst = (startGap + endGap) == 0 ? 0
                : (int) Math.round(outerWalkSec * startGap / (startGap + endGap));

        String firstType = null, firstStop = null;
        List<String> lines = new ArrayList<>();
        double boardLng = 0, boardLat = 0;
        if (first != null) {
            firstType = first.properties.type;
            if (first.properties.stops != null && !first.properties.stops.isEmpty()) {
                firstStop = first.properties.stops.get(0).name;
            }
            if (first.properties.vehicles != null) {
                for (Vehicle v : first.properties.vehicles) {
                    if (!lines.contains(v.name)) lines.add(v.name); // 지하철은 같은 이름이 반복됨
                }
            }
            double[] p = firstPoint(first);
            if (p != null) { boardLng = p[0]; boardLat = p[1]; }
        }

        int fare = (r.properties.fare != null && r.properties.fare.value != null) ? r.properties.fare.value : 0;
        return new RouteResult("TRANSIT", r.properties.totalTime, r.properties.totalDistance,
                r.properties.transfers, fare, firstType, firstStop, lines,
                boardLng, boardLat, walkToFirst, guidances, landingUrl);
    }

    /** 도보 응답 → RouteResult. 도보는 탑승 정보가 없으므로 해당 필드는 비워 둠 */
    public static RouteResult fromWalk(WalkRouteResponse res) {
        if (res == null || !"OK".equals(res.status) || res.route == null
                || res.route.properties == null) {
            return null;
        }
        List<String> guidances = new ArrayList<>();
        if (res.route.legs != null) {
            for (WalkRouteResponse.Leg leg : res.route.legs) {
                if (leg.steps == null) continue;
                for (WalkRouteResponse.Step s : leg.steps) {
                    if (s.properties != null && s.properties.guidance != null) {
                        guidances.add(s.properties.guidance);
                    }
                }
            }
        }
        WalkRouteResponse.RouteProperties p = res.route.properties;
        return new RouteResult("WALK", p.totalTime, p.totalDistance, 0, 0,
                null, null, new ArrayList<>(), 0, 0, 0, guidances, p.landingUrl);
    }

    private static double[] firstPoint(Step s) {
        if (s.path == null || s.path.points == null || s.path.points.isEmpty()) return null;
        List<Double> p = s.path.points.get(0);
        return new double[]{p.get(0), p.get(1)};
    }

    private static double[] lastPoint(Step s) {
        if (s.path == null || s.path.points == null || s.path.points.isEmpty()) return null;
        List<Double> p = s.path.points.get(s.path.points.size() - 1);
        return new double[]{p.get(0), p.get(1)};
    }

    /** 두 좌표 사이 직선거리(m), 하버사인 공식 */
    public static double distanceM(double lng1, double lat1, double lng2, double lat2) {
        double R = 6371000;
        double dLat = Math.toRadians(lat2 - lat1), dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * R * Math.asin(Math.sqrt(a));
    }
}

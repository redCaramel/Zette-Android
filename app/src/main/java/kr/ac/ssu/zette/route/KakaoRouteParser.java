package kr.ac.ssu.zette.route;

import kr.ac.ssu.zette.route.model.TransitRouteResponse;
import kr.ac.ssu.zette.route.model.TransitRouteResponse.Route;
import kr.ac.ssu.zette.route.model.TransitRouteResponse.Step;
import kr.ac.ssu.zette.route.model.TransitRouteResponse.Stop;
import kr.ac.ssu.zette.route.model.TransitRouteResponse.Vehicle;
import kr.ac.ssu.zette.route.model.WalkRouteResponse;

import java.util.ArrayList;
import java.util.Comparator;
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
        List<Route> candidates = new ArrayList<>();
        for (Route r : res.routes) {
            if (r == null || r.properties == null || r.properties.totalTime <= 0
                    || r.steps == null || r.steps.isEmpty()
                    || r.steps.stream().anyMatch(s -> s == null || s.properties == null)) continue;
            if (!night && usesNightBus(r)) continue;
            candidates.add(r);
        }
        if (candidates.isEmpty()) return null;
        candidates.sort(Comparator.comparingInt(r -> r.properties.totalTime));
        String landingUrl = res.properties != null ? res.properties.landingURL : null;
        RouteResult best = toResult(candidates.get(0), startLng, startLat, endLng, endLat, landingUrl);
        List<RouteResult> alternatives = new ArrayList<>();
        for (int i = 1; i < candidates.size(); i++) {
            alternatives.add(toResult(candidates.get(i), startLng, startLat, endLng, endLat, landingUrl));
        }
        best.setAlternatives(alternatives);
        return best;
    }

    static boolean usesNightBus(Route r) {
        for (Step s : r.steps) {
            if (s.properties.vehicles == null) continue;
            for (Vehicle v : s.properties.vehicles) {
                if (v != null && v.name != null && v.name.contains("심야")) return true;
            }
        }
        return false;
    }

    static RouteResult toResult(Route r, double startLng, double startLat,
                                double endLng, double endLat, String landingUrl) {
        int stepSum = 0;
        List<String> guidances = new ArrayList<>();
        List<RouteResult.Segment> segments = new ArrayList<>(r.steps.size());
        RouteResult.Segment first = null;
        for (Step s : r.steps) {
            stepSum += s.properties.time;
            if (s.properties.guidance != null) guidances.add(s.properties.guidance);

            List<String> stops = new ArrayList<>();
            if (s.properties.stops != null) {
                for (Stop stop : s.properties.stops) {
                    stops.add(stop == null ? null : stop.name);
                }
            }
            List<String> lines = new ArrayList<>();
            if (s.properties.vehicles != null) {
                for (Vehicle vehicle : s.properties.vehicles) {
                    if (vehicle != null && vehicle.name != null && !lines.contains(vehicle.name)) {
                        lines.add(vehicle.name);
                    }
                }
            }
            RouteResult.Segment segment = new RouteResult.Segment(s.properties.type, s.properties.time,
                    s.properties.guidance, stops, lines, firstPoint(s), lastPoint(s));
            segments.add(segment);
            if (first == null && !"WALKING".equals(segment.type)) first = segment;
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
            firstType = first.type;
            firstStop = first.boardStopName;
            lines.addAll(first.lineNames);
            if (first.startLng != null && first.startLat != null) {
                boardLng = first.startLng;
                boardLat = first.startLat;
            }
        }

        int fare = (r.properties.fare != null && r.properties.fare.value != null) ? r.properties.fare.value : 0;
        return new RouteResult("TRANSIT", r.properties.totalTime, r.properties.totalDistance,
                r.properties.transfers, fare, firstType, firstStop, lines,
                boardLng, boardLat, walkToFirst, guidances, landingUrl, segments);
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
        return coordinates(s.path.points.get(0));
    }

    private static double[] lastPoint(Step s) {
        if (s.path == null || s.path.points == null || s.path.points.isEmpty()) return null;
        return coordinates(s.path.points.get(s.path.points.size() - 1));
    }

    private static double[] coordinates(List<Double> point) {
        if (point == null || point.size() < 2 || point.get(0) == null || point.get(1) == null) {
            return null;
        }
        return new double[]{point.get(0), point.get(1)};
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

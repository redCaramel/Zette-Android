package kr.ac.ssu.zette.route.model;

import java.util.List;

/**
 * 카카오맵 도보 경로 조회 API 응답 (GET /v2/routing/walk)
 * 실제 응답 JSON(서울역 → 강남역 도보) 구조를 그대로 옮긴 클래스입니다.
 * 대중교통 응답과 구조가 다르니 주의하세요 (routes 배열이 아니라 route 하나, 그 안에 legs).
 */
public class WalkRouteResponse {
    public String status;      // "OK"가 아니면 실패
    public Route route;

    public static class Route {
        public RouteProperties properties;
        public List<Leg> legs;  // 경유지가 없으면 1개
    }

    public static class RouteProperties {
        public int totalDistance;  // 미터
        public int totalTime;      // 초
        public String landingUrl;  // 주의: 대중교통은 landingURL, 도보는 landingUrl (대소문자 다름)
    }

    public static class Leg {
        public LegProperties properties;
        public List<Step> steps;
    }

    public static class LegProperties {
        public int distance;
        public int time;
    }

    public static class Step {
        public StepProperties properties;
        public Path path;
    }

    public static class StepProperties {
        public int distance;       // 미터
        public int time;           // 초
        public String guidance;    // 예: "청파동삼거리에서 횡단보도 이용"
        public double x;           // 이 단계 시작 지점 경도
        public double y;           // 이 단계 시작 지점 위도
    }

    public static class Path {
        public List<List<Double>> points; // [[경도, 위도], ...]
    }
}

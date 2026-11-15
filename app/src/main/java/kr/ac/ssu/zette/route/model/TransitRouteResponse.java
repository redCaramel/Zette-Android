package kr.ac.ssu.zette.route.model;

import java.util.List;

/**
 * 카카오맵 대중교통 경로 조회 API 응답 (GET /v2/routing/publictraffic)
 * 실제 응답 JSON(서울역 → 강남역) 구조를 그대로 옮긴 클래스입니다.
 * Gson이 필드 이름으로 자동 매핑하므로 이름을 바꾸지 마세요.
 */
public class TransitRouteResponse {
    public String status;            // "OK"가 아니면 실패
    public Summary properties;       // 경로 개수 요약
    public List<Route> routes;       // 추천 경로 목록 (여러 개)

    public static class Summary {
        public int total;            // 전체 경로 수
        public int bus;              // 버스만 이용
        public int subway;           // 지하철만 이용
        public int busAndSubway;     // 버스 + 지하철
        public String landingURL;    // 카카오맵 앱/웹으로 여는 링크
    }

    public static class Route {
        public RouteProperties properties;
        public List<Step> steps;     // 구간 목록 (주의: 출발지→첫 정류장, 마지막 정류장→도착지 도보는 빠져 있음)
    }

    public static class RouteProperties {
        public String type;          // BUS, SUBWAY, BUS_AND_SUBWAY
        public int totalDistance;    // 미터
        public int totalTime;        // 초 (처음·마지막 도보 포함)
        public int transfers;        // 환승 횟수
        public Fare fare;
    }

    public static class Fare {
        public Integer value;        // 요금 (원)
        public Integer min;          // 일부 경로에만 있음
        public Integer max;          // 일부 경로에만 있음
    }

    public static class Step {
        public StepProperties properties;
        public Path path;
    }

    public static class StepProperties {
        public String guidance;      // 예: "4호선 (서울역 > 사당)"
        public String type;          // BUS, SUBWAY, WALKING
        public int distance;         // 미터
        public int time;             // 초
        public List<Stop> stops;     // 정류장/역 이름 목록 (첫 번째 = 승차, 마지막 = 하차)
        public List<Vehicle> vehicles; // 탈 수 있는 노선 (예: 402, 4호선)
    }

    public static class Stop {
        public String name;          // 좌표·ID는 없고 이름만 있음
    }

    public static class Vehicle {
        public String name;          // 예: "402", "N75(심야)", "4호선"
        public String type;          // 예: "간선", "지선", "직행", "일반"
    }

    public static class Path {
        public List<List<Double>> points; // [[경도, 위도], ...]
    }
}

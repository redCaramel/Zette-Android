package kr.ac.ssu.zette.route;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 팀원(알림·위치 담당)에게 넘겨줄 결과. 카카오 응답 구조를 몰라도 쓸 수 있게 단순화했습니다.
 */
public class RouteResult {
    /** 대중교통 응답의 한 구간. 정류장명과 노선명은 원본 응답 기준이다. */
    public static final class Segment {
        public final String type;
        public final int durationSec;
        public final String guidance;
        /** 진행 순서대로 나열한 정류장. 원본에서 이름이 빠진 위치에는 null이 들어간다. */
        public final List<String> stopNames;
        public final List<String> lineNames;
        public final String boardStopName;
        public final String alightStopName;
        /** 구간 경로의 첫·마지막 좌표. 원본 좌표가 없으면 null이다. */
        public final Double startLng;
        public final Double startLat;
        public final Double endLng;
        public final Double endLat;

        Segment(String type, int durationSec, String guidance, List<String> stopNames,
                List<String> lineNames, double[] start, double[] end) {
            this.type = type;
            this.durationSec = durationSec;
            this.guidance = guidance;
            this.stopNames = Collections.unmodifiableList(new ArrayList<>(stopNames));
            this.lineNames = Collections.unmodifiableList(new ArrayList<>(lineNames));
            this.boardStopName = stopNames.isEmpty() ? null : stopNames.get(0);
            this.alightStopName = stopNames.isEmpty() ? null : stopNames.get(stopNames.size() - 1);
            this.startLng = start == null ? null : start[0];
            this.startLat = start == null ? null : start[1];
            this.endLng = end == null ? null : end[0];
            this.endLat = end == null ? null : end[1];
        }
    }

    public final String mode;              // "TRANSIT" 또는 "WALK"
    public final int totalTimeSec;         // 전체 소요시간 (처음·마지막 도보 포함)
    public final int distanceM;            // 전체 거리
    public final int transfers;            // 환승 횟수
    public final int fare;                 // 요금 (원), 모르면 0

    // 배차간격·실시간 도착 보정에 쓸 첫 탑승 정보
    public final String firstVehicleType;      // "BUS" 또는 "SUBWAY", 도보만이면 null
    public final String firstBoardStopName;    // 첫 승차 정류장/역 이름
    public final List<String> firstLineNames;  // 첫 구간에서 탈 수 있는 노선 (예: [402, 421])
    public final double firstBoardLng;         // 첫 승차 지점 좌표 (정류소 ID 매칭용)
    public final double firstBoardLat;
    public final int walkToFirstStopSec;       // 현재 위치 → 첫 정류장 도보 (추정값)

    public final List<String> guidances;       // 화면 표시용 안내 문구
    public final String landingUrl;            // 카카오맵에서 열기

    // getRoute(..., departureMillis, arrivalMillis, ...)가 채워 주는 값 (epoch 밀리초)
    // 입력한 시각은 그대로, null로 준 시각은 소요시간과 API의 여유 설정으로 계산된 값
    public Long departureTimeMillis;           // 출발 시각
    public Long arrivalTimeMillis;             // 도착 시각
    private List<RouteResult> alternatives = Collections.emptyList();
    private final List<Segment> segments;

    public RouteResult(String mode, int totalTimeSec, int distanceM, int transfers, int fare,
                       String firstVehicleType, String firstBoardStopName, List<String> firstLineNames,
                       double firstBoardLng, double firstBoardLat, int walkToFirstStopSec,
                       List<String> guidances, String landingUrl) {
        this(mode, totalTimeSec, distanceM, transfers, fare, firstVehicleType, firstBoardStopName,
                firstLineNames, firstBoardLng, firstBoardLat, walkToFirstStopSec, guidances,
                landingUrl, Collections.emptyList());
    }

    RouteResult(String mode, int totalTimeSec, int distanceM, int transfers, int fare,
                String firstVehicleType, String firstBoardStopName, List<String> firstLineNames,
                double firstBoardLng, double firstBoardLat, int walkToFirstStopSec,
                List<String> guidances, String landingUrl, List<Segment> segments) {
        this.mode = mode;
        this.totalTimeSec = totalTimeSec;
        this.distanceM = distanceM;
        this.transfers = transfers;
        this.fare = fare;
        this.firstVehicleType = firstVehicleType;
        this.firstBoardStopName = firstBoardStopName;
        this.firstLineNames = firstLineNames;
        this.firstBoardLng = firstBoardLng;
        this.firstBoardLat = firstBoardLat;
        this.walkToFirstStopSec = walkToFirstStopSec;
        this.guidances = guidances;
        this.landingUrl = landingUrl;
        this.segments = Collections.unmodifiableList(new ArrayList<>(segments));
    }

    /**
     * 카카오 응답에 포함된 대중교통·환승 도보 구간을 이동 순서로 반환한다.
     * 응답에 생략된 최초·최종 도보 구간은 포함하지 않는다.
     */
    public List<Segment> getSegments() {
        return segments;
    }

    /** 같은 대중교통 응답의 다른 후보. 총 소요시간이 짧은 순서다. */
    public List<RouteResult> getAlternatives() {
        return alternatives;
    }

    void setAlternatives(List<RouteResult> alternatives) {
        this.alternatives = Collections.unmodifiableList(new ArrayList<>(alternatives));
    }

    @Override
    public String toString() {
        if ("WALK".equals(mode)) {
            return "WALK " + (totalTimeSec / 60) + "분, " + distanceM + "m, 안내 " + guidances.size() + "단계";
        }
        return mode + " " + (totalTimeSec / 60) + "분, " + distanceM + "m, 환승 " + transfers
                + "회, 첫 탑승: " + firstBoardStopName + " " + firstLineNames
                + " (정류장까지 도보 약 " + (walkToFirstStopSec / 60) + "분)";
    }
}

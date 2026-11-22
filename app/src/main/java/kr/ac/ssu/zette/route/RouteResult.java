package kr.ac.ssu.zette.route;

import java.util.List;

/**
 * 팀원(알림·위치 담당)에게 넘겨줄 결과. 카카오 응답 구조를 몰라도 쓸 수 있게 단순화했습니다.
 */
public class RouteResult {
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
    // 입력한 시각은 그대로, null로 준 시각은 소요시간 + 여유시간 10분으로 계산된 값
    public Long departureTimeMillis;           // 출발 시각
    public Long arrivalTimeMillis;             // 도착 시각

    public RouteResult(String mode, int totalTimeSec, int distanceM, int transfers, int fare,
                       String firstVehicleType, String firstBoardStopName, List<String> firstLineNames,
                       double firstBoardLng, double firstBoardLat, int walkToFirstStopSec,
                       List<String> guidances, String landingUrl) {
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

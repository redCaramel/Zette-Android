package kr.ac.ssu.zette.route;

/**
 * 한 정류소에 오는 특정 노선 버스의 실시간 도착정보 (getArrInfoByRouteList 결과).
 * 첫 번째 버스(first)와 두 번째 버스(second)를 담는다.
 */
public class BusArrival {

    /** 곧 올 버스 한 대의 정보 */
    public static class Bus {
        /** 도착까지 남은 초. 운행종료·출발대기 등으로 올 버스가 없으면 null */
        public final Integer arrivalSec;
        /** 화면에 그대로 보여줄 문구 (예: "12분52초후[9번째 전]", "곧 도착", "운행종료") */
        public final String message;
        /** 몇 정류장 전인지 (예: 9). 문구에 없으면 null */
        public final Integer stopsAway;
        /** 버스가 지금 있는 정류소 이름 */
        public final String currentStopName;
        /** 차량 번호 (예: 서울74사9584) */
        public final String plateNo;
        public final boolean isLast;     // 막차 여부
        public final boolean isFull;     // 만차 여부
        public final boolean lowFloor;   // 저상버스 여부

        public Bus(Integer arrivalSec, String message, Integer stopsAway, String currentStopName,
                   String plateNo, boolean isLast, boolean isFull, boolean lowFloor) {
            this.arrivalSec = arrivalSec;
            this.message = message;
            this.stopsAway = stopsAway;
            this.currentStopName = currentStopName;
            this.plateNo = plateNo;
            this.isLast = isLast;
            this.isFull = isFull;
            this.lowFloor = lowFloor;
        }

        @Override
        public String toString() {
            return message + (isLast ? " (막차)" : "");
        }
    }

    public final String busRouteId;
    public final String routeName;    // 노선 이름 (예: 3321)
    public final String stId;
    public final int ord;
    public final String stopName;     // 조회한 정류소 이름
    public final Bus first;           // 첫 번째로 올 버스
    public final Bus second;          // 두 번째로 올 버스
    public final Integer termMin;     // 배차간격(분), 없으면 null
    /** 이 정보를 받은 시각 (System.currentTimeMillis 기준) */
    public final long receivedAtMillis;

    public BusArrival(String busRouteId, String routeName, String stId, int ord, String stopName,
                      Bus first, Bus second, Integer termMin, long receivedAtMillis) {
        this.busRouteId = busRouteId;
        this.routeName = routeName;
        this.stId = stId;
        this.ord = ord;
        this.stopName = stopName;
        this.first = first;
        this.second = second;
        this.termMin = termMin;
        this.receivedAtMillis = receivedAtMillis;
    }

    /** 첫 번째 버스 도착 예정 시각(밀리초). 올 버스가 없으면 null */
    public Long firstArrivesAtMillis() {
        return first == null || first.arrivalSec == null ? null : receivedAtMillis + first.arrivalSec * 1000L;
    }

    /** 두 번째 버스 도착 예정 시각(밀리초). 올 버스가 없으면 null */
    public Long secondArrivesAtMillis() {
        return second == null || second.arrivalSec == null ? null : receivedAtMillis + second.arrivalSec * 1000L;
    }

    @Override
    public String toString() {
        return routeName + "번 @" + stopName + " → 1번째: " + first + " / 2번째: " + second;
    }
}

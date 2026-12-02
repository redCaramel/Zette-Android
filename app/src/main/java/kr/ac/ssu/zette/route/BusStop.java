package kr.ac.ssu.zette.route;

/**
 * 서울시 노선별 경유 정류소 하나 (getStaionByRoute 결과에서 방향까지 골라낸 정류장).
 * 도착정보 조회(getArrival)에 그대로 넘길 수 있다.
 */
public class BusStop {
    public final String busRouteId;   // 노선 ID (예: 100100578)
    public final String routeName;    // 노선 이름 (예: 3321)
    public final String stId;         // 정류소 고유 ID (station, 예: 124000414)
    public final int ord;             // 노선 안에서의 정류소 순번 (seq, 예: 29)
    public final String arsId;        // 정류소 번호 (정류장 표지판의 5자리 번호, 예: 25361)
    public final String name;         // 정류소 이름 (예: 천일초교사거리)
    public final String direction;    // 진행 방면 (예: 강동구청)
    public final String nextStopName; // 이 노선에서 다음 정류소 이름, 마지막 정류소면 null
    public final double lng;          // 경도 (gpsX)
    public final double lat;          // 위도 (gpsY)

    public BusStop(String busRouteId, String routeName, String stId, int ord, String arsId,
                   String name, String direction, String nextStopName, double lng, double lat) {
        this.busRouteId = busRouteId;
        this.routeName = routeName;
        this.stId = stId;
        this.ord = ord;
        this.arsId = arsId;
        this.name = name;
        this.direction = direction;
        this.nextStopName = nextStopName;
        this.lng = lng;
        this.lat = lat;
    }

    @Override
    public String toString() {
        return routeName + "번 " + name + " (" + direction + " 방면, 순번 " + ord + ", stId " + stId + ")";
    }
}

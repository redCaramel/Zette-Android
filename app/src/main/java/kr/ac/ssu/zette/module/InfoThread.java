package kr.ac.ssu.zette.module;

/** 경로 결과의 첫 탑승 정보 묶음. 예전 정보 요청 API 는 LiveDeparture 로 대체되어 지웠다 */
public final class InfoThread {
    private InfoThread() {}

    /** 시각이 없으면 0을, 노선 표시명이 없으면 null을 사용한다. */
    public static final class Vehicle {
        public final String label;
        public final long boardAtMillis;
        public final long arrivesAtMillis;

        public Vehicle(String label, long boardAtMillis, long arrivesAtMillis) {
            this.label = label;
            this.boardAtMillis = boardAtMillis;
            this.arrivesAtMillis = arrivesAtMillis;
        }
    }

    /** 출발지에서 처음 탑승하는 정류장과 교통편의 정보. 도보 시간이 없으면 -1을 사용한다. */
    public static final class TransitDetails {
        public final String boardingStop;
        public final int walkToStopSeconds;
        public final Vehicle firstVehicle;
        public final Vehicle followingVehicle;

        public TransitDetails(String boardingStop, int walkToStopSeconds,
                Vehicle firstVehicle, Vehicle followingVehicle) {
            this.boardingStop = boardingStop;
            this.walkToStopSeconds = walkToStopSeconds;
            this.firstVehicle = firstVehicle;
            this.followingVehicle = followingVehicle;
        }
    }
}

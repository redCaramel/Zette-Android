package kr.ac.ssu.zette.module;

import androidx.annotation.Nullable;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 출발 추적 중인 일정의 최신 실시간 결과. 서비스가 다시 계산할 때마다 올리고, 07·Hero가 구독한다.
 * 서비스와 화면이 같은 프로세스라 메모리로 공유한다.
 */
public final class LiveDeparture {
    private static final Pattern POSITION = Pattern.compile("\\[(.+?)]");
    private static final MutableLiveData<Snapshot> latest = new MutableLiveData<>();

    private LiveDeparture() {
    }

    public static LiveData<Snapshot> observe() {
        return latest;
    }

    static void publish(Snapshot snapshot) {
        latest.postValue(snapshot);
    }

    static void clear() {
        latest.postValue(null);
    }

    public static final class Bus {
        public final String line;        // 버스는 노선 번호, 지하철은 "2호선"
        public final boolean subway;
        @Nullable
        public final String position;    // 예: "2번째 전" (제공될 때만)
        public final long arriveAtMillis;

        Bus(String line, boolean subway, @Nullable String position, long arriveAtMillis) {
            this.line = line;
            this.subway = subway;
            this.position = position;
            this.arriveAtMillis = arriveAtMillis;
        }
    }

    public static final class Snapshot {
        public final String eventId;     // ScheduleKey.encode()
        public final long departAtMillis;
        public final boolean late;
        @Nullable
        public final String boardStop;
        public final long walkMillis;    // 모르면 -1
        @Nullable
        public final String lines;       // 첫 구간에서 탈 수 있는 노선
        @Nullable
        public final Bus target;         // 타야 할 첫 차. 실시간 정보가 없으면 null
        public final List<Bus> upcoming; // 첫 정류장 도착 예정 (최대 3대)
        public final long updatedAtMillis;

        private Snapshot(String eventId, long departAtMillis, boolean late, @Nullable String boardStop,
                long walkMillis, @Nullable String lines, @Nullable Bus target, List<Bus> upcoming,
                long updatedAtMillis) {
            this.eventId = eventId;
            this.departAtMillis = departAtMillis;
            this.late = late;
            this.boardStop = boardStop;
            this.walkMillis = walkMillis;
            this.lines = lines;
            this.target = target;
            this.upcoming = upcoming;
            this.updatedAtMillis = updatedAtMillis;
        }
    }

    static Snapshot from(String eventId, CheckerThread.Plan plan, boolean live, boolean late, long now) {
        EventItinerary itinerary = plan.itinerary;
        EventItinerary.Ride first = itinerary == null || itinerary.rides.isEmpty() ? null : itinerary.rides.get(0);
        Bus target = live && first != null && first.line != null
                ? new Bus(first.line, !"BUS".equals(first.segment.type), null, first.boardAt) : null;
        List<Bus> upcoming = new ArrayList<>();
        if (itinerary != null) {
            for (RealtimeTransitApi.Arrival row : itinerary.firstStop) {
                if (row.etaSeconds == null) continue;
                boolean bus = row.mode == RealtimeTransitApi.Mode.BUS;
                upcoming.add(new Bus(bus ? row.busRouteName : row.lineId.substring(3) + "호선", !bus,
                        position(row.message), row.fetchedAtMillis + row.etaSeconds * 1000L));
            }
        }
        long walk = itinerary == null ? -1L : itinerary.walkToStopMillis >= 0 ? itinerary.walkToStopMillis
                : itinerary.route.walkToFirstStopSec * 1000L;
        return new Snapshot(eventId, plan.departAtMillis, late,
                first == null ? null : first.segment.boardStopName, walk,
                first == null || first.segment.lineNames.isEmpty() ? null
                        : String.join(" · ", first.segment.lineNames),
                target, Collections.unmodifiableList(upcoming), now);
    }

    // 서울 버스 도착 문구 "3분20초후[2번째 전]"에서 위치만 꺼낸다
    @Nullable
    static String position(@Nullable String message) {
        if (message == null) return null;
        Matcher matcher = POSITION.matcher(message);
        return matcher.find() ? matcher.group(1) : null;
    }
}

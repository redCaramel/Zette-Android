package kr.ac.ssu.zette.module;

import android.content.Context;
import android.location.Location;
import android.util.Log;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import kr.ac.ssu.zette.data.local.ScheduleRepository;
import kr.ac.ssu.zette.data.local.ZetteData;
import kr.ac.ssu.zette.dto.ComputedRoute;
import kr.ac.ssu.zette.dto.Schedule;
import kr.ac.ssu.zette.dto.ScheduleKey;
import kr.ac.ssu.zette.dto.ScheduleStatus;
import kr.ac.ssu.zette.widget.ZetteWidget;

/** 다음 방문 일정의 출발 시각을 계산한다. */
public final class CheckerThread implements Runnable, AutoCloseable {
    private static final String TAG = "CheckerThread";
    private static final int LOOKAHEAD_DAYS = 7;
    static final long GPS_TIMEOUT = 10_000L;
    static final long ROUTE_TIMEOUT = 15_000L;
    // 알람으로 깨어난 직후 바로 추적을 시작할 수 있게 깨우는 시각보다 조금 넓게
    private static final long CALLER_WINDOW = DepartureAlarm.LEAD + TimeUnit.MINUTES.toMillis(5);
    /** 일정 장소 좌표로 대중교통 경로를 조회한다. 콜백은 CheckerThread의 작업 실행기에 넣지 않는다. */
    public interface RouteSource {
        CompletableFuture<RouteResult> find(double originLng, double originLat,
                double destinationLng, double destinationLat,
                long earliestDepartureMillis, long arriveByMillis);
    }

    public static final class Trip {
        // 문 앞에서 나가는 시각과 목적지에 도착하는 시각. 도보·환승을 포함한다.
        public final long departAtMillis;
        public final long arriveAtMillis;
        public final InfoThread.TransitDetails transit;

        public Trip(long departAtMillis, long arriveAtMillis) {
            this(departAtMillis, arriveAtMillis, null);
        }

        public Trip(long departAtMillis, long arriveAtMillis, InfoThread.TransitDetails transit) {
            this.departAtMillis = departAtMillis;
            this.arriveAtMillis = arriveAtMillis;
            this.transit = transit;
        }
    }

    public static final class RouteResult {
        final List<Trip> trips;
        final long totalTimeSec;
        final Long arrivalTimeMillis;
        final List<kr.ac.ssu.zette.route.RouteResult> alternatives;
        final kr.ac.ssu.zette.route.RouteResult primaryRoute;

        final InfoThread.TransitDetails transit;

        private RouteResult(List<Trip> trips, long totalTimeSec, InfoThread.TransitDetails transit,
                Long arrivalTimeMillis, List<kr.ac.ssu.zette.route.RouteResult> alternatives,
                kr.ac.ssu.zette.route.RouteResult primaryRoute) {
            this.trips = trips;
            this.totalTimeSec = totalTimeSec;
            this.transit = transit;
            this.arrivalTimeMillis = arrivalTimeMillis;
            this.alternatives = alternatives;
            this.primaryRoute = primaryRoute;
        }

        /** 빈 목록은 조건을 충족하는 편이 없다는 조회 결과다. */
        public static RouteResult scheduled(List<Trip> trips) {
            return new RouteResult(new ArrayList<>(trips), 0L, null, null, Collections.emptyList(), null);
        }

        public static RouteResult estimate(long totalTimeSec) {
            return estimate(totalTimeSec, null);
        }

        public static RouteResult estimate(long totalTimeSec, InfoThread.TransitDetails transit) {
            return estimate(totalTimeSec, transit, null);
        }

        public static RouteResult estimate(long totalTimeSec, InfoThread.TransitDetails transit,
                Long arrivalTimeMillis) {
            return estimate(totalTimeSec, transit, arrivalTimeMillis, null);
        }

        static RouteResult estimate(long totalTimeSec, InfoThread.TransitDetails transit,
                Long arrivalTimeMillis, kr.ac.ssu.zette.route.RouteResult primaryRoute) {
            if (totalTimeSec <= 0 || totalTimeSec > Long.MAX_VALUE / 1000L) {
                throw new IllegalArgumentException("유효한 이동 시간이 필요합니다.");
            }
            return new RouteResult(null, totalTimeSec, transit, arrivalTimeMillis,
                    primaryRoute == null ? Collections.emptyList() : primaryRoute.getAlternatives(), primaryRoute);
        }
    }

    public static final class Plan {
        public final String eventId;
        public final String title;
        public final long appointmentMillis;
        public final long departAtMillis;
        public final boolean estimated;
        public final InfoThread.TransitDetails transit;
        public final List<kr.ac.ssu.zette.route.RouteResult> alternatives;
        final EventItinerary itinerary;

        Plan(String eventId, String title, long appointmentMillis,
                long departAtMillis, boolean estimated, InfoThread.TransitDetails transit) {
            this(eventId, title, appointmentMillis, departAtMillis, estimated, transit, Collections.emptyList());
        }

        Plan(String eventId, String title, long appointmentMillis, long departAtMillis,
                boolean estimated, InfoThread.TransitDetails transit,
                List<kr.ac.ssu.zette.route.RouteResult> alternatives) {
            this(eventId, title, appointmentMillis, departAtMillis, estimated, transit, alternatives, null);
        }

        Plan(String eventId, String title, long appointmentMillis, long departAtMillis,
                boolean estimated, InfoThread.TransitDetails transit,
                List<kr.ac.ssu.zette.route.RouteResult> alternatives, EventItinerary itinerary) {
            this.eventId = eventId;
            this.title = title;
            this.appointmentMillis = appointmentMillis;
            this.departAtMillis = departAtMillis;
            this.estimated = estimated;
            this.transit = transit;
            this.alternatives = alternatives;
            this.itinerary = itinerary;
        }

        String occurrenceId() {
            return eventId + ":" + appointmentMillis;
        }
    }

    private final Context context;
    private final GpsReader gpsReader;
    private final RouteSource routes;
    private final Map<String, CallerThread> callers = new HashMap<>();
    private final Map<String, NotifiedPlan> notifiedPlans = new ConcurrentHashMap<>();
    private volatile Plan checkerPlan;
    private final RealtimeTransitApi realtime;
    private boolean closed;
    private volatile Runnable onCallerFinished;

    private static final class NotifiedPlan {
        final Plan plan;
        final long sentAt;

        NotifiedPlan(Plan plan, long sentAt) {
            this.plan = plan;
            this.sentAt = sentAt;
        }
    }

    // 기존 서비스에서 쓰는 위치·캘린더 조회용 생성자.
    public CheckerThread(Context context, GpsReader gpsReader) {
        this(context, gpsReader, null);
    }

    public CheckerThread(Context context, GpsReader gpsReader, RouteSource routes) {
        this(context, gpsReader, routes, null);
    }

    CheckerThread(Context context, GpsReader gpsReader, RouteSource routes, RealtimeTransitApi realtime) {
        this.context = context.getApplicationContext();
        this.gpsReader = gpsReader;
        this.routes = routes;
        this.realtime = realtime;
    }

    @Override
    public void run() {
        try {
            Event event = readEvent(context, System.currentTimeMillis(), null);
            Plan previousEstimate = checkerPlan;
            if (event == null || previousEstimate != null && (!previousEstimate.eventId.equals(event.id)
                    || previousEstimate.appointmentMillis != event.start)) checkerPlan = null;
            if (event == null || hasCaller(event.id)
                    || (routes != null && CallerThread.wasNotified(context, event))) {
                return;
            }

            GpsReader.Result gps = gpsReader.read(GPS_TIMEOUT);
            if (Thread.currentThread().isInterrupted()) return;
            if (!gps.isSuccess()) {
                Log.w(TAG, "위치 조회 실패. 오류 코드 " + gps.code);
                return;
            }
            if (routes == null) {
                Log.d(TAG, "위치와 다음 방문 일정 조회 완료");
                return;
            }

            Location origin = gps.location;
            long now = System.currentTimeMillis();
            if (now >= event.start) return;
            RouteResult result = routes.find(origin.getLongitude(), origin.getLatitude(),
                    event.destLng, event.destLat, now, event.start).get(ROUTE_TIMEOUT, TimeUnit.MILLISECONDS);
            long resolvedAt = System.currentTimeMillis();
            if (!Thread.currentThread().isInterrupted() && resolvedAt < event.start) {
                Plan plan = selectCallerPlan(event, result, resolvedAt);
                checkerPlan = plan;
                saveComputed(context, event, plan, null, resolvedAt);
                if (shouldStartCaller(plan, result, resolvedAt, event.bufferMillis)) {
                    startCaller(event, plan);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | ExecutionException | RuntimeException e) {
            // 일시적인 실패는 이미 계산한 출발 계획을 취소하지 않는다.
            Log.w(TAG, "일정 또는 경로 조회 실패", e);
        }
    }

    static boolean shouldStartCaller(Plan plan, RouteResult result, long now, long bufferMillis) {
        long target = plan == null ? 0 : plan.appointmentMillis;
        if (result.primaryRoute != null) target -= bufferMillis;
        return plan != null && (plan.departAtMillis - now <= CALLER_WINDOW
                || (result.arrivalTimeMillis != null && result.arrivalTimeMillis >= target - CALLER_WINDOW));
    }

    private synchronized boolean hasCaller(String eventId) {
        callers.values().removeIf(caller -> !caller.isAlive());
        return closed || callers.containsKey(eventId);
    }

    private synchronized void startCaller(Event event, Plan plan) {
        if (closed || callers.containsKey(event.id)) return;
        CallerThread caller = new CallerThread(context, gpsReader, routes, event, plan, realtime,
                this::saveNotifiedPlan, this::callerFinished);
        callers.put(event.id, caller);
        caller.start();
    }

    void setOnCallerFinished(Runnable listener) {
        onCallerFinished = listener;
    }

    private void callerFinished(CallerThread caller) {
        synchronized (this) {
            callers.values().remove(caller);
        }
        Runnable listener = onCallerFinished;
        if (listener != null) listener.run();
    }

    synchronized boolean hasActiveCaller() {
        callers.values().removeIf(caller -> !caller.isAlive());
        return !callers.isEmpty();
    }

    synchronized void refreshCallers() {
        checkerPlan = null;
        for (CallerThread caller : callers.values()) {
            caller.requestRefresh();
        }
    }

    private void saveNotifiedPlan(Plan plan, long sentAt) {
        if (plan.itinerary == null || plan.itinerary.arrivalAt <= sentAt) return;
        notifiedPlans.put(plan.occurrenceId(), new NotifiedPlan(plan, sentAt));
        notifiedPlans.entrySet().removeIf(entry -> entry.getValue().plan.itinerary.arrivalAt <= sentAt);
    }

    synchronized InfoThread.CurrentEventInfo currentEventInfo(long now) {
        notifiedPlans.entrySet().removeIf(entry -> entry.getValue().plan.itinerary.arrivalAt <= now);
        NotifiedPlan latest = null;
        for (NotifiedPlan entry : notifiedPlans.values()) {
            if (entry.plan.itinerary.arrivalAt > now && (latest == null || entry.sentAt > latest.sentAt)) {
                latest = entry;
            }
        }
        if (latest != null) return InfoThread.CurrentEventInfo.fromPlan(latest.plan, "notified", now);

        Plan active = null;
        boolean hasActiveCaller = false;
        for (CallerThread caller : callers.values()) {
            if (!caller.isAlive()) continue;
            hasActiveCaller = true;
            Plan candidate = caller.currentPlan();
            if (candidate != null && candidate.appointmentMillis > now
                    && (active == null || candidate.appointmentMillis < active.appointmentMillis)) {
                active = candidate;
            }
        }
        if (hasActiveCaller) return InfoThread.CurrentEventInfo.fromPlan(active, "caller", now);
        Plan estimate = checkerPlan;
        if (estimate != null && estimate.appointmentMillis > now
                && (estimate.itinerary == null || estimate.itinerary.arrivalAt > now)) {
            return InfoThread.CurrentEventInfo.fromPlan(estimate, "checker", now);
        }
        return InfoThread.CurrentEventInfo.fromPlan(null, null, now);
    }

    @Override
    public synchronized void close() {
        closed = true;
        for (CallerThread caller : callers.values()) {
            caller.interrupt();
        }
        callers.clear();
    }

    static Plan selectCallerPlan(Event event, RouteResult result, long earliest) {
        if (result.primaryRoute == null) return selectPlan(event, result, earliest);
        long departure = event.start - event.bufferMillis - result.totalTimeSec * 1000L;
        return new Plan(event.id, event.title, event.start, departure, true, result.transit,
                result.alternatives, EventItinerary.estimate(result.primaryRoute, departure));
    }

    static Plan selectPlan(Event event, RouteResult result, long earliest) {
        if (result.trips == null) {
            long departAt = event.start - result.totalTimeSec * 1000L;
            return new Plan(event.id, event.title, event.start, departAt, true, result.transit,
                    result.alternatives);
        }

        Trip latest = null;
        for (Trip trip : result.trips) {
            if (trip.departAtMillis >= earliest && trip.arriveAtMillis >= trip.departAtMillis
                    && trip.arriveAtMillis <= event.start
                    && (latest == null || trip.departAtMillis > latest.departAtMillis
                    || (trip.departAtMillis == latest.departAtMillis
                    && trip.arriveAtMillis < latest.arriveAtMillis))) {
                latest = trip;
            }
        }
        return latest == null ? null
                : new Plan(event.id, event.title, event.start, latest.departAtMillis, false, latest.transit);
    }

    // shortcut: 같은 값 재저장은 프로세스 메모리로만 거른다, 데이터 초기화 직후엔 다음 변경 때까지 비어 있을 수 있음
    private static final Map<String, String> savedComputed = new ConcurrentHashMap<>();

    /**
     * 계산한 출발 계획을 일정에 저장해 Hero·위젯·07·캘린더가 읽게 한다. 바뀐 경우에만 쓴다.
     * late가 null이면 상태는 건드리지 않고, true/false면 LATE ↔ RESERVED를 맞춘다.
     */
    static void saveComputed(Context context, Event event, Plan plan, Boolean late, long now) {
        if (plan == null) return;
        try {
            Integer travel = plan.itinerary == null ? null
                    : (int) Math.max(1L, (plan.itinerary.arrivalAt - plan.departAtMillis + 59_999L) / 60_000L);
            String summary = routeSummary(plan);
            long departMinute = plan.departAtMillis / 60_000L;
            boolean toLate = Boolean.TRUE.equals(late) && event.status != ScheduleStatus.LATE;
            boolean toReserved = Boolean.FALSE.equals(late) && event.status == ScheduleStatus.LATE;
            String value = departMinute + "|" + travel + "|" + summary;
            if (value.equals(savedComputed.get(event.id)) && !toLate && !toReserved) return;

            kr.ac.ssu.zette.data.ScheduleSource source = ZetteData.get(context).scheduleSource();
            ScheduleKey key = ScheduleKey.decode(event.id);
            source.updateComputed(key, new ComputedRoute(toLocal(plan.departAtMillis), travel, summary,
                    toLocal(now)));
            if (toLate) {
                // 지금 출발해도 늦을 때: 지금 + 이동 시간에 도착
                source.updateStatus(key, ScheduleStatus.LATE,
                        travel == null ? null : toLocal(now + travel * 60_000L));
            } else if (toReserved) {
                source.updateStatus(key, ScheduleStatus.RESERVED, null);
            }
            savedComputed.put(event.id, value);
            ZetteWidget.update(context);
        } catch (RuntimeException e) {
            Log.w(TAG, "계산 결과 저장 실패", e);
        }
    }

    // 탈것 순서. 실시간으로 고른 노선이 있으면 그 노선을 쓴다. 예: "152번 버스 → 2호선"
    static String routeSummary(Plan plan) {
        if (plan.itinerary == null) return null;
        Map<kr.ac.ssu.zette.route.RouteResult.Segment, String> chosen = new HashMap<>();
        for (EventItinerary.Ride ride : plan.itinerary.rides) chosen.put(ride.segment, ride.line);
        List<String> parts = new ArrayList<>();
        for (kr.ac.ssu.zette.route.RouteResult.Segment segment : plan.itinerary.route.getSegments()) {
            if ("WALKING".equals(segment.type)) continue;
            String line = chosen.get(segment);
            if (line == null && !segment.lineNames.isEmpty()) line = segment.lineNames.get(0);
            if (line == null) continue;
            parts.add("BUS".equals(segment.type) && !line.endsWith("버스") ? line + "번 버스" : line);
        }
        return parts.isEmpty() ? "도보" : String.join(" → ", parts);
    }

    private static LocalDateTime toLocal(long millis) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault());
    }

    // id가 null이면 출발 대상인 다음 일정, 아니면 그 키의 장소 있는 일정
    static Event readEvent(Context context, long now, String eventId) {
        Event event = scan(context, now, eventId);
        return eventId == null || event == null || event.hasPlace ? event : null;
    }

    // 추적 중인 일정의 최신 상태 (예약 해제돼도 돌려준다, 삭제·지남은 null)
    static Event readTrackedEvent(Context context, long now, Event event) {
        return scan(context, now, event.id);
    }

    private static Event scan(Context context, long now, String eventId) {
        ScheduleRepository schedules = ZetteData.get(context).schedules;
        LocalDate today = LocalDate.now();
        for (int day = 0; day <= LOOKAHEAD_DAYS; day++) {
            for (Schedule schedule : schedules.getSchedulesOn(today.plusDays(day))) {
                Event event = Event.of(schedule);
                if (event == null || event.start < now) continue;
                // 다음 일정을 찾을 때는 이미 알린 회차를 건너뛴다
                if (eventId == null ? event.eligibleForDeparture && !CallerThread.wasNotified(context, event)
                        : eventId.equals(event.id)) return event;
            }
        }
        return null;
    }

    static final class Event {
        final String id;
        final String title;
        final String destination;
        final double destLng;
        final double destLat;
        final boolean hasPlace;
        final long start;
        final long bufferMillis; // 일정별 도착 여유
        final ScheduleStatus status;
        final Long travelMillis; // 저장된 계산 결과의 이동 시간 (없으면 null)
        final boolean eligibleForDeparture;

        private Event(String id, String title, String destination, double destLng, double destLat,
                boolean hasPlace, long start, long bufferMillis, ScheduleStatus status,
                Long travelMillis, boolean eligibleForDeparture) {
            this.id = id;
            this.title = title;
            this.destination = destination;
            this.destLng = destLng;
            this.destLat = destLat;
            this.hasPlace = hasPlace;
            this.start = start;
            this.bufferMillis = bufferMillis;
            this.status = status;
            this.travelMillis = travelMillis;
            this.eligibleForDeparture = eligibleForDeparture;
        }

        static Event of(Schedule s) {
            if (s.date == null || s.arrivalTime == null) return null;
            long start = LocalDateTime.of(s.date, s.arrivalTime)
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
            boolean hasPlace = s.place != null;
            String name = hasPlace && s.place.name != null ? s.place.name.trim() : "";
            return new Event(s.key().encode(), s.name, name,
                    hasPlace ? s.place.lng : 0, hasPlace ? s.place.lat : 0, hasPlace, start,
                    TimeUnit.MINUTES.toMillis(Math.max(0, s.arrivalBuffer)), s.status,
                    s.computed == null || s.computed.travelMinutes == null ? null
                            : TimeUnit.MINUTES.toMillis(s.computed.travelMinutes),
                    s.activated && s.status != ScheduleStatus.DONE && hasPlace);
        }
    }
}

package kr.ac.ssu.zette.module;

import android.content.Context;
import android.content.SharedPreferences;
import android.location.Location;
import android.util.Log;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import kr.ac.ssu.zette.data.local.ZetteData;
import kr.ac.ssu.zette.dto.ScheduleKey;
import kr.ac.ssu.zette.dto.ScheduleStatus;
import kr.ac.ssu.zette.route.KakaoRouteParser;
import kr.ac.ssu.zette.route.RouteResult;
import kr.ac.ssu.zette.widget.ZetteWidget;

/** 한 일정의 출발 계획을 다시 계산하고 알림을 한 번 보낸다. 알림·출발이 끝나면 스레드도 끝난다. */
public final class CallerThread extends Thread {
    private static final String TAG = "CallerThread";
    private static final String PREFS = "departure_reminder_state";
    private static final String LEGACY_SENT = "last_notified_occurrence";
    private static final String SENT_PREFIX = "notified:";
    // 알림 후 조용히 추적을 이어갈 끝 시각과 그 상한. 서비스가 다시 켜져도 이 시각까지는 이어서 추적한다
    private static final String FOLLOW_PREFIX = "follow:";
    private static final String FOLLOW_CAP_PREFIX = "followcap:";
    private static final long MINUTE = 60_000L;
    private static final long RETRY_INTERVAL = MINUTE;
    // 예상 출발 30분 전부터 1분마다 실시간 도착 정보를 본다
    private static final long REALTIME_WINDOW = 30 * MINUTE;
    // 출발 시각보다 이만큼 먼저 알린다 (나갈 준비 시간)
    static final long NOTICE = 5 * MINUTE;
    private static final long REALTIME_TIMEOUT = 12_000L;
    // 알림 뒤에도 버스를 탈 때까지 실시간 정보를 갱신한다 (알림 시각 + 30분, 약속 시각을 넘지 않음)
    static final long FOLLOW_MAX = 30 * MINUTE;
    private static final long BOARD_SLACK = 2 * MINUTE;    // 탈 차 도착 뒤 여유
    private static final long WALK_SLACK = 10 * MINUTE;    // 정류장까지 걷고 기다리는 여유

    private final Context context;
    private final GpsReader gpsReader;
    private final CheckerThread.RouteSource routes;
    private final RealtimeDeparturePlanner realtimePlanner;
    private final Consumer<CallerThread> onFinished;
    private final Object refreshLock = new Object();

    private boolean refreshRequested;
    private CheckerThread.Event event;
    private CheckerThread.Plan plan;
    private boolean noOnTimeRoute;
    // plan이 실시간 도착 정보로 계산됐는지, 그중 당장 오는 버스를 타야 하는지
    private boolean live;
    private boolean boardNow;
    // 알림으로 안내한 경로 (그 전에는 매번 가장 늦게 출발해도 되는 경로를 새로 고른다)
    private String fixedRoute;
    // 탑승 감지용 직전 위치 (정확하고 새것만), 그 위치가 찍힌 시각, 쓸 위치가 없던 확인 횟수
    private Location lastFix;
    private long lastFixAt;
    private int missedFixes;
    private android.os.PowerManager.WakeLock wake;

    CallerThread(Context context, GpsReader gpsReader, CheckerThread.RouteSource routes,
            CheckerThread.Event event, CheckerThread.Plan plan, RealtimeTransitApi realtime,
            Consumer<CallerThread> onFinished) {
        super("departure-" + event.id);
        this.context = context.getApplicationContext();
        this.gpsReader = gpsReader;
        this.routes = routes;
        this.realtimePlanner = realtime == null ? null : new RealtimeDeparturePlanner(realtime);
        this.onFinished = onFinished;
        this.event = event;
        this.plan = plan;
    }

    void requestRefresh() {
        synchronized (refreshLock) {
            refreshRequested = true;
            refreshLock.notifyAll();
        }
    }

    @Override
    public void run() {
        // 화면이 꺼져 CPU 가 잠들면 1분 간격 재계산과 출발 알림 시각이 밀린다. 추적하는 동안만 깨워 둔다
        android.os.PowerManager power = context.getSystemService(android.os.PowerManager.class);
        wake = power == null ? null : power.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "zette:caller");
        if (wake != null) wake.setReferenceCounted(false);   // 탑승 뒤 다시 잡으면 시간만 늘린다
        try {
            // shortcut: 시작 때의 약속 시각 + 1분까지만 잡는다. 추적 중 약속이 늦춰지면 그 뒤는 잠들 수 있음
            if (wake != null) wake.acquire(Math.max(MINUTE, event.start - System.currentTimeMillis() + MINUTE));
            track();
        } finally {
            if (wake != null && wake.isHeld()) wake.release();
            LiveDeparture.clear(event.id);
            refreshWidget();
            onFinished.accept(this);
        }
    }

    private void track() {
        boolean sent = wasNotified(context, event);
        while (!isInterrupted()) {
            try {
                long now = System.currentTimeMillis();
                CheckerThread.Event updated = CheckerThread.readTrackedEvent(context, now, event);
                if (updated == null) return;
                if (updated.start != event.start || updated.bufferMillis != event.bufferMillis
                        || !Objects.equals(updated.destination, event.destination)
                        || updated.destLng != event.destLng || updated.destLat != event.destLat) {
                    plan = null;
                    noOnTimeRoute = false;
                    live = false;
                    boardNow = false;
                    fixedRoute = null;
                }
                event = updated;
                // 알림을 보낸 뒤에는 버스를 탈 때까지(저장된 추적 끝 시각) 조용히 갱신만 한다
                boolean updating = sent && now < followUntil(context, event);
                // 예약이 꺼졌거나 알림 후 추적 끝 시각이 지나면 추적을 끝낸다
                if (!event.eligibleForDeparture || sent && !updating) {
                    Log.d(CheckerThread.ROUTE_LOG, "caller: " + event.id + " 추적 끝 ("
                            + (event.eligibleForDeparture ? "알림 후 추적 시간 지남" : "예약 꺼짐·완료") + ")");
                    return;
                }

                if (!updating) {
                    // 예상 기준 출발 시각에 깨어났으면 재계산 전에 바로 알린다
                    synchronized (refreshLock) {
                        if (isInterrupted()) return;
                        if (refreshRequested) {
                            refreshRequested = false;
                            continue;
                        }
                        sent = !live && notifyIfDue(now);
                    }
                    if (sent) continue;
                }

                long checkStartedAt = now;
                GpsReader.Result gps = null;
                if (updating) {
                    // 알림 후: 탔으면 경로를 다시 찾지 않고 하차·환승 안내로 넘어간다
                    gps = gpsReader.read(Math.min(CheckerThread.GPS_TIMEOUT, Math.max(1L, event.start - now)));
                    if (isInterrupted()) return;
                    if (boarded(gps, System.currentTimeMillis())) {
                        ride(System.currentTimeMillis());
                        return;
                    }
                }
                boolean refreshed = recalculate(event.start, gps);
                now = System.currentTimeMillis();
                // 알림 후에는 지각 여부를 바꾸지 않는다 (탑승을 못 알아챘으면 차 안 위치로 계산해 지각으로 오판한다)
                CheckerThread.saveComputed(context, event, plan, updating ? null : noOnTimeRoute, now);
                // 갱신에 실패하면(GPS·경로 실패) 지난 차를 새 결과처럼 다시 올리지 않는다. 화면은 updatedAt 으로 오래됨을 안다
                // 도보 경로는 탈 차가 없어 올리지 않는다 (Hero 가 "탈 수 있는 차 없음" 대신 "지금 출발하세요"를 보이게)
                boolean walkOnly = plan != null && plan.itinerary != null && "WALK".equals(plan.itinerary.route.mode);
                if (plan != null && refreshed && !walkOnly) {
                    LiveDeparture.publish(LiveDeparture.from(event.id, plan, live, noOnTimeRoute, now));
                    refreshWidget();
                }
                synchronized (refreshLock) {
                    if (isInterrupted()) return;
                    if (refreshRequested) {
                        refreshRequested = false;
                        continue;
                    }
                    if (updating) {
                        if (live && boardNow && !noOnTimeRoute) sendNotification(now, true);
                        if (plan != null) extendFollow(plan, now);
                    } else {
                        sent = notifyIfDue(now);
                    }
                }
                long nextCheck = checkStartedAt + checkDelay(plan, checkStartedAt);
                if (!live && plan != null && plan.departAtMillis - NOTICE > now) {
                    nextCheck = Math.min(nextCheck, plan.departAtMillis - NOTICE);
                }
                waitForRefresh(Math.min(nextCheck, event.start) - now);
            } catch (InterruptedException e) {
                interrupt();
                return;
            } catch (RuntimeException e) {
                // 일정 조회 실패 중에는 일정 상태를 확인할 수 없으므로 다음 확인까지 유지한다.
                Log.w(TAG, "출발 알림 확인 실패", e);
                if (System.currentTimeMillis() >= event.start) return;
                try {
                    waitForRefresh(RETRY_INTERVAL);
                } catch (InterruptedException interrupted) {
                    interrupt();
                    return;
                }
            }
        }
    }

    // gps: 이미 읽은 위치 (null 이면 여기서 읽는다)
    private boolean recalculate(long deadline, GpsReader.Result gps) throws InterruptedException {
        try {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) return false;
            if (gps == null) gps = gpsReader.read(Math.min(CheckerThread.GPS_TIMEOUT, remaining));
            if (isInterrupted()) throw new InterruptedException();
            if (!gps.isSuccess()) {
                Log.w(CheckerThread.ROUTE_LOG, "caller: " + event.id + " 위치 조회 실패, 코드 " + gps.code + " → 이번 실시간 갱신 건너뜀");
                return false;
            }
            Location origin = gps.location;
            if (usable(origin)) {
                lastFix = origin;
                lastFixAt = fixTime(origin);
            }
            long now = System.currentTimeMillis();
            if (now >= deadline) return false;

            CheckerThread.RouteResult route = routes.find(origin.getLongitude(),
                    origin.getLatitude(), event.destLng, event.destLat, now, event.start)
                    .get(Math.min(CheckerThread.ROUTE_TIMEOUT, deadline - now), TimeUnit.MILLISECONDS);
            now = System.currentTimeMillis();
            CheckerThread.Plan estimate = CheckerThread.selectCallerPlan(event, route, now);
            boolean inWindow = estimate != null && estimate.departAtMillis - now <= REALTIME_WINDOW;
            boolean walkOnly = route.primaryRoute != null && "WALK".equals(route.primaryRoute.mode);
            if (realtimePlanner == null || route.primaryRoute == null || walkOnly || !inWindow || now >= deadline) {
                Log.d(CheckerThread.ROUTE_LOG, "caller: " + event.id + " 실시간 조회 안 함 ("
                        + (realtimePlanner == null ? "실시간 키 없음" : route.primaryRoute == null ? "대중교통 경로 없음"
                        : walkOnly ? "도보 경로"
                        : !inWindow ? "출발 30분 전 아님" : "약속 시각 지남") + ")");
                plan = estimate;
                noOnTimeRoute = false;
                live = false;
                boardNow = false;
                return true;
            }
            RealtimeDeparturePlanner.Selection selection = realtimePlanner.select(event, route,
                    Math.min(deadline, now + REALTIME_TIMEOUT), fixedRoute);
            noOnTimeRoute = selection.allRoutesBlocked;
            Log.d(CheckerThread.ROUTE_LOG, "caller: " + event.id + " 실시간 결과 " + (selection.plan != null
                    ? "탈 차 있음, 출발 " + CheckerThread.toLocal(selection.plan.departAtMillis)
                    + (selection.allRoutesBlocked ? " (지각)" : "") : "탈 수 있는 차 정보 없음"));
            if (selection.plan != null) {
                plan = selection.plan;
                live = true;
                boardNow = selection.boardNow;
                return true;
            }
            if (noOnTimeRoute || plan == null || estimate.departAtMillis < plan.departAtMillis) {
                // 실시간 응답이 없을 때는 시각을 앞당길 수 있지만 기존 알림을 미루지 않는다.
                plan = estimate;
            }
            live = false;
            boardNow = false;
            return true;
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            Log.w(CheckerThread.ROUTE_LOG, "caller: 경로 재계산 실패 (" + e.getClass().getSimpleName() + ")", e);
            return false;
        }
    }

    // 알림 후 탑승 감지: 버스는 이동 속도·방향으로, 지하철은 역 근처에서 위치가 끊긴 것으로 본다
    // shortcut: 알림 전에 미리 타고 떠난 경우는 감지하지 않는다 (알림 후 추적 안에서만 본다)
    private boolean boarded(GpsReader.Result gps, long now) {
        // 부정확한(셀 기반)·오래된 위치는 "위치 없음"으로 센다
        Location at = gps.isSuccess() && usable(gps.location) ? gps.location : null;
        missedFixes = at == null ? missedFixes + 1 : 0;
        EventItinerary itinerary = plan == null ? null : plan.itinerary;
        if (itinerary == null || itinerary.rides.isEmpty() || lastFix == null) return false;
        EventItinerary.Ride first = itinerary.rides.get(0);
        RouteResult.Segment s = first.segment;
        if (s.startLng == null || s.startLat == null || s.endLng == null || s.endLat == null) return false;
        if (at != null) {
            return RideGuide.movedLikeRiding(fixTime(at), first.boardAt, lastFixAt, lastFix.getLongitude(),
                    lastFix.getLatitude(), at.getLongitude(), at.getLatitude(), s.endLng, s.endLat);
        }
        // 역 근처 건물에 들어가 한 번 끊긴 것과 구분하려고 두 번 연속일 때만
        return "SUBWAY".equals(s.type) && missedFixes >= RideGuide.UNDERGROUND_MISSES
                && RideGuide.wentUnderground(now, first.boardAt,
                        lastFix.getLongitude(), lastFix.getLatitude(), s.startLng, s.startLat);
    }

    private static boolean usable(Location location) {
        return location != null && RideGuide.usableFix(location.hasAccuracy(), location.getAccuracy(),
                (android.os.SystemClock.elapsedRealtimeNanos() - location.getElapsedRealtimeNanos()) / 1_000_000L);
    }

    // 위치가 찍힌 시각 (읽은 시각이 아니라)
    private static long fixTime(Location location) {
        return System.currentTimeMillis()
                - (android.os.SystemClock.elapsedRealtimeNanos() - location.getElapsedRealtimeNanos()) / 1_000_000L;
    }

    // 탑승 뒤: 경로를 다시 찾지 않고 정해 둔 구간을 따라 내리기 전·환승 때 알린다
    // shortcut: 환승한 차를 실제로 탔는지는 보지 않는다 (놓치면 하차 알림이 늦어지고, 버스는 위치로 일부 보정)
    private void ride(long now) throws InterruptedException {
        EventItinerary itinerary = plan.itinerary;
        EventItinerary.Ride first = itinerary.rides.get(0);
        List<RouteResult.Segment> segments = itinerary.route.getSegments();
        int index = segments.indexOf(first.segment);
        long boardedAt = Math.min(now, Math.max(first.boardAt, now - MINUTE));
        long outerWalk = itinerary.route.totalTimeSec;
        for (RouteResult.Segment segment : segments) outerWalk -= segment.durationSec;
        long finalWalk = Math.max(0L, outerWalk - Math.max(0, itinerary.route.walkToFirstStopSec)) * 1000L;
        long arrival = boardedAt + finalWalk;
        for (int i = index; i < segments.size(); i++) arrival += segments.get(i).durationSec * 1000L;

        Log.d(CheckerThread.ROUTE_LOG, "caller: " + event.id + " 탑승 감지 (" + first.line + ", "
                + first.segment.boardStopName + ") → 하차·환승 안내, 도착 예정 " + CheckerThread.toLocal(arrival));
        LiveDeparture.clear(event.id);
        markMoving(arrival);
        refreshWidget();
        if (wake != null) wake.acquire(Math.max(MINUTE, arrival - now + 30 * MINUTE));

        long startAt = boardedAt;
        for (int i = index; i < segments.size(); i++) {
            RouteResult.Segment segment = segments.get(i);
            if ("WALKING".equals(segment.type)) continue;
            long off = waitForAlight(segment, startAt + segment.durationSec * 1000L);
            if (off == Long.MIN_VALUE) return;
            long walk = 0L;
            int next = i + 1;
            while (next < segments.size() && "WALKING".equals(segments.get(next).type)) {
                walk += segments.get(next++).durationSec * 1000L;
            }
            String message;
            if (next >= segments.size()) {
                message = segment.alightStopName + "에서 내리세요"
                        + (walk + finalWalk > 0 ? " · 목적지까지 걸어서 약 " + minutes(walk + finalWalk) + "분" : "");
            } else {
                RouteResult.Segment transfer = segments.get(next);
                EventItinerary.Ride vehicle = realtimePlanner == null ? null : realtimePlanner.nextVehicle(
                        transfer, off + walk, System.currentTimeMillis() + REALTIME_TIMEOUT);
                String line = vehicle != null ? vehicle.line : String.join("·", transfer.lineNames);
                message = segment.alightStopName + "에서 내려 " + (walk > 0 ? "걸어서 " + minutes(walk) + "분, " : "")
                        + ("BUS".equals(transfer.type) ? line + "번 버스" : line) + " 환승"
                        + (vehicle != null ? " · " + minutes(Math.max(0L, vehicle.boardAt - System.currentTimeMillis())) + "분 뒤 도착" : "");
                startAt = vehicle != null ? vehicle.boardAt : off + walk;
            }
            DepartureNotifier.cancel(context, plan.occurrenceId());
            DepartureNotifier.show(context, plan.occurrenceId(), "곧 내려요", message, false);
            Log.d(CheckerThread.ROUTE_LOG, "caller: " + event.id + " 하차 안내: " + message);
            i = next - 1;
        }
    }

    // 하차 알림 시각까지 기다리고 내릴 시각(어림)을 돌려준다. 일정이 꺼지거나 지워지면 MIN_VALUE
    private long waitForAlight(RouteResult.Segment segment, long alightAt) throws InterruptedException {
        while (true) {
            if (isInterrupted()) throw new InterruptedException();
            long now = System.currentTimeMillis();
            if (now < event.start) {
                CheckerThread.Event current = CheckerThread.readTrackedEvent(context, now, event);
                if (current == null || !current.eligibleForDeparture) return Long.MIN_VALUE;
            }
            // 하차 10분 전부터 1분마다 위치로 보정한다 (지하에서는 위치가 없어 시각으로만)
            if (now < alightAt - 10 * MINUTE) {
                waitForRefresh(alightAt - 10 * MINUTE - now);
                continue;
            }
            GpsReader.Result gps = gpsReader.read(CheckerThread.GPS_TIMEOUT);
            now = System.currentTimeMillis();
            Double distance = gps.isSuccess() && usable(gps.location) && segment.endLng != null && segment.endLat != null
                    ? KakaoRouteParser.distanceM(gps.location.getLongitude(), gps.location.getLatitude(),
                            segment.endLng, segment.endLat) : null;
            if (RideGuide.alightDue(now, alightAt, distance)) {
                boolean early = distance != null && distance <= RideGuide.ALIGHT_NEAR_M;
                return early ? Math.min(alightAt, now + RideGuide.ALIGHT_LEAD) : Math.max(alightAt, now);
            }
            waitForRefresh(MINUTE);
        }
    }

    // 위젯은 실시간 결과를 관찰하지 못해서 바뀔 때마다 다시 그린다
    private void refreshWidget() {
        try {
            ZetteWidget.update(context);
        } catch (RuntimeException e) {
            Log.w(CheckerThread.ROUTE_LOG, "caller: 위젯 갱신 실패", e);
        }
    }

    private void markMoving(long arrival) {
        try {
            ZetteData.get(context).scheduleSource().updateStatus(ScheduleKey.decode(event.id),
                    ScheduleStatus.MOVING, CheckerThread.toLocal(arrival));
        } catch (RuntimeException e) {
            Log.w(CheckerThread.ROUTE_LOG, "caller: 이동 중 상태 저장 실패", e);
        }
    }

    // 실시간 조회 구간 전에는 그 구간 시작까지 최대 5분 간격, 구간 안에서는 1분 간격
    static long checkDelay(CheckerThread.Plan plan, long now) {
        if (plan == null) return RETRY_INTERVAL;
        long untilWindow = plan.departAtMillis - now - REALTIME_WINDOW;
        return untilWindow > 0 ? Math.min(5 * MINUTE, untilWindow) : MINUTE;
    }

    private void waitForRefresh(long millis) throws InterruptedException {
        synchronized (refreshLock) {
            if (!refreshRequested && millis > 0) {
                refreshLock.wait(millis);
            }
            refreshRequested = false;
        }
    }

    static boolean wasNotified(Context context, CheckerThread.Event event) {
        String occurrence = event.id + ":" + event.start;
        SharedPreferences state = prefs(context);
        return state.contains(SENT_PREFIX + occurrence)
                || occurrence.equals(state.getString(LEGACY_SENT, ""));
    }

    // 실시간: 다음 버스로는 늦을 때 바로. 그 밖엔 출발 5분 전에. 제시간 경로 없음: 바로.
    private boolean notifyIfDue(long now) {
        synchronized (refreshLock) {
            if (isInterrupted() || refreshRequested || plan == null || now >= event.start) return false;
            boolean due = noOnTimeRoute || live && boardNow || now >= plan.departAtMillis - NOTICE;
            return due && sendNotification(now, false);
        }
    }

    private boolean sendNotification(long now, boolean silent) {
        String occurrence = plan.occurrenceId();
        String title = event.title == null ? "출발 알림" : event.title;
        if (!DepartureNotifier.show(context, occurrence, title, message(now), silent)) return false;
        if (!silent) {
            // 알림으로 안내한 경로는 그 뒤 실시간 재계산에서도 바꾸지 않는다
            if (plan.itinerary != null) fixedRoute = RealtimeDeparturePlanner.signature(plan.itinerary.route);
            long cap = Math.min(event.start, now + FOLLOW_MAX);
            long until = followUntil(plan, cap);
            markNotified(context, occurrence, event.start, until, cap);
            Log.d(CheckerThread.ROUTE_LOG, "caller: " + event.id + " 알림 보냄, " + CheckerThread.toLocal(until) + "까지 추적");
        }
        return true;
    }

    // 실시간 결과가 바뀌면 추적 끝 시각을 다시 잡는다 (알림 때 정한 상한은 넘지 않음)
    private void extendFollow(CheckerThread.Plan plan, long now) {
        String occurrence = plan.occurrenceId();
        SharedPreferences state = prefs(context);
        long cap = state.getLong(FOLLOW_CAP_PREFIX + occurrence, Math.min(event.start, now + FOLLOW_MAX));
        long until = followUntil(plan, cap);
        if (until != state.getLong(FOLLOW_PREFIX + occurrence, 0L)) {
            state.edit().putLong(FOLLOW_PREFIX + occurrence, until).apply();
            Log.d(CheckerThread.ROUTE_LOG, "caller: " + event.id + " 추적 끝 시각 " + CheckerThread.toLocal(until));
        }
    }

    private static long followUntil(CheckerThread.Plan plan, long cap) {
        EventItinerary itinerary = plan.itinerary;
        Long boardAt = itinerary != null && !itinerary.rides.isEmpty() ? itinerary.rides.get(0).boardAt : null;
        long walk = itinerary != null ? itinerary.walkToStopMillis : -1L;
        return followUntil(plan.departAtMillis, boardAt, walk, cap);
    }

    // 정류장까지 걸어가 기다리는 시간과 탈 차 도착 중 늦은 쪽 (차를 놓쳐도 다음 차까지 볼 수 있게), 상한 이내
    static long followUntil(long departAt, Long boardAt, long walkMillis, long cap) {
        long until = departAt + Math.max(0L, walkMillis) + WALK_SLACK;
        if (boardAt != null) until = Math.max(until, boardAt + BOARD_SLACK);
        return Math.min(until, cap);
    }

    // 알림 후 추적 끝 시각 (없으면 0)
    static long followUntil(Context context, CheckerThread.Event event) {
        return prefs(context).getLong(FOLLOW_PREFIX + event.id + ":" + event.start, 0L);
    }

    // 알림을 보냈지만 아직 버스를 탈 때까지 추적해야 하는 회차
    static boolean following(Context context, CheckerThread.Event event, long now) {
        return now < followUntil(context, event);
    }

    // 같은 회차는 다시 알리지 않도록 기록하고, 알림 후 추적 끝 시각을 남긴다 (지난 기록은 지운다)
    static void markNotified(Context context, String occurrence, long start, long followUntil, long followCap) {
        long now = System.currentTimeMillis();
        SharedPreferences state = prefs(context);
        SharedPreferences.Editor edit = state.edit();
        state.getAll().forEach((key, value) -> {
            if ((key.startsWith(SENT_PREFIX) || key.startsWith(FOLLOW_PREFIX) || key.startsWith(FOLLOW_CAP_PREFIX))
                    && value instanceof Long && (Long) value < now) {
                edit.remove(key);
            }
        });
        edit.putLong(SENT_PREFIX + occurrence, start)
                .putLong(FOLLOW_PREFIX + occurrence, followUntil)
                .putLong(FOLLOW_CAP_PREFIX + occurrence, followCap)
                .apply();
    }

    private String message(long now) {
        if (noOnTimeRoute) return "지금 출발해도 목표 시각까지 도착하기 어려워요.";
        long untilDeparture = plan.departAtMillis - now;
        String leave = untilDeparture <= 0L ? "지금 출발하세요"
                : "약 " + minutes(untilDeparture) + "분 뒤 출발하세요";
        EventItinerary.Ride ride = live && plan.itinerary != null
                && !plan.itinerary.rides.isEmpty() ? plan.itinerary.rides.get(0) : null;
        if (ride == null) {
            boolean walk = plan.itinerary != null && "WALK".equals(plan.itinerary.route.mode);
            return (walk ? "도보 경로 기준 · " : "예상 경로 기준 · ") + leave + ".";
        }
        String line = "BUS".equals(ride.segment.type) ? ride.line + "번 버스" : ride.line;
        return leave + " · " + line + " " + minutes(Math.max(0L, ride.boardAt - now)) + "분 뒤 도착";
    }

    private static long minutes(long millis) {
        return (millis + MINUTE - 1L) / MINUTE;
    }

    static void clearNotified(Context context) {
        prefs(context).edit().clear().apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}

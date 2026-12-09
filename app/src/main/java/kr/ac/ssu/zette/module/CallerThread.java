package kr.ac.ssu.zette.module;

import android.content.Context;
import android.content.SharedPreferences;
import android.location.Location;
import android.util.Log;

import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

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
    // 실시간 조회를 시작할 때 고른 경로
    private String fixedRoute;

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
        try {
            track();
        } finally {
            LiveDeparture.clear();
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
                if (updated.start != event.start || !Objects.equals(updated.destination, event.destination)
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
                recalculate(event.start);
                now = System.currentTimeMillis();
                CheckerThread.saveComputed(context, event, plan, noOnTimeRoute, now);
                if (plan != null) LiveDeparture.publish(LiveDeparture.from(event.id, plan, live, noOnTimeRoute, now));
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
                if (!live && plan != null && plan.departAtMillis > now) {
                    nextCheck = Math.min(nextCheck, plan.departAtMillis);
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

    private void recalculate(long deadline) throws InterruptedException {
        try {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) return;
            GpsReader.Result gps = gpsReader.read(Math.min(CheckerThread.GPS_TIMEOUT, remaining));
            if (isInterrupted()) throw new InterruptedException();
            if (!gps.isSuccess()) {
                Log.w(CheckerThread.ROUTE_LOG, "caller: " + event.id + " 위치 조회 실패, 코드 " + gps.code + " → 이번 실시간 갱신 건너뜀");
                return;
            }
            Location origin = gps.location;
            long now = System.currentTimeMillis();
            if (now >= deadline) return;

            CheckerThread.RouteResult route = routes.find(origin.getLongitude(),
                    origin.getLatitude(), event.destLng, event.destLat, now, event.start)
                    .get(Math.min(CheckerThread.ROUTE_TIMEOUT, deadline - now), TimeUnit.MILLISECONDS)
                    .prefer(event.routeType);
            now = System.currentTimeMillis();
            CheckerThread.Plan estimate = CheckerThread.selectCallerPlan(event, route, now);
            boolean inWindow = estimate != null && estimate.departAtMillis - now <= REALTIME_WINDOW;
            if (realtimePlanner == null || route.primaryRoute == null || !inWindow || now >= deadline) {
                Log.d(CheckerThread.ROUTE_LOG, "caller: " + event.id + " 실시간 조회 안 함 ("
                        + (realtimePlanner == null ? "실시간 키 없음" : route.primaryRoute == null ? "대중교통 경로 없음"
                        : !inWindow ? "출발 30분 전 아님" : "약속 시각 지남") + ")");
                plan = estimate;
                noOnTimeRoute = false;
                live = false;
                boardNow = false;
                return;
            }
            RealtimeDeparturePlanner.Selection selection = realtimePlanner.select(event, route,
                    Math.min(deadline, now + REALTIME_TIMEOUT), fixedRoute);
            noOnTimeRoute = selection.allRoutesBlocked;
            Log.d(CheckerThread.ROUTE_LOG, "caller: " + event.id + " 실시간 결과 " + (selection.plan != null
                    ? "탈 차 있음, 출발 " + CheckerThread.toLocal(selection.plan.departAtMillis)
                    + (selection.allRoutesBlocked ? " (지각)" : "")
                    : selection.allRoutesBlocked ? "지각, 탈 수 있는 차 정보 없음" : "도착 정보 없음"));
            if (selection.plan != null) {
                plan = selection.plan;
                live = true;
                boardNow = selection.boardNow;
                if (fixedRoute == null) fixedRoute = RealtimeDeparturePlanner.signature(plan.itinerary.route);
                return;
            }
            if (noOnTimeRoute || plan == null || estimate.departAtMillis < plan.departAtMillis) {
                // 실시간 응답이 없을 때는 시각을 앞당길 수 있지만 기존 알림을 미루지 않는다.
                plan = estimate;
            }
            live = false;
            boardNow = false;
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            Log.w(CheckerThread.ROUTE_LOG, "caller: 경로 재계산 실패 (" + e.getClass().getSimpleName() + ")", e);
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

    // 실시간: 다음 버스로는 늦을 때 바로. 예상 기준: 출발 시각에. 제시간 경로 없음: 바로.
    private boolean notifyIfDue(long now) {
        synchronized (refreshLock) {
            if (isInterrupted() || refreshRequested || plan == null || now >= event.start) return false;
            boolean due = noOnTimeRoute || live && boardNow || now >= plan.departAtMillis;
            return due && sendNotification(now, false);
        }
    }

    private boolean sendNotification(long now, boolean silent) {
        String occurrence = plan.occurrenceId();
        String title = event.title == null ? "출발 알림" : event.title;
        if (!DepartureNotifier.show(context, occurrence, title, message(now), silent)) return false;
        if (!silent) {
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
        if (ride == null) return "예상 경로 기준 · " + leave + ".";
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

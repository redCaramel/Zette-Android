package kr.ac.ssu.zette.module;

import android.content.Context;
import android.content.SharedPreferences;
import android.location.Location;
import android.util.Log;

import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** 한 일정의 출발 계획을 다시 계산하고 알림을 한 번 보낸다. 알림·출발이 끝나면 스레드도 끝난다. */
public final class CallerThread extends Thread {
    private static final String TAG = "CallerThread";
    private static final String PREFS = "departure_reminder_state";
    private static final String LEGACY_SENT = "last_notified_occurrence";
    private static final String SENT_PREFIX = "notified:";
    private static final long MINUTE = 60_000L;
    private static final long RETRY_INTERVAL = MINUTE;
    // 예상 출발 30분 전부터 1분마다 실시간 도착 정보를 본다
    private static final long REALTIME_WINDOW = 30 * MINUTE;
    private static final long REALTIME_TIMEOUT = 12_000L;

    private final Context context;
    private final GpsReader gpsReader;
    private final CheckerThread.RouteSource routes;
    private final RealtimeDeparturePlanner realtimePlanner;
    private final BiConsumer<CheckerThread.Plan, Long> notifiedPlan;
    private final Consumer<CallerThread> onFinished;
    private final Object refreshLock = new Object();

    private boolean refreshRequested;
    private CheckerThread.Event event;
    private CheckerThread.Plan plan;
    private volatile CheckerThread.Plan publishedPlan;
    private boolean noOnTimeRoute;
    // plan이 실시간 도착 정보로 계산됐는지, 그중 당장 오는 버스를 타야 하는지
    private boolean live;
    private boolean boardNow;
    // 실시간 조회를 시작할 때 고른 경로
    private String fixedRoute;
    // 알림을 보낸 계획. 출발 시각까지는 알림 내용만 조용히 갱신한다.
    private CheckerThread.Plan sentPlan;

    CallerThread(Context context, GpsReader gpsReader, CheckerThread.RouteSource routes,
            CheckerThread.Event event, CheckerThread.Plan plan, RealtimeTransitApi realtime,
            BiConsumer<CheckerThread.Plan, Long> notifiedPlan, Consumer<CallerThread> onFinished) {
        super("departure-" + event.id);
        this.context = context.getApplicationContext();
        this.gpsReader = gpsReader;
        this.routes = routes;
        this.realtimePlanner = realtime == null ? null : new RealtimeDeparturePlanner(realtime);
        this.notifiedPlan = notifiedPlan;
        this.onFinished = onFinished;
        this.event = event;
        this.plan = plan;
        this.publishedPlan = plan;
    }

    CheckerThread.Plan currentPlan() {
        return publishedPlan;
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
                    publishedPlan = null;
                    noOnTimeRoute = false;
                    live = false;
                    boardNow = false;
                    fixedRoute = null;
                    sentPlan = null;
                }
                event = updated;
                boolean updating = sent && sentPlan != null && now < sentPlan.departAtMillis;
                // 예약이 꺼졌거나 알림 후 출발 시각이 지나면 추적을 끝낸다
                if (!event.eligibleForDeparture || sent && !updating) return;

                if (!updating) {
                    // 예상 기준 출발 시각에 깨어났으면 재계산 전에 바로 알린다
                    synchronized (refreshLock) {
                        if (isInterrupted()) return;
                        if (refreshRequested) {
                            refreshRequested = false;
                            continue;
                        }
                        sent = !live && notifyIfDue(now);
                        publishedPlan = sent || noOnTimeRoute ? null : plan;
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
                    } else {
                        sent = notifyIfDue(now);
                    }
                    publishedPlan = sent || noOnTimeRoute ? null : plan;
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
            if (!gps.isSuccess()) return;
            Location origin = gps.location;
            long now = System.currentTimeMillis();
            if (now >= deadline) return;

            CheckerThread.RouteResult route = routes.find(origin.getLongitude(),
                    origin.getLatitude(), event.destLng, event.destLat, now, event.start)
                    .get(Math.min(CheckerThread.ROUTE_TIMEOUT, deadline - now), TimeUnit.MILLISECONDS);
            now = System.currentTimeMillis();
            CheckerThread.Plan estimate = CheckerThread.selectCallerPlan(event, route, now);
            boolean inWindow = estimate != null && estimate.departAtMillis - now <= REALTIME_WINDOW;
            if (realtimePlanner == null || route.primaryRoute == null || !inWindow || now >= deadline) {
                plan = estimate;
                noOnTimeRoute = false;
                live = false;
                boardNow = false;
                return;
            }
            RealtimeDeparturePlanner.Selection selection = realtimePlanner.select(event, route,
                    Math.min(deadline, now + REALTIME_TIMEOUT), fixedRoute);
            noOnTimeRoute = selection.allRoutesBlocked;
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
            Log.w(TAG, "경로 재계산 실패", e);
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
        if (!noOnTimeRoute) notifiedPlan.accept(plan, now);
        sentPlan = plan;
        if (!silent) markNotified(context, occurrence, event.start);
        return true;
    }

    // 같은 회차는 다시 알리지 않도록 기록한다 (지난 기록은 지운다)
    static void markNotified(Context context, String occurrence, long start) {
        long now = System.currentTimeMillis();
        SharedPreferences state = prefs(context);
        SharedPreferences.Editor edit = state.edit();
        state.getAll().forEach((key, value) -> {
            if (key.startsWith(SENT_PREFIX) && value instanceof Long && (Long) value < now) {
                edit.remove(key);
            }
        });
        edit.putLong(SENT_PREFIX + occurrence, start).apply();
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

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}

package kr.ac.ssu.zette.module;

import android.Manifest;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 다음 일정 하나에만 알람을 걸어, 출발이 가까울 때만 서비스를 깨운다.
 * 그 전에는 서비스도 알림도 없다.
 */
public final class DepartureAlarm extends BroadcastReceiver {
    private static final String TAG = "DepartureAlarm";
    private static final String ACTION_WAKE = "kr.ac.ssu.zette.action.DEPARTURE_WAKE";
    private static final String ACTION_ESTIMATE = "kr.ac.ssu.zette.action.DEPARTURE_ESTIMATE";
    private static final String EXTRA_EVENT_ID = "event_id";
    // 실시간 조회 30분 + GPS·경로 조회 여유
    static final long LEAD = TimeUnit.MINUTES.toMillis(35);
    // 계산 결과가 아직 없을 때 넉넉히 잡는 이동 시간 (깨어난 서비스가 다시 맞춘다)
    static final long UNKNOWN_TRAVEL = TimeUnit.MINUTES.toMillis(90);
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();

    /** 일정이 바뀌거나 앱을 열 때 호출한다. */
    public static void scheduleAsync(Context context) {
        scheduleAsync(context, 0L, null);
    }

    static void scheduleAsync(Context context, long minDelay, PendingResult pending) {
        Context app = context.getApplicationContext();
        IO.execute(() -> {
            try {
                schedule(app, minDelay);
            } catch (RuntimeException e) {
                Log.w(TAG, "출발 알람 예약 실패", e);
            } finally {
                if (pending != null) pending.finish();
            }
        });
    }

    private static void schedule(Context context, long minDelay) {
        AlarmManager alarms = context.getSystemService(AlarmManager.class);
        alarms.cancel(pending(context, ACTION_WAKE, null));
        alarms.cancel(pending(context, ACTION_ESTIMATE, null));
        long now = System.currentTimeMillis();
        CheckerThread.Event next = CheckerThread.readEvent(context, now, null);
        if (next == null) {
            Log.d(CheckerThread.ROUTE_LOG, "alarm: 다음 일정 없음, 알람 없음");
            return;
        }

        boolean exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms();
        long travel = next.travelMillis != null ? next.travelMillis : UNKNOWN_TRAVEL;
        long departure = CheckerThread.departureOf(next);
        boolean track = canTrack(context);
        Log.d(CheckerThread.ROUTE_LOG, "alarm: " + next.id + " 이동 " + (next.travelMillis == null
                ? "모름(90분 가정)" : travel / 60_000L + "분") + ", 정확한 알람 " + exact + ", 추적 가능 " + track);
        if (exact && track) {
            long at = Math.max(now + minDelay, departure - LEAD);
            Log.d(CheckerThread.ROUTE_LOG, "alarm: 서비스 깨우기 " + CheckerThread.toLocal(at));
            set(alarms, true, at, pending(context, ACTION_WAKE, null));
        } else if (next.travelMillis != null) {
            long at = Math.max(now + minDelay, departure - CallerThread.NOTICE);
            Log.d(CheckerThread.ROUTE_LOG, "alarm: 추적 불가, 예상 알림만 " + CheckerThread.toLocal(at));
            // 추적할 수 없으면 저장된 예상 경로로 출발 5분 전에 한 번만 알린다
            set(alarms, exact, at, pending(context, ACTION_ESTIMATE, next.id));
        }
    }

    // 알람으로 위치 서비스를 시작하려면 정확한 알람 + 항상 허용 위치가 필요하다
    static boolean canTrack(Context context) {
        boolean location = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                || context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        return location && (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                || context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                == PackageManager.PERMISSION_GRANTED);
    }

    private static void set(AlarmManager alarms, boolean exact, long at, PendingIntent operation) {
        if (exact) {
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation);
                return;
            } catch (SecurityException e) {
                Log.w(TAG, "정확한 알람 권한이 없어 일반 알람으로 예약합니다.", e);
            }
        }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation);
    }

    private static PendingIntent pending(Context context, String action, String eventId) {
        Intent intent = new Intent(context, DepartureAlarm.class).setAction(action);
        if (eventId != null) intent.putExtra(EXTRA_EVENT_ID, eventId);
        return PendingIntent.getBroadcast(context, 0, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (ACTION_WAKE.equals(action)) {
            Log.d(CheckerThread.ROUTE_LOG, "alarm: 깨우기 알람 수신");
            if (canTrack(context)) {
                MyService.start(context);
            } else {
                scheduleAsync(context, 0L, goAsync());
            }
        } else if (ACTION_ESTIMATE.equals(action)) {
            Context app = context.getApplicationContext();
            String eventId = intent.getStringExtra(EXTRA_EVENT_ID);
            PendingResult pending = goAsync();
            IO.execute(() -> {
                try {
                    notifyEstimate(app, eventId);
                    schedule(app, 0L);
                } catch (RuntimeException e) {
                    Log.w(TAG, "예상 출발 알림 실패", e);
                } finally {
                    pending.finish();
                }
            });
        }
    }

    private static void notifyEstimate(Context context, String eventId) {
        if (eventId == null) return;
        CheckerThread.Event event = CheckerThread.readEvent(context, System.currentTimeMillis(), eventId);
        if (event == null || !event.eligibleForDeparture || CallerThread.wasNotified(context, event)) return;
        String occurrence = event.id + ":" + event.start;
        String title = event.title == null ? "출발 알림" : event.title;
        long left = CheckerThread.departureOf(event) - System.currentTimeMillis();
        String leave = left <= 0L ? "지금 출발하세요" : "약 " + (left + 59_999L) / 60_000L + "분 뒤 출발하세요";
        if (DepartureNotifier.show(context, occurrence, title, "예상 경로 기준 · " + leave + ".", false)) {
            // 앱을 열면 이 시각까지 서비스가 이어서 실시간 버스를 보여준다
            long follow = Math.min(event.start, System.currentTimeMillis() + CallerThread.FOLLOW_MAX);
            CallerThread.markNotified(context, occurrence, event.start, follow, follow);
        }
    }
}

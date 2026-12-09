package kr.ac.ssu.zette.module;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import kr.ac.ssu.zette.BuildConfig;
import kr.ac.ssu.zette.R;
import kr.ac.ssu.zette.data.local.ZetteData;

/** 출발이 가까운 일정을 추적하는 동안만 켜진다. 추적이 끝나면 다음 알람을 맞추고 꺼진다. */
public class MyService extends Service {
    private static final String TAG = "MyService";
    private static final String LEGACY_CHANNEL = "my_service";
    private static final String CHANNEL_ID = "departure_ready";
    private static final int NOTIFICATION_ID = 1001;
    // 추적할 일정이 없어 꺼질 때, 같은 일정으로 곧바로 다시 깨어나지 않게 두는 간격
    private static final long RESTART_DELAY = TimeUnit.MINUTES.toMillis(1);

    private ExecutorService worker;
    private ExecutorService realtimeWorker;
    private GpsReader gpsReader;
    private CheckerThread checker;
    // 확인 요청과 완료 상태는 메인 스레드에서 관리한다.
    private final Handler checkerHandler = new Handler(Looper.getMainLooper());
    // 일정 저장·삭제는 작업 스레드에서 알려오므로 메인으로 넘긴다
    private final Runnable scheduleChanged = () -> checkerHandler.post(() -> {
        checker.refreshCallers();
        requestCheck();
    });
    private boolean checkerStarted;
    private boolean checkRunning;
    private boolean checkRequested;
    private int lastStartId;

    @Override
    public void onCreate() {
        super.onCreate();
        worker = Executors.newSingleThreadExecutor();
        gpsReader = new GpsReader(getApplicationContext());
        String busKey = BuildConfig.ZETTE_REALTIME_BUS_KEY.trim();
        String subwayKey = BuildConfig.ZETTE_REALTIME_SUBWAY_KEY.trim();
        RealtimeTransitApi realtime = null;
        if (!busKey.isEmpty() || !subwayKey.isEmpty()) {
            realtimeWorker = new ThreadPoolExecutor(6, 6, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(48));
            realtime = new RealtimeTransitApi(busKey, subwayKey, realtimeWorker);
        }
        checker = new CheckerThread(getApplicationContext(), gpsReader, createRouteSource(), realtime);
        checker.setOnCallerFinished(() -> checkerHandler.post(this::requestCheck));
        ZetteData.get(this).schedules.addOnDataChangedListener(scheduleChanged);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId = startId;
        boolean hasFineLocation = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        boolean hasCoarseLocation = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        if (!hasFineLocation && !hasCoarseLocation) {
            Log.w(CheckerThread.ROUTE_LOG, "service: 위치 권한이 없어 종료 → 경로 계산 안 함");
            stopSelf();
            return START_NOT_STICKY;
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, createNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            } else {
                startForeground(NOTIFICATION_ID, createNotification());
            }
        } catch (RuntimeException e) {
            // 백그라운드 시작 제한·위치 권한 부족 등. 다음 알람에 다시 시도한다.
            Log.w(CheckerThread.ROUTE_LOG, "service: 포그라운드 시작 실패 → 1분 뒤 재시도", e);
            DepartureAlarm.scheduleAsync(this, RESTART_DELAY, null);
            stopSelf();
            return START_NOT_STICKY;
        }

        Log.d(CheckerThread.ROUTE_LOG, "service: 시작 (startId " + startId + ")");
        // 이미 켜져 있어도 다시 확인한다 (다른 일정 추적 중에 화면이 새 일정 계산을 요청한 경우)
        checkerStarted = true;
        requestCheck();

        return START_STICKY;
    }

    /** 알람·화면 등에서 서비스를 시작한다. 위치 권한이 없거나 백그라운드 시작이 막히면 시작하지 않는다. */
    public static void start(Context context) {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED
                && context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            Log.w(CheckerThread.ROUTE_LOG, "service: 위치 권한이 없어 시작하지 않음");
            return;
        }
        try {
            context.startForegroundService(new Intent(context, MyService.class));
        } catch (IllegalStateException | SecurityException e) {
            Log.w(CheckerThread.ROUTE_LOG, "service: 시작 요청 거부됨 (백그라운드 제한 등)", e);
        }
    }

    /** 데이터 초기화: 추적을 멈추고 떠 있는 출발 알림과 알림 기록을 지운다. 예약 알람은 DB 를 지운 뒤 DepartureAlarm.scheduleAsync 로 비운다 */
    public static void reset(Context context) {
        context.stopService(new Intent(context, MyService.class));
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager != null) manager.cancelAll();
        CallerThread.clearNotified(context);
        LiveDeparture.clearAll();
    }

    private void requestCheck() {
        if (!checkerStarted) return;
        if (checkRunning) {
            checkRequested = true;
            return;
        }
        checkRunning = true;
        worker.execute(() -> {
            try {
                checker.run();
            } finally {
                checkerHandler.post(this::onCheckComplete);
            }
        });
    }

    private void onCheckComplete() {
        checkRunning = false;
        if (checkRequested) {
            checkRequested = false;
            requestCheck();
            return;
        }
        stopIfIdle();
    }

    // 추적 중인 일정이 없으면 다음 알람을 맞추고 끈다
    private void stopIfIdle() {
        if (!checkerStarted || checkRunning || checker.hasActiveCaller()) return;
        checkerStarted = false;
        Log.d(CheckerThread.ROUTE_LOG, "service: 추적할 일정 없음, 종료");
        DepartureAlarm.scheduleAsync(this, RESTART_DELAY, null);
        // 그 사이 새 시작 요청이 왔으면 꺼지지 않는다
        stopSelf(lastStartId);
    }

    protected CheckerThread.RouteSource createRouteSource() {
        return new KakaoTransitRouteSource();
    }

    @Override
    public void onDestroy() {
        checkerStarted = false;
        ZetteData.get(this).schedules.removeOnDataChangedListener(scheduleChanged);
        // 진행 중인 위치 조회를 인터럽트하면 GpsReader가 위치 요청을 정리한다.
        checker.close();
        worker.shutdownNow();
        if (realtimeWorker != null) realtimeWorker.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // 출발 준비 중에만 떠 있는 알림. 소리·진동·상태바 아이콘 없이 접혀 있다.
    private Notification createNotification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager.getNotificationChannel(LEGACY_CHANNEL) != null) {
            manager.deleteNotificationChannel(LEGACY_CHANNEL);
        }
        manager.createNotificationChannel(new NotificationChannel(
                CHANNEL_ID, "출발 준비", NotificationManager.IMPORTANCE_MIN));
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notifications)
                .setContentTitle("출발 준비 중")
                .setContentText("출발 시각에 맞춰 알려드릴게요.")
                .setOngoing(true);
        android.app.PendingIntent open = DepartureNotifier.openApp(this, NOTIFICATION_ID);
        if (open != null) builder.setContentIntent(open);
        return builder.build();
    }
}

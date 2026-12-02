package kr.ac.ssu.zette.module;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 부팅·앱 업데이트·시간 변경 때 지워진 출발 알람을 다시 건다. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || Intent.ACTION_TIME_CHANGED.equals(action)
                || Intent.ACTION_TIMEZONE_CHANGED.equals(action)) {
            DepartureAlarm.scheduleAsync(context, 0L, goAsync());
        }
    }
}

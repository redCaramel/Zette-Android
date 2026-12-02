#manifest 수정
1)manifest 수정
AndroidManifest.xml에서 <manifest> 안, <application> 바깥
<uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_BACKGROUND_LOCATION" />

<!-- <application> 안 -->
<service
    android:name="kr.ac.ssu.zette.module.MyService"
    android:exported="false"
    android:foregroundServiceType="location"
    android:stopWithTask="false" />

<receiver
    android:name="kr.ac.ssu.zette.module.BootReceiver"
    android:exported="false">
    <intent-filter>
        <action android:name="android.intent.action.BOOT_COMPLETED" />
        <action android:name="android.intent.action.MY_PACKAGE_REPLACED" />
        <action android:name="android.intent.action.TIME_SET" />
        <action android:name="android.intent.action.TIMEZONE_CHANGED" />
    </intent-filter>
</receiver>

<receiver
    android:name="kr.ac.ssu.zette.module.DepartureAlarm"
    android:exported="false" />

서비스는 상시 실행하지 않는다. DepartureAlarm이 다음 일정의 예상 출발 35분 전에만 서비스를 깨우고,
추적이 끝나면 서비스가 다음 알람을 맞추고 스스로 종료한다.

#GpsReader.java 사용법

1)호츌
GpsReader gpsReader = new GpsReader(getApplicationContext());

// 최대 15초 대기; timeout 설정
GpsReader.Result result = gpsReader.read(15_000L);

if (result.isSuccess()) {
    double latitude = result.location.getLatitude();
    double longitude = result.location.getLongitude();
    float accuracy = result.location.getAccuracy();
} else {
    int errorCode = result.code;
    // 에러코드에 따른 처리
}

2)에러코드
    public static final int SUCCESS = 0;
    public static final int ERROR_PERMISSION = 1;
    public static final int ERROR_GPS_DISABLED = 2;
    public static final int ERROR_TIMEOUT = 3;
    public static final int ERROR_NO_LOCATION = 4;
    public static final int ERROR_INTERRUPTED = 5;
    public static final int ERROR_UNAVAILABLE = 6;


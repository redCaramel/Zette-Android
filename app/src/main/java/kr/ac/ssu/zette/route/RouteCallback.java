package kr.ac.ssu.zette.route;

/** Retrofit enqueue 결과는 Android 메인 스레드로 돌아오므로 여기서 바로 UI를 바꿔도 됩니다. */
public interface RouteCallback {
    void onSuccess(RouteResult result);
    void onError(String message);
}

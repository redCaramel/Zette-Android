package kr.ac.ssu.zette.route;

import kr.ac.ssu.zette.BuildConfig;
import kr.ac.ssu.zette.route.model.PlaceSearchResponse;
import kr.ac.ssu.zette.route.model.TransitRouteResponse;
import kr.ac.ssu.zette.route.model.WalkRouteResponse;

import java.util.Calendar;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;
import retrofit2.Retrofit;
import retrofit2.converter.gson.GsonConverterFactory;

/**
 * 팀원이 실제로 호출하는 진입점.
 *
 * 사용 예:
 *   KakaoRouteRepository repo = new KakaoRouteRepository();
 *   repo.getTransitRoute(126.9707, 37.5547, 127.0276, 37.4979, new RouteCallback() {
 *       public void onSuccess(RouteResult r) { Log.d("ROUTE", r.toString()); }
 *       public void onError(String msg)     { Log.e("ROUTE", msg); }
 *   });
 */
public class KakaoRouteRepository {

    private final KakaoApi api;

    public KakaoRouteRepository() {
        OkHttpClient client = new OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .addInterceptor(chain -> chain.proceed(chain.request().newBuilder()
                        .addHeader("Authorization", "KakaoAK " + BuildConfig.KAKAO_REST_KEY)
                        .build()))
                .build();

        api = new Retrofit.Builder()
                .baseUrl("https://dapi.kakao.com/")
                .client(client)
                .addConverterFactory(GsonConverterFactory.create())
                .build()
                .create(KakaoApi.class);
    }

    public interface PlaceCallback {
        void onSuccess(PlaceSearchResponse result);
        void onError(String message);
    }

    /**
     * 약속 장소 검색 (최대 10개).
     * 현재 위치(lng, lat)를 주면 가까운 순, null이면 정확도순으로 정렬됨.
     */
    public void searchPlace(String keyword, Double lng, Double lat, PlaceCallback cb) {
        String sort = (lng != null && lat != null) ? "distance" : null;
        api.searchPlace(keyword, lng, lat, sort, 10).enqueue(new Callback<PlaceSearchResponse>() {
            @Override
            public void onResponse(Call<PlaceSearchResponse> call, Response<PlaceSearchResponse> res) {
                if (res.isSuccessful() && res.body() != null) cb.onSuccess(res.body());
                else cb.onError(httpError(res.code()) + " | 요청: " + call.request().url()
                        + " | 카카오 응답: " + errorBody(res));
            }
            @Override
            public void onFailure(Call<PlaceSearchResponse> call, Throwable t) {
                cb.onError("네트워크 오류: " + t.getMessage());
            }
        });
    }

    /** 대중교통 경로 조회. 가장 빠른 경로의 getAlternatives()로 나머지 후보를 확인한다. */
    public void getTransitRoute(double startLng, double startLat, double endLng, double endLat,
                                RouteCallback cb) {
        api.getTransitRoute(startLng, startLat, endLng, endLat)
                .enqueue(new Callback<TransitRouteResponse>() {
                    @Override
                    public void onResponse(Call<TransitRouteResponse> call, Response<TransitRouteResponse> res) {
                        if (!res.isSuccessful() || res.body() == null) {
                            cb.onError(httpError(res.code()) + " | 요청: " + call.request().url()
                                    + " | 카카오 응답: " + errorBody(res));
                            return;
                        }
                        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
                        RouteResult r = KakaoRouteParser.pickBest(res.body(),
                                startLng, startLat, endLng, endLat, hour);
                        if (r == null) cb.onError(NO_TRANSIT_ROUTE + " (status=" + res.body().status + ")");
                        else cb.onSuccess(r);
                    }
                    @Override
                    public void onFailure(Call<TransitRouteResponse> call, Throwable t) {
                        cb.onError("네트워크 오류: " + t.getMessage());
                    }
                });
    }

    /** 도보 경로 조회 */
    public void getWalkRoute(double startLng, double startLat, double endLng, double endLat,
                             RouteCallback cb) {
        api.getWalkRoute(startLng, startLat, endLng, endLat)
                .enqueue(new Callback<WalkRouteResponse>() {
                    @Override
                    public void onResponse(Call<WalkRouteResponse> call, Response<WalkRouteResponse> res) {
                        if (!res.isSuccessful() || res.body() == null) {
                            cb.onError(httpError(res.code()) + " | 요청: " + call.request().url()
                                    + " | 카카오 응답: " + errorBody(res));
                            return;
                        }
                        RouteResult r = KakaoRouteParser.fromWalk(res.body());
                        if (r == null) cb.onError("도보 경로 없음 (status=" + res.body().status + ")");
                        else cb.onSuccess(r);
                    }
                    @Override
                    public void onFailure(Call<WalkRouteResponse> call, Throwable t) {
                        cb.onError("네트워크 오류: " + t.getMessage());
                    }
                });
    }

    /** 출발·도착 시각 계산에 더하는 여유시간 (기본 0분) */
    public static final long BUFFER_MILLIS = 0L;
    /** 대중교통 경로를 먼저 찾고, 없으면(너무 가까움 등) 도보 경로를 돌려준다 */
    public static final String TRANSIT_OR_WALK = "TRANSIT_OR_WALK";
    private static final String NO_TRANSIT_ROUTE = "경로 없음";

    /**
     * 이동수단에 따라 알맞은 API 호출. 팀원은 이것만 쓰면 됩니다.
     * 출발 시각과 도착 시각 중 하나만 넣고 나머지는 null로 주면,
     * null로 준 시각은 소요시간과 BUFFER_MILLIS를 적용해 계산한다.
     *   - 출발 시각을 넣으면: arrivalTimeMillis = 출발 + 소요시간 + 여유시간
     *   - 도착 시각을 넣으면: departureTimeMillis = 도착 − 소요시간 − 여유시간
     * 소요시간은 result.totalTimeSec (카카오 소요시간, 여유시간 미포함).
     * 둘 다 null이거나 둘 다 값이 있으면 API를 호출하지 않고 onError.
     *
     * @param mode            "WALK", "TRANSIT" 또는 TRANSIT_OR_WALK
     * @param departureMillis 출발 시각 (epoch 밀리초) 또는 null
     * @param arrivalMillis   도착 시각 (epoch 밀리초) 또는 null
     */
    public void getRoute(String mode, double startLng, double startLat,
                         double endLng, double endLat,
                         Long departureMillis, Long arrivalMillis, RouteCallback cb) {
        if ((departureMillis == null) == (arrivalMillis == null)) {
            cb.onError("출발 시각과 도착 시각 중 하나만 입력하세요 (나머지는 null)");
            return;
        }
        RouteCallback withTimes = new RouteCallback() {
            @Override
            public void onSuccess(RouteResult r) {
                applyTimes(r, departureMillis, arrivalMillis);
                for (RouteResult alternative : r.getAlternatives()) {
                    applyTimes(alternative, departureMillis, arrivalMillis);
                }
                cb.onSuccess(r);
            }
            @Override
            public void onError(String message) { cb.onError(message); }
        };
        if ("WALK".equals(mode)) getWalkRoute(startLng, startLat, endLng, endLat, withTimes);
        else if (TRANSIT_OR_WALK.equals(mode)) {
            getTransitRoute(startLng, startLat, endLng, endLat, new RouteCallback() {
                @Override
                public void onSuccess(RouteResult r) { withTimes.onSuccess(r); }
                @Override
                public void onError(String message) {
                    // 너무 가까워 대중교통 경로가 없을 때만 도보로 (네트워크·키 오류는 그대로 알린다)
                    if (message != null && message.startsWith(NO_TRANSIT_ROUTE)) {
                        getWalkRoute(startLng, startLat, endLng, endLat, withTimes);
                    } else {
                        withTimes.onError(message);
                    }
                }
            });
        } else getTransitRoute(startLng, startLat, endLng, endLat, withTimes);
    }

    private static void applyTimes(RouteResult route, Long departureMillis, Long arrivalMillis) {
        long travelAndBuffer = route.totalTimeSec * 1000L + BUFFER_MILLIS;
        if (departureMillis != null) {
            route.departureTimeMillis = departureMillis;
            route.arrivalTimeMillis = departureMillis + travelAndBuffer;
        } else {
            route.arrivalTimeMillis = arrivalMillis;
            route.departureTimeMillis = arrivalMillis - travelAndBuffer;
        }
    }

    /** 카카오가 보내준 실제 오류 메시지 (예: {"message":"sx is required"}) */
    private static String errorBody(Response<?> res) {
        try {
            return res.errorBody() != null ? res.errorBody().string() : "(없음)";
        } catch (Exception e) {
            return "(읽기 실패)";
        }
    }

    private static String httpError(int code) {
        switch (code) {
            case 400: return "400: 요청 파라미터 오류 또는 쿼터 초과 (x=경도, y=위도 순서 확인)";
            case 401: return "401: REST API 키 오류 (KakaoAK 뒤 띄어쓰기 확인)";
            case 403: return "403: 권한 없음 (카카오맵 사용 설정 ON 확인)";
            case 429: return "429: 무료 쿼터 소진";
            default:  return "HTTP " + code;
        }
    }
}

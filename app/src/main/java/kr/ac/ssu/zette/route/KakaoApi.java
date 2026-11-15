package kr.ac.ssu.zette.route;

import kr.ac.ssu.zette.route.model.PlaceSearchResponse;
import kr.ac.ssu.zette.route.model.TransitRouteResponse;
import kr.ac.ssu.zette.route.model.WalkRouteResponse;

import retrofit2.Call;
import retrofit2.http.GET;
import retrofit2.http.Query;

/**
 * 카카오 REST API 호출 정의 (Retrofit)
 * 인증 헤더(Authorization: KakaoAK ...)는 KakaoRouteRepository의 OkHttp 인터셉터가 자동으로 붙입니다.
 * 주의: x = 경도(127...), y = 위도(37...)
 */
public interface KakaoApi {

    /**
     * 키워드로 장소 검색.
     * x, y(현재 위치)와 sort="distance"를 함께 줘야 가까운 곳이 먼저 나옴.
     * x, y만 주면 정렬은 정확도순 그대로이고 각 결과에 distance(m)만 붙음.
     */
    @GET("v2/local/search/keyword.json")
    Call<PlaceSearchResponse> searchPlace(
            @Query("query") String keyword,
            @Query("x") Double currentLng,   // null이면 파라미터 생략됨
            @Query("y") Double currentLat,
            @Query("sort") String sort,      // "accuracy"(기본) 또는 "distance", null이면 생략
            @Query("size") Integer size);

    /** 대중교통 경로 조회 (출발 시각 지정 불가: 항상 "지금" 기준) */
    @GET("v2/routing/publictraffic")
    Call<TransitRouteResponse> getTransitRoute(
            @Query("start_x") double startLng, @Query("start_y") double startLat,
            @Query("end_x") double endLng,     @Query("end_y") double endLat);

    /** 도보 경로 조회 (파라미터 이름은 대중교통과 동일) */
    @GET("v2/routing/walk")
    Call<WalkRouteResponse> getWalkRoute(
            @Query("start_x") double startLng, @Query("start_y") double startLat,
            @Query("end_x") double endLng,     @Query("end_y") double endLat);
}

package kr.ac.ssu.zette.route.model;

import java.util.List;

/**
 * 카카오 로컬 API "키워드로 장소 검색" 응답 (GET /v2/local/search/keyword.json)
 * 앱에서 쓰는 필드만 담았습니다. 필요한 필드가 더 있으면 같은 이름으로 추가하세요.
 */
public class PlaceSearchResponse {
    public List<Document> documents;

    public static class Document {
        public String id;
        public String place_name;         // 장소 이름
        public String address_name;       // 지번 주소
        public String road_address_name;  // 도로명 주소
        public String x;                  // 경도 (문자열로 옴 → Double.parseDouble 필요)
        public String y;                  // 위도
        public String distance;           // 현재 위치에서의 거리(m). 검색할 때 현재 위치를 줬을 때만 값이 있음

        public double lng() { return Double.parseDouble(x); }
        public double lat() { return Double.parseDouble(y); }
    }
}

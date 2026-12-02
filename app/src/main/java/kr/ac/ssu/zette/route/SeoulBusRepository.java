package kr.ac.ssu.zette.route;

import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import kr.ac.ssu.zette.BuildConfig;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 서울시 버스 API (공공데이터포털)로 정류소 조회와 실시간 도착정보 조회를 한다.
 *
 *  - findRouteIds  : 노선 이름("3321") → 노선 ID("100100578")             [노선정보조회 getBusRouteList]
 *  - getStops      : 노선 ID → 경유 정류소 전체 목록                        [노선정보조회 getStaionByRoute]
 *  - findStop      : 카카오 승차 정류장 → 방향까지 맞는 정류소(stId, ord)    [getStaionByRoute + 이름/좌표 매칭]
 *  - getArrival    : (노선 ID, stId, ord) → 첫 번째·두 번째 버스 도착정보    [버스도착정보조회 getArrInfoByRoute]
 *  - getArrivalsForSegment : 카카오 버스 구간 하나 → 그 구간에서 탈 수 있는 노선들의 도착정보 (위 단계를 한 번에)
 *
 * 결과는 모두 메인(UI) 스레드에서 콜백으로 전달된다.
 * 노선 ID와 정류소 목록은 자주 바뀌지 않으므로 앱이 켜져 있는 동안 메모리에 기억해서 호출 횟수를 줄인다.
 * (개발계정은 하루 1,000회 제한) 실시간 도착정보는 기억하지 않고 매번 새로 받는다.
 */
public class SeoulBusRepository {

    /** 서울시 버스 API 주소. https가 안 되는 서버라서 http를 쓴다 (network_security_config 필요) */
    private static final String BASE_URL = "http://ws.bus.go.kr/api/rest/";

    public interface RouteIdsCallback {
        void onSuccess(List<String> busRouteIds);
        void onError(String message);
    }

    public interface StopsCallback {
        void onSuccess(List<BusStop> stops);
        void onError(String message);
    }

    public interface StopCallback {
        void onSuccess(BusStop stop);
        void onError(String message);
    }

    public interface ArrivalCallback {
        void onSuccess(BusArrival arrival);
        void onError(String message);
    }

    public interface ArrivalsCallback {
        /** 먼저 오는 순서로 정렬된 목록 (올 버스가 없는 노선은 뒤쪽) */
        void onSuccess(List<BusArrival> arrivals);
        void onError(String message);
    }

    private final OkHttpClient client;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final String serviceKey;

    private final Map<String, List<String>> routeIdCache = new HashMap<>();
    private final Map<String, List<BusStop>> stopsCache = new HashMap<>();

    public SeoulBusRepository() {
        this.serviceKey = BuildConfig.SEOUL_BUS_KEY;
        this.client = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build();
    }

    // ───────────────────── 1. 노선 이름 → 노선 ID ─────────────────────

    /**
     * @param routeName 카카오 노선 이름 그대로 넣어도 된다. "8146(평일)"처럼 괄호가 있으면 떼고 찾는다.
     */
    public void findRouteIds(String routeName, RouteIdsCallback cb) {
        String name = SeoulBusParser.cleanRouteName(routeName);
        if (name == null || name.isEmpty()) {
            cb.onError("노선 이름이 비어 있습니다");
            return;
        }
        List<String> cached = routeIdCache.get(name);
        if (cached != null) {
            cb.onSuccess(cached);
            return;
        }
        Map<String, String> params = new HashMap<>();
        params.put("strSrch", name);
        call("busRouteInfo/getBusRouteList", params, new ParsedCallback() {
            @Override
            public void onParsed(SeoulBusParser.Parsed p) {
                List<String> ids = SeoulBusParser.pickRouteIds(p.items, name);
                if (ids.isEmpty()) {
                    cb.onError("서울시 노선 목록에 '" + name + "'번이 없습니다 (경기·인천 버스일 수 있음)");
                    return;
                }
                routeIdCache.put(name, ids);
                cb.onSuccess(ids);
            }

            @Override
            public void onError(String message) {
                cb.onError(message);
            }
        });
    }

    // ───────────────────── 2. 노선 ID → 경유 정류소 목록 ─────────────────────

    public void getStops(String busRouteId, StopsCallback cb) {
        List<BusStop> cached = stopsCache.get(busRouteId);
        if (cached != null) {
            cb.onSuccess(cached);
            return;
        }
        Map<String, String> params = new HashMap<>();
        params.put("busRouteId", busRouteId);
        call("busRouteInfo/getStaionByRoute", params, new ParsedCallback() {
            @Override
            public void onParsed(SeoulBusParser.Parsed p) {
                List<BusStop> stops = Collections.unmodifiableList(SeoulBusParser.toStops(p.items));
                if (stops.isEmpty()) {
                    cb.onError("노선 " + busRouteId + "의 정류소 목록이 비어 있습니다");
                    return;
                }
                stopsCache.put(busRouteId, stops);
                cb.onSuccess(stops);
            }

            @Override
            public void onError(String message) {
                cb.onError(message);
            }
        });
    }

    // ───────────────────── 3. 카카오 승차 정류장 → 정류소 (방향 포함) ─────────────────────

    /**
     * @param boardStopName 카카오 승차 정류장 이름 (Segment.boardStopName)
     * @param nextStopName  카카오 다음 정류장 이름 (Segment.stopNames.get(1)), 모르면 null
     * @param boardLng      카카오 승차 지점 경도 (Segment.startLng), 모르면 null
     * @param boardLat      카카오 승차 지점 위도 (Segment.startLat), 모르면 null
     */
    public void findStop(String busRouteId, String boardStopName, String nextStopName,
                         Double boardLng, Double boardLat, StopCallback cb) {
        getStops(busRouteId, new StopsCallback() {
            @Override
            public void onSuccess(List<BusStop> stops) {
                BusStop stop = SeoulBusParser.pickStop(stops, boardStopName, nextStopName, boardLng, boardLat);
                if (stop == null) {
                    cb.onError("노선 " + busRouteId + "에서 '" + boardStopName + "' 정류장을 찾지 못했습니다");
                } else {
                    cb.onSuccess(stop);
                }
            }

            @Override
            public void onError(String message) {
                cb.onError(message);
            }
        });
    }

    // ───────────────────── 4. 실시간 도착정보 ─────────────────────

    public void getArrival(String busRouteId, String stId, int ord, ArrivalCallback cb) {
        Map<String, String> params = new HashMap<>();
        params.put("busRouteId", busRouteId);
        params.put("stId", stId);
        params.put("ord", String.valueOf(ord));
        call("arrive/getArrInfoByRoute", params, new ParsedCallback() {
            @Override
            public void onParsed(SeoulBusParser.Parsed p) {
                BusArrival arrival = SeoulBusParser.toArrival(p.items, System.currentTimeMillis());
                if (arrival == null) {
                    cb.onError("도착정보가 없습니다");
                } else {
                    cb.onSuccess(arrival);
                }
            }

            @Override
            public void onError(String message) {
                cb.onError(message);
            }
        });
    }

    /** 정류소를 이미 찾았다면 이걸로 바로 도착정보를 받으면 된다. */
    public void getArrival(BusStop stop, ArrivalCallback cb) {
        getArrival(stop.busRouteId, stop.stId, stop.ord, cb);
    }

    // ───────────────────── 5. 카카오 구간 하나 → 도착정보 (한 번에) ─────────────────────

    /**
     * 카카오 길찾기 결과의 버스 구간(type이 "BUS"인 Segment) 하나를 넣으면,
     * 그 구간에서 탈 수 있는 노선(lineNames)마다 도착정보를 받아 먼저 오는 순서로 돌려준다.
     * 일부 노선만 실패하면 성공한 것만 돌려주고, 전부 실패하면 onError.
     *
     * 사용 예:
     *   for (RouteResult.Segment seg : result.getSegments()) {
     *       if ("BUS".equals(seg.type)) { busRepo.getArrivalsForSegment(seg, ...); break; }
     *   }
     */
    public void getArrivalsForSegment(RouteResult.Segment seg, ArrivalsCallback cb) {
        if (seg == null || !"BUS".equals(seg.type)) {
            cb.onError("버스 구간이 아닙니다");
            return;
        }
        if (seg.lineNames.isEmpty() || seg.boardStopName == null) {
            cb.onError("구간에 노선 이름이나 승차 정류장이 없습니다");
            return;
        }
        String next = seg.stopNames.size() > 1 ? seg.stopNames.get(1) : null;

        List<BusArrival> results = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        int total = seg.lineNames.size();

        for (String line : seg.lineNames) {
            arrivalForLine(line, seg.boardStopName, next, seg.startLng, seg.startLat, new ArrivalCallback() {
                @Override
                public void onSuccess(BusArrival arrival) {
                    results.add(arrival);
                    finishIfDone();
                }

                @Override
                public void onError(String message) {
                    errors.add(line + ": " + message);
                    finishIfDone();
                }

                private void finishIfDone() {
                    if (results.size() + errors.size() < total) return;
                    if (results.isEmpty()) {
                        cb.onError(String.join(" / ", errors));
                        return;
                    }
                    Collections.sort(results, Comparator.comparingLong(a -> {
                        Integer s = a.first == null ? null : a.first.arrivalSec;
                        return s == null ? Long.MAX_VALUE : s;
                    }));
                    cb.onSuccess(results);
                }
            });
        }
    }

    /** 노선 이름 하나 → 노선 ID → 정류소 → 도착정보. 같은 이름의 노선이 여러 개면 정류장이 있는 쪽을 쓴다. */
    private void arrivalForLine(String line, String board, String next, Double lng, Double lat,
                                ArrivalCallback cb) {
        findRouteIds(line, new RouteIdsCallback() {
            @Override
            public void onSuccess(List<String> ids) {
                tryRouteIds(ids, 0, board, next, lng, lat, cb, null);
            }

            @Override
            public void onError(String message) {
                cb.onError(message);
            }
        });
    }

    private void tryRouteIds(List<String> ids, int index, String board, String next, Double lng, Double lat,
                             ArrivalCallback cb, String lastError) {
        if (index >= ids.size()) {
            cb.onError(lastError != null ? lastError : "정류장을 찾지 못했습니다");
            return;
        }
        findStop(ids.get(index), board, next, lng, lat, new StopCallback() {
            @Override
            public void onSuccess(BusStop stop) {
                getArrival(stop, cb);
            }

            @Override
            public void onError(String message) {
                tryRouteIds(ids, index + 1, board, next, lng, lat, cb, message);
            }
        });
    }

    // ───────────────────── 네트워크 공통 ─────────────────────

    private interface ParsedCallback {
        void onParsed(SeoulBusParser.Parsed parsed);
        void onError(String message);
    }

    private void call(String path, Map<String, String> params, ParsedCallback cb) {
        if (serviceKey == null || serviceKey.isEmpty() || "null".equals(serviceKey)) {
            cb.onError("local.properties에 SEOUL_BUS_KEY가 없습니다");
            return;
        }
        HttpUrl base = HttpUrl.parse(BASE_URL + path);
        if (base == null) {
            cb.onError("잘못된 주소: " + path);
            return;
        }
        HttpUrl.Builder url = base.newBuilder();
        // 키에 %가 있으면 이미 인코딩된 키(Encoding 키)이므로 그대로, 아니면(Decoding 키) 인코딩해서 붙인다
        if (serviceKey.contains("%")) {
            url.addEncodedQueryParameter("serviceKey", serviceKey);
        } else {
            url.addQueryParameter("serviceKey", serviceKey);
        }
        for (Map.Entry<String, String> e : params.entrySet()) {
            url.addQueryParameter(e.getKey(), e.getValue());
        }

        Request request = new Request.Builder().url(url.build()).get().build();
        client.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                main.post(() -> cb.onError("네트워크 오류: " + e.getMessage()));
            }

            @Override
            public void onResponse(Call call, Response response) {
                String body;
                int code = response.code();
                try (ResponseBody rb = response.body()) {
                    body = rb == null ? null : rb.string();
                } catch (IOException e) {
                    main.post(() -> cb.onError("응답을 읽지 못했습니다: " + e.getMessage()));
                    return;
                }
                if (code == 401 || code == 403) {
                    main.post(() -> cb.onError("인증키 오류(" + code + "): 활용신청 승인 여부와 키를 확인하세요"));
                    return;
                }
                if (code != 200) {
                    main.post(() -> cb.onError("HTTP 오류 " + code));
                    return;
                }
                SeoulBusParser.Parsed parsed = SeoulBusParser.parse(body);
                main.post(() -> {
                    if (parsed.ok) cb.onParsed(parsed);
                    else cb.onError(parsed.errorMessage);
                });
            }
        });
    }
}

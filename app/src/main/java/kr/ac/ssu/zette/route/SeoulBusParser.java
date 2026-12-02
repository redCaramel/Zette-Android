package kr.ac.ssu.zette.route;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * 서울시 버스 API(XML) 응답을 읽고, 카카오 이름과 맞춰 보는 로직.
 * 네트워크 코드와 분리해 두어서 실제 응답 텍스트만으로 테스트할 수 있다.
 *
 * 응답 구조 (세 API 공통):
 *   ServiceResult > msgHeader > headerCd(0이면 정상), headerMsg
 *   ServiceResult > msgBody > itemList (여러 개)
 * itemCount는 항상 0으로 와서 믿으면 안 된다.
 */
final class SeoulBusParser {

    private SeoulBusParser() {}

    /** 정류장 이름이 다를 때 좌표로 고를 수 있는 최대 거리 (미터) */
    static final double MAX_MATCH_DISTANCE_M = 300;

    /** XML 응답을 읽은 결과. ok가 false면 errorMessage에 이유가 있다. */
    static final class Parsed {
        final boolean ok;
        final String errorMessage;
        final List<Map<String, String>> items;

        Parsed(boolean ok, String errorMessage, List<Map<String, String>> items) {
            this.ok = ok;
            this.errorMessage = errorMessage;
            this.items = items;
        }
    }

    /** itemList 하나를 {태그 이름 → 값} 지도로 바꿔서 목록으로 돌려준다. */
    static Parsed parse(String body) {
        if (body == null || body.trim().isEmpty()) {
            return new Parsed(false, "서버 응답이 비어 있습니다", null);
        }
        String text = body.trim();
        if (text.startsWith("{")) {
            // 키가 등록되지 않은 경우 등은 XML이 아니라 JSON 오류로 온다
            return new Parsed(false, "서버 오류: " + text, null);
        }
        // "삼성E&A"처럼 이름에 &가 그대로 들어 있으면 XML 읽기가 실패하므로 &amp;로 바꿔 둔다
        text = text.replaceAll("&(?!(amp|lt|gt|quot|apos|#\\d+|#x[0-9a-fA-F]+);)", "&amp;");
        try {
            DocumentBuilder builder = DocumentBuilderFactory.newInstance().newDocumentBuilder();
            Document doc = builder.parse(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));

            String headerCd = firstText(doc, "headerCd");
            String headerMsg = firstText(doc, "headerMsg");
            if (headerCd != null && !"0".equals(headerCd)) {
                if ("4".equals(headerCd)) {
                    // 4 = 결과 없음. 오류가 아니라 빈 목록으로 처리한다.
                    return new Parsed(true, null, new ArrayList<>());
                }
                return new Parsed(false, "서울시 API 오류 " + headerCd + ": " + headerMsg, null);
            }

            List<Map<String, String>> items = new ArrayList<>();
            NodeList list = doc.getElementsByTagName("itemList");
            for (int i = 0; i < list.getLength(); i++) {
                Map<String, String> map = new HashMap<>();
                NodeList children = list.item(i).getChildNodes();
                for (int j = 0; j < children.getLength(); j++) {
                    Node child = children.item(j);
                    if (child instanceof Element) {
                        map.put(child.getNodeName(), child.getTextContent().trim());
                    }
                }
                items.add(map);
            }
            return new Parsed(true, null, items);
        } catch (Exception e) {
            return new Parsed(false, "응답을 읽을 수 없습니다: " + e.getMessage(), null);
        }
    }

    private static String firstText(Document doc, String tag) {
        NodeList nodes = doc.getElementsByTagName(tag);
        return nodes.getLength() == 0 ? null : nodes.item(0).getTextContent().trim();
    }

    // ───────────────────── 노선번호 → 노선 ID ─────────────────────

    /**
     * 카카오 노선 이름에서 괄호 부분을 뗀다.
     * 예: "8146(평일)" → "8146", "N13(심야)" → "N13", "3321" → "3321"
     */
    static String cleanRouteName(String kakaoName) {
        if (kakaoName == null) return null;
        int idx = kakaoName.indexOf('(');
        return (idx >= 0 ? kakaoName.substring(0, idx) : kakaoName).trim();
    }

    /**
     * getBusRouteList 결과에서 이름이 정확히 같은 노선의 ID만 고른다.
     * (이 API는 검색어가 "포함된" 노선을 전부 주기 때문에, "3"으로 찾으면 346개가 온다)
     * 같은 이름이 여러 개면 모두 돌려준다.
     */
    static List<String> pickRouteIds(List<Map<String, String>> items, String routeName) {
        List<String> ids = new ArrayList<>();
        for (Map<String, String> item : items) {
            if (routeName.equals(item.get("busRouteNm"))) {
                String id = item.get("busRouteId");
                if (id != null && !ids.contains(id)) ids.add(id);
            }
        }
        return ids;
    }

    // ───────────────────── 정류소 목록 → 방향까지 맞는 정류소 ─────────────────────

    /** getStaionByRoute 결과를 순번(seq) 순서의 BusStop 목록으로 바꾼다. */
    static List<BusStop> toStops(List<Map<String, String>> items) {
        List<BusStop> stops = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            Map<String, String> it = items.get(i);
            String next = i + 1 < items.size() ? items.get(i + 1).get("stationNm") : null;
            stops.add(new BusStop(
                    it.get("busRouteId"),
                    it.get("busRouteNm"),
                    it.get("station"),
                    toInt(it.get("seq"), i + 1),
                    it.get("arsId"),
                    it.get("stationNm"),
                    it.get("direction"),
                    next,
                    toDouble(it.get("gpsX")),
                    toDouble(it.get("gpsY"))));
        }
        return stops;
    }

    /**
     * 카카오가 알려준 승차 정류장과 같은 정류소를 고른다. 방향도 맞춘다.
     *
     * 같은 이름의 정류장이 양방향에 하나씩 있으므로 (예: 천일초교사거리 seq 29와 seq 47)
     *   1) 이름이 같은 후보를 모으고
     *   2) 후보가 여러 개면 "다음 정류장 이름"이 카카오와 같은 쪽을 고르고
     *   3) 그래도 못 고르면 카카오 승차 좌표에서 가장 가까운 후보를 고른다.
     *   4) 이름이 같은 후보가 아예 없으면 (이름 표기가 다른 경우) 좌표로 300m 안의 가장 가까운 정류소를 고른다.
     *
     * @param boardName  카카오 승차 정류장 이름 (Segment.boardStopName)
     * @param nextName   카카오 다음 정류장 이름 (Segment.stopNames.get(1)), 없으면 null
     * @param boardLng   카카오 승차 지점 경도 (Segment.startLng), 없으면 null
     * @param boardLat   카카오 승차 지점 위도 (Segment.startLat), 없으면 null
     * @return 못 찾으면 null
     */
    static BusStop pickStop(List<BusStop> stops, String boardName, String nextName,
                            Double boardLng, Double boardLat) {
        String board = normalize(boardName);
        String next = normalize(nextName);

        List<BusStop> candidates = new ArrayList<>();
        for (BusStop s : stops) {
            if (board != null && board.equals(normalize(s.name))) candidates.add(s);
        }

        if (candidates.size() == 1) return candidates.get(0);

        if (candidates.size() > 1) {
            if (next != null) {
                for (BusStop s : candidates) {
                    if (next.equals(normalize(s.nextStopName))) return s;
                }
            }
            BusStop nearest = nearest(candidates, boardLng, boardLat, Double.MAX_VALUE);
            return nearest != null ? nearest : candidates.get(0);
        }

        // 이름이 같은 정류소가 없을 때: 좌표로만 찾는다
        return nearest(stops, boardLng, boardLat, MAX_MATCH_DISTANCE_M);
    }

    private static BusStop nearest(List<BusStop> stops, Double lng, Double lat, double maxM) {
        if (lng == null || lat == null) return null;
        BusStop best = null;
        double bestD = maxM;
        for (BusStop s : stops) {
            double d = distanceM(lng, lat, s.lng, s.lat);
            if (d <= bestD) {
                bestD = d;
                best = s;
            }
        }
        return best;
    }

    /**
     * 정류장 이름 비교용으로 다듬는다. 카카오와 서울시가 표기가 조금씩 달라서
     * 띄어쓰기, 점(.), 가운뎃점(·), 괄호 부분을 없앤다.
     * 예: "서울역버스환승센터(5번승강장)(중)" → "서울역버스환승센터"
     */
    static String normalize(String name) {
        if (name == null) return null;
        String s = name.replaceAll("\\([^)]*\\)", "")
                .replaceAll("[\\s.·]", "");
        return s.isEmpty() ? null : s;
    }

    // ───────────────────── 도착정보 ─────────────────────

    private static final Pattern STOPS_AWAY = Pattern.compile("\\[(\\d+)번째 전\\]");

    /** getArrInfoByRouteList 결과를 BusArrival로 바꾼다. 결과가 없으면 null */
    static BusArrival toArrival(List<Map<String, String>> items, long receivedAtMillis) {
        if (items == null || items.isEmpty()) return null;
        Map<String, String> it = items.get(0);
        return new BusArrival(
                it.get("busRouteId"),
                it.get("rtNm"),
                it.get("stId"),
                toInt(it.get("staOrd"), 0),
                it.get("stNm"),
                toBus(it, "1"),
                toBus(it, "2"),
                toInteger(it.get("term")),
                receivedAtMillis);
    }

    /** n = "1"(첫 번째 버스) 또는 "2"(두 번째 버스) */
    private static BusArrival.Bus toBus(Map<String, String> it, String n) {
        String msg = it.get("arrmsg" + n);
        Integer sec = toInteger(it.get("traTime" + n));
        if (msg != null && msg.contains("곧 도착")) {
            sec = 0;
        } else if (msg != null && (msg.contains("운행종료") || msg.contains("출발대기"))) {
            sec = null;   // 올 버스가 없음
        } else if (sec != null && sec <= 0) {
            sec = null;
        }

        Integer away = null;
        if (msg != null) {
            Matcher m = STOPS_AWAY.matcher(msg);
            if (m.find()) away = Integer.parseInt(m.group(1));
        }

        return new BusArrival.Bus(
                sec,
                msg,
                away,
                emptyToNull(it.get("stationNm" + n)),
                emptyToNull(it.get("plainNo" + n)),
                "1".equals(it.get("isLast" + n)),
                "1".equals(it.get("full" + n)),
                "1".equals(it.get("busType" + n)));
    }

    // ───────────────────── 작은 도우미 ─────────────────────

    static double distanceM(double lng1, double lat1, double lng2, double lat2) {
        double r = 6371000;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.asin(Math.sqrt(a));
    }

    private static int toInt(String s, int fallback) {
        Integer v = toInteger(s);
        return v == null ? fallback : v;
    }

    private static Integer toInteger(String s) {
        try {
            return s == null || s.trim().isEmpty() ? null : Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static double toDouble(String s) {
        try {
            return s == null ? 0 : Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String emptyToNull(String s) {
        return s == null || s.trim().isEmpty() ? null : s.trim();
    }
}

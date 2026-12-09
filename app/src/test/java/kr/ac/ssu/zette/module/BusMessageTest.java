package kr.ac.ssu.zette.module;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

// 서울 버스 도착 문구 (2026-12 실제 응답에서 본 형태)
public class BusMessageTest {
    @Test
    public void plainMinutes() {
        assertEquals(Integer.valueOf(360), RealtimeTransitApi.busEta("6분후[1번째 전]"));
        assertEquals(Integer.valueOf(200), RealtimeTransitApi.busEta("3분20초후[2번째 전]"));
        assertEquals(Integer.valueOf(0), RealtimeTransitApi.busEta("곧 도착"));
    }

    @Test
    public void bracketPrefix_isSkipped() {
        assertEquals(Integer.valueOf(37 * 60), RealtimeTransitApi.busEta("[막차] 37분후[18번째 전]"));
        assertEquals(Integer.valueOf(105 * 60), RealtimeTransitApi.busEta("[차고지출발] 105분후[37번째 전]"));
    }

    @Test
    public void noBus_noEta() {
        assertNull(RealtimeTransitApi.busEta("운행종료"));
        assertNull(RealtimeTransitApi.busEta("출발대기"));
        assertNull(RealtimeTransitApi.busEta("[차고지출발] "));
    }

    @Test
    public void position_skipsPrefix() {
        assertEquals("18번째 전", LiveDeparture.position("[막차] 37분후[18번째 전]"));
        assertNull(LiveDeparture.position("[차고지출발] "));
    }

    @Test
    public void subwayStation_kakaoToSeoulName() {
        assertEquals("교대", RealtimeDeparturePlanner.stationName("교대(법원.검찰청)"));
        assertEquals("서울", RealtimeDeparturePlanner.stationName("서울역"));
        assertEquals("숭실대입구", RealtimeDeparturePlanner.stationName("숭실대입구(살피재)"));
        assertEquals("역삼", RealtimeDeparturePlanner.stationName("역삼"));
        assertEquals("회현", RealtimeDeparturePlanner.stationName(" 회현 "));
        // 버스: 카카오 "(중)"·"(5번승강장)" 이 붙은 정류장도 서울 API 이름과 같게 본다
        assertEquals(RealtimeDeparturePlanner.stationName("서울역버스환승센터"),
                RealtimeDeparturePlanner.stationName("서울역버스환승센터(5번승강장)(중)"));
        assertEquals("동작상떼빌아파트", RealtimeDeparturePlanner.stationName("동작상떼빌아파트(중)"));
    }

    @Test
    public void busLine_dropsServiceNotes() {
        assertEquals("8541", RealtimeDeparturePlanner.busLine("8541(공휴일제외)"));
        assertEquals("1900", RealtimeDeparturePlanner.busLine("1900(평일)"));
        assertEquals("n16", RealtimeDeparturePlanner.busLine("N16(심야)"));
        assertEquals("동작01", RealtimeDeparturePlanner.busLine("동작01"));
    }

    @Test
    public void subwayMessage_eta() {
        assertEquals(Integer.valueOf(200), RealtimeTransitApi.busEta("3분 20초 후 (시청)".replace(" ", "")));
        assertNull(RealtimeTransitApi.busEta("[3]번째 전역 (신도림)".replace(" ", "")));
        // 수인분당선·1호선: barvlDt 0, 몇 역 전인지만 온다 (2026-12-10 06시 실제 응답)
        assertEquals(Integer.valueOf(720), RealtimeTransitApi.stationsAwayEta("[6]번째 전역 (개포동)", 99));
        assertEquals(Integer.valueOf(120), RealtimeTransitApi.stationsAwayEta("전역 진입", 4));
        assertEquals(Integer.valueOf(90), RealtimeTransitApi.stationsAwayEta("전역 도착", 5));
        assertNull(RealtimeTransitApi.stationsAwayEta("[21]번째 전역 (신창)", 99));
        assertNull(RealtimeTransitApi.stationsAwayEta("", 99));
    }

    @Test
    public void subwayStation_apiNamesWithParens() {
        assertEquals("숭실대입구", RealtimeDeparturePlanner.stationName("숭실대입구(살피재)"));
        assertEquals("이수", RealtimeDeparturePlanner.stationName("총신대입구(이수)"));
        assertEquals("이수", RealtimeDeparturePlanner.stationName("이수"));
    }

    @Test
    public void subwayNames() {
        assertEquals("2호선", RealtimeTransitApi.subwayLineName("1002"));
        assertEquals("신분당선", RealtimeTransitApi.subwayLineName("1077"));
        assertEquals("수인분당선", RealtimeTransitApi.subwayLineName("1075"));
    }
}

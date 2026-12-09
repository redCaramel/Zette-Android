package kr.ac.ssu.zette.module;

import static org.junit.Assert.assertEquals;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Arrays;

import org.junit.Test;

import kr.ac.ssu.zette.dto.ComputedRoute;
import kr.ac.ssu.zette.dto.Place;
import kr.ac.ssu.zette.dto.Schedule;

// 다음 일정은 약속 순이 아니라 예상 출발 순으로 고른다
public class DepartureOrderTest {
    private static CheckerThread.Event event(long id, LocalTime at, Integer travelMinutes) {
        Schedule s = new Schedule(id, "일정" + id, LocalDate.of(2026, 12, 10), at,
                new Place("p", "장소", "서울", 37.5, 127.0, null), Schedule.RouteType.MinTime, 0);
        if (travelMinutes != null) s.computed = new ComputedRoute(null, travelMinutes, null, null);
        return CheckerThread.Event.of(s);
    }

    @Test
    public void laterAppointmentButEarlierDeparture_first() {
        CheckerThread.Event near = event(1, LocalTime.of(10, 0), 10);   // 9:50 출발
        CheckerThread.Event far = event(2, LocalTime.of(10, 30), 60);   // 9:30 출발
        assertEquals("s:2", CheckerThread.earliestDeparture(Arrays.asList(near, far)).id);
    }

    @Test
    public void unknownTravel_assumes90Minutes() {
        CheckerThread.Event known = event(1, LocalTime.of(10, 0), 20);  // 9:40 출발
        CheckerThread.Event unknown = event(2, LocalTime.of(11, 0), null); // 9:30 가정
        assertEquals("s:2", CheckerThread.earliestDeparture(Arrays.asList(known, unknown)).id);
    }

    @Test
    public void sameDeparture_keepsEarlierAppointment() {
        CheckerThread.Event a = event(1, LocalTime.of(10, 0), 30);
        CheckerThread.Event b = event(2, LocalTime.of(10, 10), 40);
        assertEquals("s:1", CheckerThread.earliestDeparture(Arrays.asList(a, b)).id);
    }
}

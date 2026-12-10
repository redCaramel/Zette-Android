package kr.ac.ssu.zette.module;

import kr.ac.ssu.zette.route.KakaoRouteParser;
import kr.ac.ssu.zette.route.RouteResult;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 동일한 GPS·경로 조회에서 환승 구간을 목적지부터 역산한다. */
final class RealtimeDeparturePlanner {
    private static final long MAX_FORECAST = TimeUnit.MINUTES.toMillis(30);
    private static final long MAX_HEADWAY = TimeUnit.MINUTES.toMillis(30);
    private static final TimeZone SEOUL = TimeZone.getTimeZone("Asia/Seoul");
    // 첫 정류장에 버스보다 먼저 도착해 둘 여유
    static final long STOP_SLACK = TimeUnit.MINUTES.toMillis(3);
    // firstBoarding: 다음 버스(B)로도 늦지 않으니 더 기다린다
    static final long WAIT = Long.MAX_VALUE;
    private final RealtimeTransitApi api;

    static final class Selection {
        final CheckerThread.Plan plan;
        final boolean allRoutesBlocked;
        // 당장 오는 버스(A)를 타야 하는 때 (다음 버스로는 늦음)
        final boolean boardNow;

        Selection(CheckerThread.Plan plan, boolean allRoutesBlocked, boolean boardNow) {
            this.plan = plan;
            this.allRoutesBlocked = allRoutesBlocked;
            this.boardNow = boardNow;
        }
    }

    RealtimeDeparturePlanner(RealtimeTransitApi api) {
        this.api = api;
    }

    // 대안 경로까지 모두 실시간으로 보고 가장 늦게 출발해도 되는 경로를 고른다 (같으면 일찍 도착하는 쪽).
    // 제시간 경로가 없으면 지금 탈 수 있는 차 중 가장 일찍 도착하는 경로로 안내한다.
    // fixedRoute: 알림 때 안내한 경로 signature. 후보에 있으면 그 경로만 본다 (안내한 정류장을 바꾸지 않게)
    Selection select(CheckerThread.Event event, CheckerThread.RouteResult result,
            long deadline, String fixedRoute) throws InterruptedException {
        List<RouteResult> routes = new ArrayList<>();
        routes.add(result.primaryRoute);
        routes.addAll(result.alternatives);
        if (fixedRoute != null) {
            for (RouteResult route : routes) {
                if (signature(route).equals(fixedRoute)) {
                    routes = Collections.singletonList(route);
                    break;
                }
            }
        }
        // 같은 정류장·역은 경로가 달라도 한 번만 조회한다 (stops·stations 캐시)
        Map<String, CompletableFuture<List<RealtimeTransitApi.BusStop>>> stops = new HashMap<>();
        Map<String, CompletableFuture<List<RealtimeTransitApi.Arrival>>> stations = new HashMap<>();
        List<List<CompletableFuture<List<RealtimeTransitApi.Arrival>>>> queries = new ArrayList<>();
        List<CompletableFuture<?>> all = new ArrayList<>();
        for (RouteResult route : routes) {
            List<CompletableFuture<List<RealtimeTransitApi.Arrival>>> perRoute = new ArrayList<>();
            for (RouteResult.Segment segment : route.getSegments()) perRoute.add(arrivals(segment, stops, stations));
            queries.add(perRoute);
            all.addAll(perRoute);
        }

        try {
            CompletableFuture.allOf(all.toArray(new CompletableFuture<?>[0]))
                    .get(Math.max(0L, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException ignored) {
            // 대기 시간이 끝나면 이미 성공한 구간의 응답으로 계산한다.
        }

        long now = System.currentTimeMillis();
        long arriveBy = event.start - event.bufferMillis;
        CheckerThread.Plan onTime = null;
        boolean onTimeBoardNow = false;
        CheckerThread.Plan fastest = null;    // 늦었을 때 후보
        StringBuilder counts = new StringBuilder();
        for (int r = 0; r < routes.size(); r++) {
            RouteResult route = routes.get(r);
            List<RouteResult.Segment> segments = route.getSegments();
            List<List<RealtimeTransitApi.Arrival>> rows = new ArrayList<>(segments.size());
            for (int i = 0; i < segments.size(); i++) {
                rows.add(queries.get(r).get(i).getNow(Collections.emptyList()));
                if (!"WALKING".equals(segments.get(i).type)) {
                    counts.append(segments.get(i).lineNames).append('=').append(rows.get(i).size()).append(' ');
                }
            }
            counts.append("| ");
            List<EventItinerary.Ride> rides = new ArrayList<>();
            boolean[] boardNow = {false};
            FirstStop firstStop = new FirstStop();
            Long departure = latestDeparture(route, rows, now, arriveBy, rides, boardNow, firstStop);
            if (departure == null) continue;
            if (departure != Long.MIN_VALUE) {
                CheckerThread.Plan plan = plan(event, result, route, departure, rides, firstStop);
                if (onTime == null || betterOnTime(plan.departAtMillis, plan.itinerary.arrivalAt,
                        onTime.departAtMillis, onTime.itinerary.arrivalAt)) {
                    onTime = plan;
                    onTimeBoardNow = boardNow[0];
                }
                continue;
            }
            // 출발 마감이 지났으면 지금 걸어가 탈 수 있는 가장 빠른 차
            rides.clear();
            firstStop = new FirstStop();
            EventItinerary.Ride ride = nextRide(route, rows, now, firstStop);
            if (ride == null) continue;
            rides.add(ride);
            CheckerThread.Plan plan = plan(event, result, route,
                    Math.max(now, ride.boardAt - firstStop.walkMillis - STOP_SLACK), rides, firstStop);
            if (fastest == null || plan.itinerary.arrivalAt < fastest.itinerary.arrivalAt) fastest = plan;
        }
        CheckerThread.Plan chosen = onTime != null ? onTime : fastest;
        // 그 차로도 약속 시각(여유 시간 제외)까지 못 가는 경우에만 지각으로 본다
        boolean late = onTime == null && fastest != null && fastest.itinerary.arrivalAt > event.start;
        android.util.Log.d(CheckerThread.ROUTE_LOG, "realtime: 경로 " + routes.size() + "개 " + counts + "→ "
                + (chosen == null ? "탈 차 정보 없음" : (onTime == null ? (late ? "지각, " : "") + "가장 빠른 차 " : "출발 ")
                + CheckerThread.toLocal(chosen.departAtMillis) + " (" + signature(chosen.itinerary.route) + ")"));
        if (chosen == null) return new Selection(null, false, false);
        return new Selection(chosen, late, onTime == null || onTimeBoardNow);
    }

    // 제시간 후보끼리: 늦게 출발해도 되는 쪽, 같으면 일찍 도착하는 쪽
    static boolean betterOnTime(long departAt, long arriveAt, long bestDepartAt, long bestArriveAt) {
        return departAt > bestDepartAt || departAt == bestDepartAt && arriveAt < bestArriveAt;
    }

    private static CheckerThread.Plan plan(CheckerThread.Event event, CheckerThread.RouteResult result,
            RouteResult route, long departure, List<EventItinerary.Ride> rides, FirstStop firstStop) {
        EventItinerary itinerary = new EventItinerary(route, arrivalAt(route, rides), rides,
                firstStop.arrivals, firstStop.walkMillis);
        return new CheckerThread.Plan(event.id, event.title, event.start, departure, true, null,
                result.alternatives, itinerary);
    }

    // 늦었을 때: 첫 정류장까지 걸어가 탈 수 있는 가장 빠른 차 (null 이면 도착 정보 없음)
    static EventItinerary.Ride nextRide(RouteResult route, List<List<RealtimeTransitApi.Arrival>> rows,
            long now, FirstStop firstStop) {
        List<RouteResult.Segment> segments = route.getSegments();
        long outerWalk = route.totalTimeSec;
        for (RouteResult.Segment segment : segments) outerWalk -= segment.durationSec;
        long walk = Math.min(Math.max(0L, outerWalk), Math.max(0L, route.walkToFirstStopSec));
        for (int i = 0; i < segments.size(); i++) {
            RouteResult.Segment segment = segments.get(i);
            if ("WALKING".equals(segment.type)) {
                walk += segment.durationSec;
                continue;
            }
            long catchFrom = now + walk * 1000L + STOP_SLACK;
            firstStop.walkMillis = walk * 1000L;
            List<RealtimeTransitApi.Arrival> soon = new ArrayList<>();
            RealtimeTransitApi.Arrival best = null;
            long bestAt = Long.MAX_VALUE;
            for (RealtimeTransitApi.Arrival row : rows.get(i)) {
                if (row.etaSeconds == null || !matchesSegment(segment, row)) continue;
                long at = row.fetchedAtMillis + row.etaSeconds * 1000L;
                if (at >= now) soon.add(row);
                if (at >= catchFrom && at < bestAt) {
                    best = row;
                    bestAt = at;
                }
            }
            soon.sort((a, b) -> Long.compare(a.fetchedAtMillis + a.etaSeconds * 1000L, b.fetchedAtMillis + b.etaSeconds * 1000L));
            firstStop.arrivals.addAll(soon.subList(0, Math.min(3, soon.size())));
            if (best == null) {
                // 왜 못 탔는지 남긴다: 노선이 안 맞음 / 도착 시각 없음(운행 종료 등) / 걸어가기 전에 지나감
                StringBuilder why = new StringBuilder();
                for (RealtimeTransitApi.Arrival row : rows.get(i)) {
                    why.append(row.busRouteName != null ? row.busRouteName : row.lineId).append(' ')
                            .append(matchesSegment(segment, row) ? "" : "(노선 불일치) ").append(row.message)
                            .append(row.etaSeconds == null ? "" : " " + row.etaSeconds + "초").append(" / ");
                }
                android.util.Log.d(CheckerThread.ROUTE_LOG, "realtime: " + segment.lineNames + " 탈 차 없음, 걸어서 "
                        + (catchFrom - now) / 1000 + "초 뒤부터 탈 수 있음 · " + why);
                return null;
            }
            String line = best.mode == RealtimeTransitApi.Mode.BUS ? best.busRouteName : RealtimeTransitApi.subwayLineName(best.lineId);
            return new EventItinerary.Ride(segment, line, bestAt, bestAt, false);
        }
        return null;
    }

    // 환승: 이 구간 승차 정류장에 catchFrom 이후 오는 가장 빠른 차 (정보 없으면 null)
    EventItinerary.Ride nextVehicle(RouteResult.Segment segment, long catchFrom, long deadline)
            throws InterruptedException {
        List<RealtimeTransitApi.Arrival> rows;
        try {
            rows = arrivals(segment, new HashMap<>(), new HashMap<>())
                    .get(Math.max(0L, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException e) {
            return null;
        }
        RealtimeTransitApi.Arrival best = null;
        long bestAt = Long.MAX_VALUE;
        for (RealtimeTransitApi.Arrival row : rows) {
            if (row.etaSeconds == null || !matchesSegment(segment, row)) continue;
            long at = row.fetchedAtMillis + row.etaSeconds * 1000L;
            if (at >= catchFrom && at < bestAt) {
                best = row;
                bestAt = at;
            }
        }
        if (best == null) return null;
        String line = best.mode == RealtimeTransitApi.Mode.BUS ? best.busRouteName
                : RealtimeTransitApi.subwayLineName(best.lineId);
        return new EventItinerary.Ride(segment, line, bestAt, bestAt, false);
    }

    // latestDeparture가 채우는 첫 정류장 정보 (화면 표시용)
    static final class FirstStop {
        List<RealtimeTransitApi.Arrival> arrivals = new ArrayList<>();
        long walkMillis = -1L;
    }

    // 탈것 구간의 종류·노선·탑승 정류장으로 같은 경로인지 구분한다
    static String signature(RouteResult route) {
        StringBuilder key = new StringBuilder();
        for (RouteResult.Segment segment : route.getSegments()) {
            if ("WALKING".equals(segment.type)) continue;
            key.append(segment.type).append(segment.lineNames).append(segment.boardStopName).append('|');
        }
        return key.toString();
    }

    /**
     * 첫 탑승: 탈 수 있는 버스(catchFrom 이후) 중 먼저 오는 두 대 A, B를 비교한다.
     * A 시각 = 지금 A를 타야 함(B로는 늦거나 B 정보 없음), WAIT = B로도 늦지 않음,
     * MIN_VALUE = A로도 늦음, null = 탈 수 있는 버스 정보 없음.
     */
    static Long firstBoarding(List<Long> arrivals, long catchFrom, long latestBoard) {
        List<Long> catchable = new ArrayList<>();
        for (Long at : arrivals) if (at >= catchFrom) catchable.add(at);
        Collections.sort(catchable);
        if (catchable.isEmpty()) return null;
        long a = catchable.get(0);
        if (a > latestBoard) return Long.MIN_VALUE;
        if (catchable.size() > 1 && catchable.get(1) <= latestBoard) return WAIT;
        return a;
    }

    // null이면 실시간 정보 부족, MIN_VALUE이면 확인한 차량 조합으로는 제시간 도착 불가.
    static Long latestDeparture(RouteResult route, List<List<RealtimeTransitApi.Arrival>> rows,
            long now, long arriveBy) {
        return latestDeparture(route, rows, now, arriveBy, new ArrayList<>(), new boolean[1], new FirstStop());
    }

    private static Long latestDeparture(RouteResult route, List<List<RealtimeTransitApi.Arrival>> rows,
            long now, long arriveBy, List<EventItinerary.Ride> rides, boolean[] boardNow, FirstStop firstStop) {
        List<RouteResult.Segment> segments = route.getSegments();
        int firstRide = -1;
        long walkBeforeRide = 0;
        for (int i = 0; i < segments.size() && firstRide < 0; i++) {
            if ("WALKING".equals(segments.get(i).type)) walkBeforeRide += segments.get(i).durationSec;
            else firstRide = i;
        }
        long outerWalkSeconds = route.totalTimeSec;
        for (RouteResult.Segment segment : segments) outerWalkSeconds -= segment.durationSec;
        long initialWalk = Math.min(Math.max(0L, outerWalkSeconds), Math.max(0L, route.walkToFirstStopSec));
        long latest = arriveBy - Math.max(0L, outerWalkSeconds - initialWalk) * 1000L;
        walkBeforeRide += initialWalk;
        boolean unknown = false;
        boolean hasRide = false;
        long stopSlack = 0;
        for (int i = segments.size() - 1; i >= 0; i--) {
            RouteResult.Segment segment = segments.get(i);
            latest -= segment.durationSec * 1000L;
            if ("WALKING".equals(segment.type)) continue;
            hasRide = true;
            Map<String, List<RealtimeTransitApi.Arrival>> groups = new HashMap<>();
            for (RealtimeTransitApi.Arrival row : rows.get(i)) {
                if (matchesSegment(segment, row)) {
                    String key = row.lineId + "|" + row.direction + "|"
                            + (row.mode == RealtimeTransitApi.Mode.SUBWAY ? row.destination : "");
                    groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
                }
            }
            if (groups.isEmpty()) {
                unknown = true;
                continue;
            }
            if (i == firstRide) {
                // 노선 구분 없이 먼저 오는 순서로 A, B를 정한다
                List<Long> times = new ArrayList<>();
                Map<Long, RealtimeTransitApi.Arrival> byTime = new HashMap<>();
                for (List<RealtimeTransitApi.Arrival> group : groups.values()) {
                    for (RealtimeTransitApi.Arrival row : group) {
                        if (row.etaSeconds == null) continue;
                        long at = row.fetchedAtMillis + row.etaSeconds * 1000L;
                        times.add(at);
                        byTime.putIfAbsent(at, row);
                    }
                }
                TreeSet<Long> soon = new TreeSet<>();
                for (long at : times) if (at >= now) soon.add(at);
                firstStop.walkMillis = walkBeforeRide * 1000L;
                for (long at : soon) {
                    if (firstStop.arrivals.size() == 3) break;
                    firstStop.arrivals.add(byTime.get(at));
                }
                Long board = firstBoarding(times, now + walkBeforeRide * 1000L + STOP_SLACK, latest);
                if (board == null) {
                    unknown = true;
                    continue;
                }
                if (board == Long.MIN_VALUE) return Long.MIN_VALUE;
                boardNow[0] = board != WAIT;
                if (board == WAIT) {
                    // 화면 표시용: 늦지 않는 가장 늦은 확인된 버스
                    board = Long.MIN_VALUE;
                    for (long at : times) if (at <= latest && at > board) board = at;
                }
                RealtimeTransitApi.Arrival row = byTime.get(board);
                String line = row.mode == RealtimeTransitApi.Mode.BUS ? row.busRouteName
                        : RealtimeTransitApi.subwayLineName(row.lineId);
                rides.add(new EventItinerary.Ride(segment, line, board, board, false));
                latest = board;
                stopSlack = STOP_SLACK;
                continue;
            }
            long chosen = Long.MIN_VALUE;
            List<RealtimeTransitApi.Arrival> chosenGroup = null;
            boolean everyGroupEnds = true;
            for (List<RealtimeTransitApi.Arrival> group : groups.values()) {
                Long boarding = latestBoarding(group, now, latest);
                if (boarding == null) everyGroupEnds = false;
                else if (boarding > chosen) {
                    chosen = boarding;
                    chosenGroup = group;
                }
            }
            if (chosen == Long.MIN_VALUE) {
                if (everyGroupEnds) return Long.MIN_VALUE;
                unknown = true;
            } else {
                latest = chosen;
                rides.add(toRide(segment, chosen, chosenGroup));
            }
        }
        long departure = latest - initialWalk * 1000L - stopSlack;
        if (departure < now) return Long.MIN_VALUE;
        if (unknown || !hasRide) return null;
        Collections.reverse(rides);
        return departure;
    }

    private static EventItinerary.Ride toRide(RouteResult.Segment segment, long at,
            List<RealtimeTransitApi.Arrival> group) {
        RealtimeTransitApi.Arrival row = group.get(0);
        boolean forecast = true;
        for (RealtimeTransitApi.Arrival arrival : group) {
            if (arrival.etaSeconds != null && arrival.fetchedAtMillis + arrival.etaSeconds * 1000L == at) {
                row = arrival;
                forecast = false;
                break;
            }
        }
        String line = row.mode == RealtimeTransitApi.Mode.BUS ? row.busRouteName
                : RealtimeTransitApi.subwayLineName(row.lineId);
        return new EventItinerary.Ride(segment, line, at, at, forecast);
    }

    private static long arrivalAt(RouteResult route, List<EventItinerary.Ride> rides) {
        EventItinerary.Ride last = rides.get(rides.size() - 1);
        long outerWalk = route.totalTimeSec;
        long fromLast = 0;
        boolean reachedLast = false;
        for (RouteResult.Segment segment : route.getSegments()) {
            outerWalk -= segment.durationSec;
            reachedLast |= segment == last.segment;
            if (reachedLast) fromLast += segment.durationSec;
        }
        return last.boardAt + (fromLast + Math.max(0, outerWalk - Math.max(0, route.walkToFirstStopSec))) * 1000L;
    }

    // null이면 마지막 편을 알 수 없음, MIN_VALUE이면 이 그룹에는 타고 갈 수 있는 편이 없음.
    static Long latestBoarding(List<RealtimeTransitApi.Arrival> rows, long now, long arriveBy) {
        TreeSet<Long> observed = new TreeSet<>();
        long end = Long.MAX_VALUE;
        long scheduledEnd = Long.MAX_VALUE;
        boolean lastWithoutEta = false;
        long latestKnownNonLast = Long.MIN_VALUE;
        for (RealtimeTransitApi.Arrival row : rows) {
            scheduledEnd = Math.min(scheduledEnd, lastServiceMillis(row.lastServiceTime, row.fetchedAtMillis));
            if (row.etaSeconds == null) {
                lastWithoutEta |= Boolean.TRUE.equals(row.lastVehicle);
                continue;
            }
            long at = row.fetchedAtMillis + row.etaSeconds * 1000L;
            observed.add(at);
            if (Boolean.TRUE.equals(row.lastVehicle)) end = Math.min(end, at);
            if (Boolean.FALSE.equals(row.lastVehicle)) {
                latestKnownNonLast = Math.max(latestKnownNonLast, at);
            }
        }
        long limit = Math.min(end, arriveBy);
        Long chosen = observed.floor(limit);
        if (!lastWithoutEta && observed.size() >= 2 && end == Long.MAX_VALUE
                && (scheduledEnd != Long.MAX_VALUE || latestKnownNonLast == observed.last())) {
            long latest = observed.last();
            long forecastLimit = Math.min(Math.min(limit, scheduledEnd), latest + MAX_FORECAST);
            long headway = latest - observed.lower(latest);
            if (headway > 0 && headway <= MAX_HEADWAY && forecastLimit > latest) {
                chosen = latest + (forecastLimit - latest) / headway * headway;
            }
        }
        if (chosen != null && chosen >= now) return chosen;
        return end != Long.MAX_VALUE || scheduledEnd < now || !observed.isEmpty() && observed.first() > arriveBy
                ? Long.MIN_VALUE : null;
    }

    private CompletableFuture<List<RealtimeTransitApi.Arrival>> arrivals(RouteResult.Segment segment,
            Map<String, CompletableFuture<List<RealtimeTransitApi.BusStop>>> stops,
            Map<String, CompletableFuture<List<RealtimeTransitApi.Arrival>>> stations) {
        if (segment.boardStopName == null || segment.boardStopName.trim().isEmpty()) {
            return CompletableFuture.completedFuture(Collections.emptyList());
        }
        String name = segment.boardStopName.trim();
        if ("BUS".equals(segment.type) && api.hasBusKey()) {
            boolean hasPosition = segment.startLng != null && segment.startLat != null;
            String key = hasPosition ? name + "|" + segment.startLng + "|" + segment.startLat : name;
            return stops.computeIfAbsent(key, ignored -> (hasPosition
                            ? api.findNearbyBusStops(segment.startLng, segment.startLat)
                            : api.findBusStops(name)).exceptionally(error -> {
                                android.util.Log.w(CheckerThread.ROUTE_LOG, "realtime: 정류장 조회 실패 " + name, error);
                                return Collections.emptyList();
                            }))
                    .thenCompose(matches -> {
                        String arsId = matchingBusStop(segment, matches);
                        if (arsId != null) return busArrivals(arsId, stations);
                        // 카카오 이름에 (중)·(5번승강장)이 붙거나 같은 이름 정류장이 여럿이면
                        // 가까운 같은 이름 정류장들 중 다음 정류장(nxtStn)이 경로와 같은 쪽의 도착 정보만 쓴다
                        List<String> near = sameNameStops(segment, matches);
                        if (near.isEmpty() || segment.stopNames.size() < 2) {
                            android.util.Log.d(CheckerThread.ROUTE_LOG, "realtime: 정류장 \"" + name + "\" 매칭 실패 (주변 정류장 " + matches.size() + "개)");
                            return CompletableFuture.completedFuture(Collections.<RealtimeTransitApi.Arrival>emptyList());
                        }
                        String next = stationName(segment.stopNames.get(1));
                        List<CompletableFuture<List<RealtimeTransitApi.Arrival>>> each = new ArrayList<>();
                        for (String id : near) each.add(busArrivals(id, stations).exceptionally(error -> Collections.emptyList()));
                        return CompletableFuture.allOf(each.toArray(new CompletableFuture<?>[0])).thenApply(ignored -> {
                            List<RealtimeTransitApi.Arrival> rows = new ArrayList<>();
                            for (CompletableFuture<List<RealtimeTransitApi.Arrival>> f : each) {
                                for (RealtimeTransitApi.Arrival row : f.join()) {
                                    if (stationName(row.destination).equals(next)) rows.add(row);
                                }
                            }
                            android.util.Log.d(CheckerThread.ROUTE_LOG, "realtime: 정류장 \"" + name + "\" 다음 정류장 \""
                                    + segment.stopNames.get(1) + "\"로 찾음 (후보 " + near.size() + "곳, 도착 " + rows.size() + "건)");
                            return rows;
                        });
                    }).exceptionally(error -> Collections.emptyList());
        }
        if ("SUBWAY".equals(segment.type) && api.hasSubwayKey()) {
            synchronized (stations) {
                // API 역 이름은 "교대"처럼 괄호가 없기도, "숭실대입구(살피재)"처럼 있기도 하다: 뗀 이름 → 없으면 원래 이름
                String base = stationName(name);
                String station = "이수".equals(base) ? "총신대입구(이수)" : base;
                return stations.computeIfAbsent("SUBWAY|" + station, key -> api.getSubwayArrivals(station, null, null)
                        .thenCompose(rows -> rows.isEmpty() && !station.equals(name)
                                ? api.getSubwayArrivals(name, null, null)
                                : CompletableFuture.completedFuture(rows))
                        .exceptionally(error -> Collections.emptyList()));
            }
        }
        return CompletableFuture.completedFuture(Collections.emptyList());
    }

    private CompletableFuture<List<RealtimeTransitApi.Arrival>> busArrivals(String arsId,
            Map<String, CompletableFuture<List<RealtimeTransitApi.Arrival>>> stations) {
        synchronized (stations) {
            return stations.computeIfAbsent("BUS|" + arsId, ignored -> api.getBusArrivals(arsId, null));
        }
    }

    // 괄호·"역"을 뗀 이름이 같은 주변 정류장, 가까운 순 최대 3곳 (조회 수 제한)
    static List<String> sameNameStops(RouteResult.Segment segment, List<RealtimeTransitApi.BusStop> stops) {
        String board = stationName(segment.boardStopName);
        List<RealtimeTransitApi.BusStop> same = new ArrayList<>();
        for (RealtimeTransitApi.BusStop stop : stops) {
            if (stationName(stop.name).equals(board)) same.add(stop);
        }
        if (segment.startLng != null && segment.startLat != null) {
            same.sort(Comparator.comparingDouble(stop -> !Double.isFinite(stop.longitude) ? Double.MAX_VALUE
                    : KakaoRouteParser.distanceM(segment.startLng, segment.startLat, stop.longitude, stop.latitude)));
        }
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < Math.min(3, same.size()); i++) ids.add(same.get(i).arsId);
        return ids;
    }

    private static String matchingBusStop(RouteResult.Segment segment, List<RealtimeTransitApi.BusStop> stops) {
        List<RealtimeTransitApi.BusStop> matching = new ArrayList<>();
        for (RealtimeTransitApi.BusStop stop : stops) {
            if (normalized(stop.name).equals(normalized(segment.boardStopName))) matching.add(stop);
        }
        if (matching.size() == 1) return matching.get(0).arsId;
        if (segment.startLng == null || segment.startLat == null) return null;
        double closest = Double.POSITIVE_INFINITY;
        double second = Double.POSITIVE_INFINITY;
        String selected = null;
        for (RealtimeTransitApi.BusStop stop : matching) {
            if (!Double.isFinite(stop.longitude) || !Double.isFinite(stop.latitude)
                    || Math.abs(stop.longitude) > 180 || Math.abs(stop.latitude) > 90) return null;
            double distance = KakaoRouteParser.distanceM(segment.startLng, segment.startLat,
                    stop.longitude, stop.latitude);
            if (distance < closest) {
                second = closest;
                closest = distance;
                selected = stop.arsId;
            } else {
                second = Math.min(second, distance);
            }
        }
        return closest <= 100 && second - closest >= 10 ? selected : null;
    }

    private static boolean matchesSegment(RouteResult.Segment segment, RealtimeTransitApi.Arrival row) {
        for (int i = 0; i < segment.stopNames.size() - 1; i++) {
            if (!row.terminalName.isEmpty()
                    && stationName(row.terminalName).equals(stationName(segment.stopNames.get(i)))) return false;
        }
        if (row.mode == RealtimeTransitApi.Mode.BUS) {
            String actual = busLine(row.busRouteName);
            return "BUS".equals(segment.type) && !actual.isEmpty()
                    && segment.lineNames.stream().anyMatch(name -> busLine(name).equals(actual));
        }
        if (!"SUBWAY".equals(segment.type) || segment.stopNames.size() < 2) return false;
        String expectedNext = stationName(segment.stopNames.get(1));
        String destination = row.destination;
        int separator = destination.lastIndexOf('-');
        if (separator < 0 || !destination.endsWith("방면")
                || expectedNext.isEmpty() || !expectedNext.equals(stationName(
                        destination.substring(separator + 1, destination.length() - 2)))) return false;
        if (!row.trainType.isEmpty() && !"일반".equals(row.trainType)) return false;
        // 1~9호선 외 신분당선·수인분당선 등도 노선 이름으로 맞춘다
        String line = normalized(RealtimeTransitApi.subwayLineName(row.lineId));
        return segment.lineNames.stream().anyMatch(name -> normalized(name).equals(line));
    }

    // 비교용 역 이름: 카카오 "교대(법원.검찰청)"·"서울역" → "교대"·"서울". API "총신대입구(이수)"는 카카오 7호선 "이수"와 같게
    static String stationName(String name) {
        return normalized(name).replace("총신대입구(이수)", "이수")
                .replaceAll("\\(.*?\\)", "").replaceFirst("역$", "");
    }

    // 카카오 "8541(공휴일제외)"·"1900(평일)"·"N16(심야)" → 서울 API 노선 이름 "8541"·"1900"·"N16"
    static String busLine(String name) {
        return normalized(name).replaceAll("\\(.*?\\)", "");
    }

    private static String normalized(String text) {
        return text == null ? "" : text.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    static long lastServiceMillis(String value, long now) {
        if (value == null || !value.matches("(?:[0-9]{4}|[0-9]{6}|[0-9]{14})")) return Long.MAX_VALUE;
        String time = value.length() == 14 ? value.substring(8) : value;
        int hour = Integer.parseInt(time.substring(0, 2));
        int minute = Integer.parseInt(time.substring(2, 4));
        int second = time.length() == 6 ? Integer.parseInt(time.substring(4)) : 0;
        if (hour >= 30 || minute >= 60 || second >= 60 || value.matches("0+")) return Long.MAX_VALUE;
        Calendar local = Calendar.getInstance(SEOUL);
        local.setTimeInMillis(now);
        if (value.length() == 14) {
            local.set(Integer.parseInt(value.substring(0, 4)), Integer.parseInt(value.substring(4, 6)) - 1,
                    Integer.parseInt(value.substring(6, 8)));
        }
        local.set(Calendar.HOUR_OF_DAY, hour % 24);
        local.set(Calendar.MINUTE, minute);
        local.set(Calendar.SECOND, second);
        local.set(Calendar.MILLISECOND, 0);
        if (hour >= 24) local.add(Calendar.DATE, 1);
        long at = local.getTimeInMillis();
        if (value.length() == 14) return at;
        long halfDay = TimeUnit.HOURS.toMillis(12);
        long day = TimeUnit.DAYS.toMillis(1);
        if (at - now > halfDay) return at - day;
        if (now - at > halfDay) return at + day;
        return at;
    }
}

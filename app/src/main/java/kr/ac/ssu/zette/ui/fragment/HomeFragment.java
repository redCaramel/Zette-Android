package kr.ac.ssu.zette.ui.fragment;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.LiveData;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import kr.ac.ssu.zette.R;
import kr.ac.ssu.zette.data.local.ScheduleRepository;
import kr.ac.ssu.zette.data.local.ZetteData;
import kr.ac.ssu.zette.databinding.FragmentHomeBinding;
import kr.ac.ssu.zette.dto.Schedule;
import kr.ac.ssu.zette.dto.ScheduleKey;
import kr.ac.ssu.zette.dto.ScheduleStatus;
import kr.ac.ssu.zette.module.CheckerThread;
import kr.ac.ssu.zette.module.LiveDeparture;
import kr.ac.ssu.zette.module.MyService;
import kr.ac.ssu.zette.ui.Loading;
import kr.ac.ssu.zette.ui.activity.PermissionStatusActivity;
import kr.ac.ssu.zette.ui.activity.RealtimeArrivalActivity;
import kr.ac.ssu.zette.ui.activity.ScheduleDetailActivity;
import kr.ac.ssu.zette.ui.adapter.ScheduleAdapter;
import kr.ac.ssu.zette.ui.item.ScheduleCardItem;

public class HomeFragment extends Fragment {

    private FragmentHomeBinding binding;
    private ScheduleAdapter scheduleAdapter;
    private ScheduleRepository repository;

    @Nullable
    private LocalDate observedDate;
    @Nullable
    private LiveData<List<Schedule>> todaySchedules;
    @Nullable
    private List<Schedule> latestSchedules;
    @Nullable
    private Schedule heroSchedule;
    // 02-L1: 오늘 일정을 처음 불러오는 동안 Hero·일정 카드 스켈레톤
    private Loading.Gate firstLoad;
    // 03: 출발할 때 Hero 의 버스 도착 정보. 출발 추적 서비스가 올린 실시간 결과를 그대로 쓴다
    @Nullable
    private java.util.Map<String, LiveDeparture.Snapshot> live = java.util.Collections.emptyMap();
    // 서비스를 깨운 일정 (같은 일정으로 매 분 다시 깨우지 않게)
    @Nullable
    private ScheduleKey serviceRequestedFor;
    // 출발 시각을 계산하라고 서비스를 깨운 일정 (한 번만)
    @Nullable
    private ScheduleKey computeRequestedFor;

    private static final DateTimeFormatter HERO_TIME_FORMAT =
            DateTimeFormatter.ofPattern("a h시 mm분", Locale.KOREAN);
    private static final DateTimeFormatter HERO_DATE_FORMAT =
            DateTimeFormatter.ofPattern("M월 d일 (E)", Locale.KOREAN);
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("a h:mm", Locale.KOREAN);

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = FragmentHomeBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        repository = ZetteData.get(requireContext()).schedules;

        scheduleAdapter = new ScheduleAdapter(new ScheduleAdapter.OnScheduleActionListener() {
            @Override
            public void onItemClick(@NonNull ScheduleCardItem item) {
                startActivity(ScheduleDetailActivity.intent(requireContext(), item.key()));
            }

            @Override
            public void onStatusToggle(@NonNull ScheduleCardItem item) {
                repository.setScheduleActivated(item.key(), item.status != ScheduleCardItem.Status.SCHEDULED);
            }

            @Override
            public void onCompleteClick(@NonNull ScheduleCardItem item) {
                repository.markDone(item.key());
            }
        });
        binding.rvSchedule.setAdapter(scheduleAdapter);

        View.OnClickListener openRealtime = v -> {
            if (heroSchedule != null) {
                startActivity(RealtimeArrivalActivity.intent(requireContext(), heroSchedule.key()));
            }
        };
        binding.nextDepartureHero.setOnClickListener(openRealtime);
        binding.heroDeparting.getRoot().setOnClickListener(openRealtime);
        binding.heroDeparting.layoutDepartingLoading.tvLoading.setText(R.string.hero_departing_loading);
        binding.heroDeparting.layoutDepartingLoading.tvLoading.setTextColor(
                ContextCompat.getColor(requireContext(), R.color.text_on_dark_soft));

        firstLoad = new Loading.Gate(binding.heroSkeleton.getRoot(), binding.layoutScheduleSkeleton);
        firstLoad.start();

        binding.layoutHeroCalculating.tvLoading.setText(R.string.home_hero_calculating);
        binding.layoutHeroCalculating.tvLoading.setTextColor(
                ContextCompat.getColor(requireContext(), R.color.text_on_dark_soft));
        LiveDeparture.observe().observe(getViewLifecycleOwner(), snapshots -> {
            live = snapshots;
            renderHero(latestSchedules);
        });
    }

    // 매 분 정각(시스템 시계와 같은 순간)에 Hero 를 다시 그린다. 화면이 보일 때만 받는다
    private final BroadcastReceiver minuteTick = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshForNow();
        }
    };

    @Override
    public void onResume() {
        super.onResume();
        computeRequestedFor = null;   // 위치·경로 실패로 못 구했으면 화면에 돌아올 때 다시 요청
        serviceRequestedFor = null;
        refreshForNow();
        ContextCompat.registerReceiver(requireContext(), minuteTick,
                new IntentFilter(Intent.ACTION_TIME_TICK), ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    @Override
    public void onPause() {
        super.onPause();
        requireContext().unregisterReceiver(minuteTick);
    }

    // 날짜가 바뀌었으면 오늘 일정을 다시 불러오고, 아니면 남은 시간·Hero 상태만 갱신
    private void refreshForNow() {
        LocalDate today = LocalDate.now();
        if (!today.equals(observedDate)) {
            observeDay(today);
        } else {
            renderHero(latestSchedules);
        }
    }

    private void observeDay(@NonNull LocalDate date) {
        if (todaySchedules != null) {
            todaySchedules.removeObservers(getViewLifecycleOwner());
        }
        observedDate = date;
        // 출발 추적 서비스가 확인하는 범위(오늘~LOOKAHEAD_DAYS일 뒤)의 일정을 모두 보여준다
        todaySchedules = repository.observeSchedulesBetween(date, date.plusDays(CheckerThread.LOOKAHEAD_DAYS));
        todaySchedules.observe(getViewLifecycleOwner(), list -> firstLoad.finish(() -> render(list)));
    }

    private void render(@Nullable List<Schedule> schedules) {
        List<ScheduleCardItem> items = new ArrayList<>();
        if (schedules != null) {
            for (Schedule s : schedules) items.add(ScheduleCardItem.from(s));
        }
        scheduleAdapter.submitList(items);
        binding.tvScheduleCount.setText(getString(R.string.calendar_event_count, items.size()));
        latestSchedules = schedules;
        renderHero(schedules);
    }

    public enum HeroState { UPCOMING, DEPARTING, EMPTY_NONE, EMPTY_DONE }

    @NonNull
    public static HeroState heroStateOf(@NonNull List<Schedule> schedules, @Nullable Schedule nearest,
                                 @NonNull LocalDateTime now) {
        if (nearest == null) return schedules.isEmpty() ? HeroState.EMPTY_NONE : HeroState.EMPTY_DONE;
        LocalDateTime departure = nearest.computed != null ? nearest.computed.expectedDeparture : null;
        return departure != null && !now.isBefore(departure) ? HeroState.DEPARTING : HeroState.UPCOMING;
    }

    private void renderHero(@Nullable List<Schedule> schedules) {
        binding.heroEmpty.getRoot().setVisibility(View.GONE);
        binding.heroDeparting.getRoot().setVisibility(View.GONE);
        binding.heroError.getRoot().setVisibility(View.GONE);
        binding.nextDepartureHero.setVisibility(View.GONE);
        if (schedules == null) return;     // 아직 첫 조회 전

        LocalDateTime now = LocalDateTime.now();
        heroSchedule = findNearest(schedules, now);
        HeroState state = heroStateOf(schedules, heroSchedule, now);
        // 실시간 결과가 올라온 일정이면 출발 시각 전이라도 탈 차를 보여준다
        if (state == HeroState.UPCOMING && liveFor(heroSchedule) != null) state = HeroState.DEPARTING;
        if (state == HeroState.EMPTY_NONE || state == HeroState.EMPTY_DONE) {
            binding.heroEmpty.tvEmptyBody.setText(state == HeroState.EMPTY_DONE
                    ? R.string.hero_empty_body_done : R.string.hero_empty_body_none);
            binding.heroEmpty.getRoot().setVisibility(View.VISIBLE);
            return;
        }
        Schedule s = heroSchedule;
        if (state == HeroState.DEPARTING) {
            LiveDeparture.Snapshot snapshot = liveFor(s);
            if (snapshot != null) {
                renderDeparting(snapshot);
                return;
            }
            // 실시간 결과가 없으면(지원 안 되는 지역·조회 실패·추적 끝) 서비스를 한 번 깨우고, 저장된 출발 시각을 보여준다
            if (s.status != ScheduleStatus.MOVING && !s.key().equals(serviceRequestedFor)) {
                serviceRequestedFor = s.key();
                Log.d("route", "hero: " + s.key().encode() + " 출발 시각 지남, 실시간 결과 없음 → 서비스 시작 요청");
                MyService.start(requireContext());
            }
        }
        binding.nextDepartureHero.setVisibility(View.VISIBLE);
        binding.tvHeroDeparture.setOnClickListener(null);   // 권한 안내 상태에서만 다시 건다
        binding.tvHeroDeparture.setClickable(false);

        binding.tvHeroTitle.setText(getString(R.string.home_hero_title,
                heroWhen(requireContext(), s), s.name, subjectParticle(s.name)));
        binding.tvHeroPlace.setText(s.place != null ? s.place.name : null);

        // 출발 시각은 일정을 만들 때·출발 추적 서비스가 저장한 계산 결과. 아직 없으면 "계산 중"
        LocalDateTime departure = s.computed != null ? s.computed.expectedDeparture : null;
        boolean calculating = departure == null;
        logHero(s, departure);
        binding.layoutHeroCountdown.setVisibility(calculating ? View.GONE : View.VISIBLE);
        binding.layoutHeroCalculating.getRoot().setVisibility(calculating ? View.VISIBLE : View.GONE);
        if (s.status == ScheduleStatus.MOVING && s.expectedArrival != null) {
            // 탑승을 감지해 하차·환승을 안내하는 중
            binding.layoutHeroCountdown.setVisibility(View.GONE);
            binding.layoutHeroCalculating.getRoot().setVisibility(View.GONE);
            binding.tvHeroDeparture.setText(getString(R.string.hero_moving,
                    s.expectedArrival.toLocalTime().format(TIME_FORMAT)));
            return;
        }
        if (calculating) {
            // 저장된 출발 시각이 없으면 서비스를 한 번 깨운다. 경로를 계산해 저장하고, 출발이 멀면 바로 꺼진다
            if (!s.key().equals(computeRequestedFor)) {
                computeRequestedFor = s.key();
                Log.d("route", "hero: " + s.key().encode() + " 출발 시각 계산을 위해 서비스 시작 요청");
                MyService.start(requireContext());
            }
            binding.tvHeroDeparture.setText(R.string.home_hero_departure_calculating);
            return;
        }
        if (state == HeroState.DEPARTING) {
            // 출발 시각이 지났는데 실시간으로 고른 차가 없다: "0분" 대신 지금 상황을 보여준다
            binding.layoutHeroCountdown.setVisibility(View.GONE);
            binding.tvHeroDeparture.setText(departingStatus(requireContext(), s, live.get(s.key().encode())));
            return;
        }
        binding.tvHeroLeftTime.setText(formatLeft(Duration.between(now, departure)));
        String departAt = getString(R.string.calendar_departure, departure.toLocalTime().format(TIME_FORMAT));
        // 권한이 모자라면 출발 전 실시간 추적 없이 예상 시각으로만 알린다. 사용자가 알 수 있게 표시하고 권한 화면으로 보낸다
        boolean tracking = PermissionStatusActivity.locationAccess(requireContext()) == PermissionStatusActivity.LocationAccess.ALWAYS
                && PermissionStatusActivity.exactAlarmAllowed(requireContext());
        binding.tvHeroDeparture.setText(tracking ? departAt : getString(R.string.hero_no_tracking, departAt));
        binding.tvHeroDeparture.setOnClickListener(tracking ? null
                : v -> startActivity(new Intent(requireContext(), PermissionStatusActivity.class)));
        binding.tvHeroDeparture.setClickable(!tracking);
    }

    // Hero·위젯 제목의 시각. 오늘이면 시각만, 다른 날이면 "내일 오후 3시 00분"·"12월 15일 (화) 오후 3시 00분"
    @NonNull
    public static String heroWhen(@NonNull Context context, @NonNull Schedule s) {
        String time = s.arrivalTime.format(HERO_TIME_FORMAT);
        LocalDate today = LocalDate.now();
        if (s.date == null || s.date.equals(today)) return time;
        if (s.date.equals(today.plusDays(1))) return context.getString(R.string.schedule_time_tomorrow, time);
        return context.getString(R.string.schedule_time_date, s.date.format(HERO_DATE_FORMAT), time);
    }

    // Hero 출발 시각 상태가 바뀔 때만 남긴다 (매 분 다시 그려도 반복하지 않게)
    @Nullable
    private String heroLogged;

    private void logHero(@NonNull Schedule s, @Nullable LocalDateTime departure) {
        String state = s.key().encode() + "|" + departure;
        if (state.equals(heroLogged)) return;
        heroLogged = state;
        Log.d("route", "hero: " + s.key().encode() + " \"" + s.name + "\" " + (departure == null
                ? "출발 시각 없음 → 계산 중 표시 (저장된 계산 결과 " + (s.computed == null ? "없음" : "travel " + s.computed.travelMinutes + "분, 출발 없음") + ")"
                : "출발 " + departure));
    }

    @Nullable
    private LiveDeparture.Snapshot liveFor(@Nullable Schedule s) {
        return catchable(s == null ? null : live.get(s.key().encode()));
    }

    // 아직 탈 수 있는 차가 있는 실시간 결과만 (Hero·위젯 공용). 도착 시각이 지난 차는 "0분 후 도착"에 멈추므로 뺀다
    @Nullable
    public static LiveDeparture.Snapshot catchable(@Nullable LiveDeparture.Snapshot snapshot) {
        return snapshot != null && snapshot.target != null
                && snapshot.target.arriveAtMillis > System.currentTimeMillis() ? snapshot : null;
    }

    // 출발 시각이 지났는데 탈 차가 없을 때 문구 (Hero·위젯 공용)
    @NonNull
    public static String departingStatus(@NonNull Context context, @NonNull Schedule s,
                                         @Nullable LiveDeparture.Snapshot snapshot) {
        if (s.status == ScheduleStatus.LATE && s.expectedArrival != null) {
            return context.getString(R.string.hero_late_arrival, s.expectedArrival.toLocalTime().format(TIME_FORMAT));
        }
        // 탈 차가 이미 지나갔고 새 실시간 결과를 기다리는 중
        if (snapshot != null && snapshot.target != null) return context.getString(R.string.hero_departing_loading);
        if (snapshot != null) return context.getString(R.string.hero_no_ride);
        return context.getString(R.string.hero_departing_now);
    }

    // 출발할 때 Hero. 실시간으로 고른 탈 차를 보여준다 (03-L)
    private void renderDeparting(@NonNull LiveDeparture.Snapshot snapshot) {
        binding.heroDeparting.getRoot().setVisibility(View.VISIBLE);
        binding.heroDeparting.layoutDepartingEyebrow.setVisibility(View.VISIBLE);
        binding.heroDeparting.layoutDepartingCountdown.setVisibility(View.VISIBLE);
        binding.heroDeparting.layoutDepartingLoading.getRoot().setVisibility(View.GONE);
        LiveDeparture.Bus target = snapshot.target;
        int arrivalMinutes = (int) Math.max(0, (target.arriveAtMillis - System.currentTimeMillis() + 59_999) / 60_000);
        binding.heroDeparting.tvDepartingTitle.setText(getString(target.subway
                ? R.string.hero_departing_title_subway : R.string.hero_departing_title, target.line, arrivalMinutes));
        binding.heroDeparting.tvDepartingArrival.setText(
                getString(R.string.hero_departing_arrival, arrivalMinutes));
        binding.heroDeparting.tvDepartingStop.setText(snapshot.boardStop);
        binding.heroDeparting.tvDepartingWalk.setText(snapshot.walkMillis >= 0
                ? getString(R.string.hero_departing_walk, (int) ((snapshot.walkMillis + 59_999) / 60_000))
                : getString(R.string.home_hero_departure_calculating));
    }

    @Nullable
    public static Schedule findNearest(@Nullable List<Schedule> schedules, @NonNull LocalDateTime now) {
        if (schedules == null) return null;
        Schedule nearest = null;
        LocalDateTime nearestAt = null;
        for (Schedule s : schedules) {
            // 예약하지 않은 일정은 Hero·위젯에 띄우지 않는다
            if (!s.activated || s.status == ScheduleStatus.DONE || s.arrivalTime == null) continue;
            LocalDateTime at = LocalDateTime.of(s.date, s.arrivalTime);
            if (at.isBefore(now)) continue;
            if (nearestAt == null || at.isBefore(nearestAt)) {
                nearest = s;
                nearestAt = at;
            }
        }
        return nearest;
    }

    @NonNull
    private String formatLeft(@NonNull Duration left) {
        // 올림: 출발 1분 미만 남았을 때 "0분" 대신 "1분" (출발 시각이 되면 Hero 가 출발 상태로 바뀐다)
        long minutes = Math.max(0, (left.getSeconds() + 59) / 60);
        return minutes >= 60
                ? getString(R.string.home_left_hours_minutes, (int) (minutes / 60), (int) (minutes % 60))
                : getString(R.string.home_left_minutes, (int) minutes);
    }

    // 받침이 있으면 "이", 없으면 "가" (한글이 아니면 "가")
    @NonNull
    public static String subjectParticle(@Nullable String word) {
        if (word == null || word.isEmpty()) return "가";
        char last = word.charAt(word.length() - 1);
        if (last < 0xAC00 || last > 0xD7A3) return "가";
        return (last - 0xAC00) % 28 == 0 ? "가" : "이";
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        serviceRequestedFor = null;
        computeRequestedFor = null;
        live = java.util.Collections.emptyMap();
        firstLoad.cancel();
        binding = null;
        scheduleAdapter = null;
        observedDate = null;
        todaySchedules = null;
        latestSchedules = null;
        heroSchedule = null;
    }
}
